(ns collet.core
  (:require
   [clojure.java.io :as io]
   [clojure.string :as string]
   [clojure.walk :as walk]
   [clojure.edn :as edn]
   [malli.core :as m]
   [malli.dev.pretty :as pretty]
   [malli.error :as me]
   [malli.transform :as mt]
   [malli.util :as mu]
   [tech.v3.dataset :as ds]
   [weavejester.dependency :as dep]
   [diehard.core :as dh]
   [com.brunobonacci.mulog :as ml]
   [collet.action :as collet.action]
   [collet.utils :as utils]
   ;; built-in actions
   [collet.actions.counter]
   [collet.actions.slicer]
   [collet.actions.stats]
   [collet.actions.fold]
   [collet.actions.enrich]
   [collet.actions.mapper]
   [collet.actions.switch]
   [collet.conditions :as collet.conds]
   [collet.select :as collet.select]
   [collet.deps :as collet.deps]
   [collet.arrow :as collet.arrow]
   [collet.durable :as durable]
   [collet.runtime :as runtime]
   [collet.store :as store]
   [collet.schema :as schema]
   [collet.stream :as stream])
  (:import
   [java.io File]
   [java.util.regex Pattern]
   [java.util.concurrent Callable ExecutorCompletionService ExecutorService Executors]
   [weavejester.dependency MapDependencyGraph]))


(def context-spec
  [:map
   [:config map?]
   [:state [:map-of :keyword :any]]
   [:inputs {:optional true}
    [:map-of :keyword :any]]
   [:store {:optional true}
    [:fn
     #(and (satisfies? store/PipelineStore %)
           (satisfies? store/RunStore %))]]])


(defn ->context
  "Creates a context map from the given configuration map.
   Context map is used to pass the configuration and the current state to the actions."
  [config]
  {:config config
   :state  {}})


;;------------------------------------------------------------------------------
;; Actions
;;------------------------------------------------------------------------------


(def action-spec
  [:map
   [:name :keyword]
   [:type :keyword]
   [:fn {:optional true} [:or fn? list? symbol? [:fn var?]]]
   [:when {:optional true} collet.conds/condition?]
   [:keep-state {:optional true} :boolean]
   [:params {:optional true}
    [:or map? [:vector :any]]]
   [:selectors {:optional true}
    [:map-of :symbol collet.select/select-path]]
   [:return {:optional true}
    collet.select/select-path]])


(defn compile-action-params
  "Prepare the action parameters by evaluating the config values.
   Takes the action spec and the context and returns the evaluated parameters.
   Selector symbols in the parameters and in the data returned by parameter forms
   are replaced with their values from the context."
  {:malli/schema [:=>
                  [:cat (mu/select-keys action-spec [:params :selectors])
                   context-spec utils/eval-context-spec]
                  [:maybe (mu/get action-spec :params)]]}
  [{:keys [params selectors] :collet/keys [params-mode]} context eval-context]
  (when (some? params)
    (let [selectors-values (update-vals selectors #(collet.select/select % context))]
      (letfn
        [(resolve-param [value evaluate?]
           (cond
             (and evaluate?
                  (list? value)
                  (or (symbol? (first value)) (keyword? (first value))))
             (let [expanded (utils/eval-form eval-context value selectors-values)]
               (if (seq selectors-values) (resolve-param expanded false) expanded))

             (symbol? value) (get selectors-values value value)

             (or (ds/dataset? value) (stream/batch-source? value) (stream/managed? value)) value

             (and (seq? value) (not (list? value)))
             ;; Preserve selected streams by identity. A newly generated sequence may contain placeholders.
             (if (some #(identical? value %) (vals selectors-values))
               value
               (map #(resolve-param % evaluate?) value))

             :else (walk/walk #(resolve-param % evaluate?) identity value)))]
        (resolve-param params (not= :data params-mode))))))


(defn- resolve-action-fn
  "Resolve the implementation of a prepared action. Switch branches contain compiled steps."
  [eval-context {action-type :type func :fn :as action}]
  (cond
    (= "clj" (namespace action-type)) (ns-resolve 'clojure.core (symbol (name action-type)))
    (= :custom action-type)
    (cond
      (list? func) (utils/eval-form eval-context func)
      (symbol? func) (or (requiring-resolve func)
                         (throw (ex-info "Custom function cannot be resolved." {:function func})))
      (var? func) @func
      :else func)
    :else (collet.action/action-fn action)))


(defn- invoke-action
  "Apply resolved parameters and return the next task context."
  [{:keys [type name return]} f context params]
  (if (= type :switch)
    (update context :state merge (:state (f context)))
    (let [result (cond (vector? params) (apply f params)
                       (map? params) (f params)
                       :else (f))
          value  (if (some? return) (collet.select/select return result) result)]
      (cond-> (assoc-in context [:state name] value)
        (and (= type :mapper) (:collet.mapper/empty? result))
        (assoc :collet.mapper/empty? true)))))


(defn- action-failure [action params error]
  (let [sensitive? (:collet/sensitive? action)
        details    (cond-> (assoc (ex-data error) :action (:name action))
                     sensitive? (dissoc :params :request)
                     (not (or sensitive? (:collet/redact-params (ex-data error)))) (assoc :params params))]
    (ex-info "Action failed" (utils/samplify details) error)))


(defn compile-prepared-action
  "Compile a concrete action after prep and switch-branch compilation.
   The function returns [next-context tap-value]. A skipped action has no tap-value."
  [eval-context {:keys [name type] :as action}]
  (let [f         (resolve-action-fn eval-context action)
        condition (when (collet.conds/valid-condition? (:when action))
                    (collet.conds/compile-conditions (:when action)))]
    (fn [context]
      (ml/with-context {:action name :type type :invocation-id (random-uuid)}
                       ;; An exception may carry the request, credentials or a live stream. Record
                       ;; only its outcome in μ/log and rethrow it on the caller's thread.
                       (let [resolved (volatile! nil)
                             outcome  (ml/trace :collet/executing-action
                                        {:capture (fn [value]
                                                    (cond (instance? Throwable value) {:mulog/outcome :error}
                                                          (nil? (second value)) {:collet/skipped? true}))}
                                        (ml/log :collet/action-start)
                                        (try
                                          (if (or (nil? condition) (condition context))
                                            (let [params       (when-not (= type :switch) (compile-action-params action context eval-context))
                                                  _ (vreset! resolved params)
                                                  next-context (invoke-action action f context params)
                                                  value        (if (= type :switch)
                                                                 (:state next-context)
                                                                 (get-in next-context [:state name]))
                                                  trace        (select-keys (ml/local-context) [:pipeline :version :run-id :task-id :task :action :type :invocation-id])
                                                  trace'       (cond-> (assoc trace
                                                                         :collet/event :action-result
                                                                         :result value)
                                                                 (not= type :switch)
                                                                 (assoc :params (when-not (:collet/sensitive? action) params)))]
                                              [next-context trace'])

                                            (let [next-context (if (:keep-state action)
                                                                 context
                                                                 (assoc-in context [:state name] nil))]
                                              (ml/log :collet/action-skipped)
                                              [next-context nil]))
                                          (catch Throwable error error)))]
                         (cond
                           (instance? Exception outcome) (throw (action-failure action @resolved outcome))
                           (instance? Throwable outcome) (throw outcome)
                           :else outcome))))))


(declare compile-action)


(defn- compile-action-chain [eval-context specs]
  (into []
        (comp (map (partial compile-action eval-context))
              (mapcat #(if (sequential? %) (flatten %) [%])))
        specs))


(defn compile-action
  "Compile an action into a task-context function."
  {:malli/schema [:=> [:cat utils/eval-context-spec action-spec]
                  [:=> [:cat context-spec] :any]]}
  [eval-context spec]
  (let [action (collet.action/prep spec)]
    (if (sequential? action)
      (mapv (partial compile-action eval-context) action)
      (let [compile-branch (fn [branch]
                             (update branch :actions (partial compile-action-chain eval-context)))
            prepared       (cond-> action
                             (= :switch (:type action))
                             (update :case #(mapv compile-branch %)))
            run            (compile-prepared-action eval-context prepared)]
        (fn [context]
          (let [[next-context value] (run context)]
            (when value (tap> value))
            next-context))))))


(defn find-action
  [spec action]
  (->> (:tasks spec)
       (mapcat :actions)
       (utils/find-first #(= (:name %) action))))


(defn list-actions
  [spec]
  (->> (:tasks spec)
       (mapcat :actions)
       (mapv :name)))


(defn execute-action
  ([action config]
   (execute-action action config {}))

  ([action config context]
   (let [afn (compile-action (utils/eval-ctx) action)]
     (afn (merge (->context config) context)))))


;;------------------------------------------------------------------------------
;; Tasks
;;------------------------------------------------------------------------------


(def retry-backoff-spec
  [:and
   [:or [:tuple pos-int? pos-int?]
    [:tuple pos-int? pos-int?
     [:fn {:error/message "Multiplier must be a finite number greater than one."}
      #(and (number? %) (Double/isFinite (double %)) (> % 1))]]]
   [:fn {:error/message "Initial delay must be less than maximum delay."}
    #(and (vector? %)
          (<= 2 (count %) 3)
          (every? pos-int? (take 2 %))
          (< (first %) (second %)))]])


(def task-spec
  [:and
   [:map
    [:name :keyword]
    [:inputs {:optional true}
     [:vector :keyword]]
    [:retry {:optional true}
     [:map
      [:max-retries {:optional true} [:int {:min -1}]]
      [:backoff-ms {:optional true} retry-backoff-spec]]]
    [:skip-on-error {:optional true} :boolean]
    [:keep-state {:optional true} :boolean]
    [:arrow-columns {:optional true} map?]
    [:state-format {:optional true} [:enum :latest :flatten]]
    [:setup {:optional true}
     [:vector action-spec]]
    [:actions
     [:vector {:min 1} action-spec]]
    [:return
     {:optional true
      :description
      "specifies how to get the data when all actions are executed"}
     [:or collet.select/select-path fn? list? symbol? [:fn var?]]]
    [:iterator {:optional true}
     [:map
      [:next
       {:description
        "answers on the question should we iterate over task actions again"}
       [:or collet.conds/condition? :boolean]]]]
    [:parallel {:optional true}
     [:and
      [:map
       [:items {:optional true} collet.select/select-path]
       [:range {:optional true}
        [:map
         [:end :int]
         [:start {:optional true} :int]
         [:step {:optional true} :int]]]
       [:threads {:optional true} [:int {:min 1}]]]
      [:fn
       {:error/message
        "either :items or :range should be specified but not both"}
       (fn [{:keys [items range]}]
         (if (or items range)
           (not (and items range))
           true))]]]]
   [:fn
    {:error/message
     "either :iterator or :parallel should be specified but not both"}
    (fn [{:keys [iterator parallel]}]
      (if (or iterator parallel)
        (not (and iterator parallel))
        true))]])


(defn execute-actions
  "Executes a sequence of actions with the given context."
  [actions context]
  (reduce
   (fn [context action]
     (if (:collet.mapper/empty? context) (reduced context) (action context)))
   context
   actions))


(defn extract-data-fn
  "Returns a function that extracts data from the context based on the iterator spec."
  {:malli/schema [:=> [:cat utils/eval-context-spec task-spec]
                  [:=> [:cat context-spec] :any]]}
  [eval-context {:keys [actions return]}]
  (let [last-action (-> actions last :name)]
    (cond
      (nil? return) (fn [context] (get-in context [:state last-action]))
      (vector? return) (fn [context] (collet.select/select return context))
      (list? return) (utils/eval-form eval-context return)
      (symbol? return) (or (requiring-resolve return)
                           (throw
                            (ex-info "Task return function cannot be resolved."
                                     {:function return})))
      (var? return) @return
      :otherwise return)))


(defn next-fn
  "Returns a function that decides whether to continue iterating based on the context."
  {:malli/schema [:=> [:cat [:maybe (mu/get-in task-spec [0 :iterator])]]
                  [:=> [:cat context-spec] :any]]}
  [{:keys [next]}]
  (cond
    (true? next)
    identity
    ;; if given vector is a condition DSL
    (and (vector? next) (collet.conds/valid-condition? next))
    (let [condition-fn (collet.conds/compile-conditions next)]
      (fn [context]
        (when (condition-fn context)
          context)))
    ;; decide whether to continue based on a specific value in the context
    (vector? next)
    (fn [context]
      (let [value (get-in context next)]
        (cond
          (and (seqable? value) (not-empty value)) context
          (some? value) context)))
    ;; don't iterate at all
    :otherwise
    (constantly nil)))


(defn read-regex
  "Parse regex strings from the EDN file"
  [rgx]
  (re-pattern rgx))


(defn rehydrate-value
  [value]
  (cond
    (and (map? value)
         (= :regex (:collet.runtime/type value))
         (string? (:pattern value))
         (int? (:flags value)))
    (Pattern/compile (:pattern value) (:flags value))

    (map? value)
    (reduce-kv (fn [result key item]
                 (assoc result key (rehydrate-value item)))
               {}
               value)

    (vector? value)
    (mapv rehydrate-value value)

    (list? value)
    (apply list (map rehydrate-value value))

    (set? value)
    (into #{} (map rehydrate-value) value)

    :else
    value))


(defn read-action
  "Read the action from EDN file if it exists"
  [path-key]
  (let [sep       File/separator
        file-path (str (string/replace (namespace path-key) "." sep)
                       sep
                       (name path-key))
        file      (io/as-file file-path)]
    (if (.exists file)
      (->> file
           slurp
           (edn/read-string {:eof nil :readers {'rgx read-regex}}))
      (throw (ex-info "File does not exist" {:file file-path})))))


(defn replace-external-actions
  "Replace the actions which refers to external files"
  [actions]
  (mapv
   (fn [action]
     (if (= (:type action) :switch)
       (assoc action
         :case (mapv #(update % :actions replace-external-actions)
                     (:case action)))

       (if (string/ends-with? (name (:type action)) ".edn")
         (utils/deep-merge action (read-action (:type action)))
         action)))
   actions))


(defn expand-on-actions
  "Actions can expand (modify) task definition if provides expand hook"
  {:malli/schema [:=> [:cat task-spec]
                  task-spec]}
  [{:keys [actions] :as task}]
  (reduce
   (fn [t action]
     (if (= (:type action) :switch)
       (reduce (fn [task-acc switch-action]
                 (collet.action/expand task-acc switch-action))
               t
               (->> action
                    :case
                    (mapcat :actions)))
       (collet.action/expand t action)))
   task
   actions))


(defn prepare-task-plan
  [task]
  (cond-> task
    :always (update :actions replace-external-actions)
    (some? (:setup task)) (update :setup replace-external-actions)
    :always (expand-on-actions)
    (some? (:parallel task))
    (utils/replace-all {:$parallel/item [:state :$parallel/item]})))


(defrecord Task
  [name          ;; task name
   spec          ;; full task spec (after processing)
   inputs        ;; set of task-ids that must be completed first
   skip-on-error ;; whether to skip the task if a dependency fails
   keep-state    ;; whether to keep the result in the context
   state-format  ;; one of :latest, :flatten. default (if not set) is left
   ;; as is
   task-fn       ;; (fn []) actual work to do
   status        ;; one of :waiting, :running, :completed, :failed,
   ;; :skipped, :interrupted
   result        ;; the result of (run-fn) here
   error])


;; exception if any


(def task?
  (m/-simple-schema
   {:type :task?
    :pred #(instance? Task %)
    :type-properties
    {:error/message "should be an instance of Task"}}))


(defn- task-iteration [context step next-iteration extract-data path]
  ;; Only an exact mapper row selection can inherit the source columns.
  (let [mapper (when (and (vector? path)
                          (= 3 (count path))
                          (= :state (first path))
                          (= :current (peek path)))
                 (second path))
        schema (when mapper (volatile! nil))
        trace  (ml/local-context)
        emit?  (fn [ctx]
                 ;; The first step also runs for an empty source. Only
                 ;; mapped hints can change at subsequent batch boundaries.
                 (when (and schema (nil? (schema/complete @schema)))
                   (vreset! schema (stream/schema (get-in ctx [:state mapper]))))
                 (not (:collet.mapper/empty? ctx)))]
    (-> (iteration (fn [ctx] (ml/with-context trace (step ctx)))
                   :initk context
                   :somef emit?
                   :vf extract-data
                   :kf next-iteration)
        (with-meta (stream/schema-meta {:iteration true} schema)))))


(defn- worker-pool ^ExecutorService [threads]
  (Executors/newFixedThreadPool threads (.factory (Thread/ofVirtual))))


(defn- parallel-results [items threads run-item]
  (let [resources stream/*resources*
        trace     (ml/local-context)
        executor  (worker-pool threads)
        completed (ExecutorCompletionService. executor)
        collect   (fn [results]
                    (let [[index value] (.get (.take completed))]
                      (assoc! results index value)))
        submit    (fn [results item]
                    (let [index (count results)]
                      (.submit completed
                               ^Callable
                               (fn []
                                 (binding [stream/*resources* resources]
                                   [index (ml/with-context trace (run-item item))])))
                      ;; Drain whichever branch finishes first before pulling
                      ;; another input. Only the ordered output grows with n.
                      (let [results (conj! results nil)]
                        (if (>= (count results) threads) (collect results) results))))]
    (try
      (let [results (reduce submit (transient []) items)]
        (loop [results results
               pending (min (count results) (dec threads))]
          (if (pos? pending)
            (recur (collect results) (dec pending))
            (persistent! results))))
      (catch InterruptedException error
        (.shutdownNow executor)
        (throw error))
      (finally
       (.close executor)
       ;; close restores interrupts received while waiting for branches.
       (when (Thread/interrupted)
         (throw (InterruptedException. "Parallel task was interrupted.")))))))


(defn- parallel-input [items threads run-item]
  (let [items (stream/writer-input items)]
    (if (or (ds/dataset? items) (utils/ds-seq? items))
      (stream/with-cursor [cursor items]
        (let [{:keys [columns physical? batches]} (stream/discover-batches cursor)
              decode (collet.arrow/input-decoder columns physical?)]
          (parallel-results (eduction (mapcat ds/rows) batches)
                            threads
                            (if decode (comp run-item decode) run-item))))
      (if (stream/managed? items)
        (stream/call-with-close items #(parallel-results % threads run-item))
        (parallel-results items threads run-item)))))


(defn executable-task
  "Assemble a task from its prepared plan and executable setup and action chains."
  [eval-context task setup-actions task-actions]
  (let [{:keys [name iterator parallel retry
                skip-on-error inputs keep-state state-format]
         :as   task} task

        {:keys [max-retries backoff-ms]
         :or   {max-retries 2
                backoff-ms  [200 3000]}} retry

        extract-data (extract-data-fn eval-context task)

        task-exec-fn (fn execute-task [ctx]
                       (try
                         (if (some? retry)
                           (dh/with-retry {:retry-on    Exception
                                           :max-retries max-retries
                                           :backoff-ms  (cond-> backoff-ms
                                                          (= 3 (count backoff-ms))
                                                          (update 2 double))
                                           :on-retry    (fn [_ _]
                                                          (when-let [on-retry (:collet/on-retry ctx)]
                                                            (on-retry))
                                                          (ml/log :collet/retrying-task :task name))}
                                          (execute-actions task-actions ctx))
                           ;; execute without retry
                           (execute-actions task-actions ctx))
                         (catch Exception e
                           (throw
                            (ex-info "Task failed" (merge (ex-data e) {:task name}) e)))))

        task-fn      (cond
                       (some? parallel)
                       (fn [context]
                         ;; run actions to set up the task
                         (let [context' (cond->> context
                                          (seq setup-actions) (execute-actions setup-actions))
                               items    (if (some? (:range parallel))
                                          (let [{:keys [start end step]
                                                 :or   {start 0 step 1}} (:range parallel)]
                                            (range start end step))
                                          (collet.select/select (:items parallel) context'))]
                           (parallel-input items
                                           (or (:threads parallel) 10)
                                           (fn [item]
                                             (-> context'
                                                 (assoc-in [:state :$parallel/item] item)
                                                 (task-exec-fn)
                                                 (extract-data))))))

                       (some? iterator)
                       (let [next-iteration (next-fn iterator)]
                         (fn [context]
                           (let [context' (cond->> context
                                            (seq setup-actions) (execute-actions setup-actions))]
                             (task-iteration context' task-exec-fn next-iteration extract-data (:return task)))))

                       :otherwise
                       (fn [context]
                         (let [context' (cond->> context
                                          (seq setup-actions) (execute-actions setup-actions))]
                           (extract-data (task-exec-fn context')))))]
    (map->Task
     {:name          name
      :spec          task
      :keep-state    keep-state
      :state-format  state-format
      :skip-on-error skip-on-error
      :status        :waiting
      :inputs        inputs
      :task-fn       task-fn})))


(defn- compile-prepared-task [eval-context task]
  (let [steps (partial compile-action-chain eval-context)]
    (executable-task eval-context task (steps (:setup task)) (steps (:actions task)))))


(defn compile-task
  "Compiles a task spec into a function.
   Resulting function can be executed with a configuration map,
   representing a single run of all actions attached to it.
   Actions should run in the order they are defined in the spec."
  {:malli/schema [:=> [:cat utils/eval-context-spec task-spec]
                  task?]}
  [eval-context task]
  (compile-prepared-task eval-context (prepare-task-plan task)))


(defn find-task
  [spec task]
  (->> (:tasks spec)
       (utils/find-first #(= (:name %) task))))


(defn list-tasks
  [spec]
  (->> (:tasks spec)
       (mapv :name)))


(def first-from-seq
  (comp first seq))


(defn execute-task
  ([task config]
   (execute-task task config {} nil))

  ([task config context]
   (execute-task task config context nil))

  ([task config context deps]
   (let [{:keys [task-fn inputs state-format]}
         (compile-task (utils/eval-ctx (:requires deps) (:imports deps)) task)
         inputs       (reduce
                       (fn [is i]
                         (let [input-data (get-in context [:state i])]
                           (assoc is i input-data)))
                       {}
                       inputs)
         task-context (merge (->context config) context {:inputs inputs})
         result       (task-fn task-context)]
     (cond-> result
       (-> result meta :iteration) (first-from-seq)
       (= state-format :latest) (last)
       (= state-format :flatten) (flatten)))))


;;------------------------------------------------------------------------------
;; Pipeline
;;------------------------------------------------------------------------------


(defn compile-config-spec [form]
  (when (some #(and (map? %) (contains? % :default/fn)) (tree-seq coll? seq form))
    (throw (ex-info "Configuration defaults must be literal :default values."
                    {:code "invalid-config-spec" :path [:config-spec]})))
  (try
    (m/schema (rehydrate-value form) {:disable-sci true})
    (catch Exception _
      (throw (ex-info "Invalid Malli configuration schema."
                      {:code "invalid-config-spec" :path [:config-spec]})))))


(def ^:private config-defaults
  (mt/default-value-transformer {::mt/add-optional-keys true}))


(defn config-with-defaults [{:keys [config-spec]} config]
  (if (some? config-spec)
    (m/decode (compile-config-spec config-spec) config config-defaults)
    config))


(defn prepare-config!
  "Fill Malli defaults, then validate the configuration used for execution."
  [{:keys [config-spec]} config]
  (if (some? config-spec)
    (let [schema (compile-config-spec config-spec)
          config (m/decode schema config config-defaults)]
      (when-let [explanation (m/explain schema config)]
        (throw (ex-info "Pipeline configuration does not match :config-spec."
                        {:code   "invalid-configuration"
                         :errors (mapv (fn [{:keys [in schema type]}]
                                         {:code    (name (or type :invalid-value))
                                          :path    (into [:config] in)
                                          :message (str "Expected " (pr-str (m/form schema)) ".")})
                                       (:errors explanation))})))
      config)
    config))


(defn validate-config! [pipeline config]
  (prepare-config! pipeline config)
  nil)


(def pipeline-spec
  [:map
   [:name :keyword]
   [:version {:optional true}
    [:and :int [:fn pos-int?]]]
   [:use-arrow {:optional true} :boolean]
   [:max-parallelism {:optional true}
    [:and :int [:fn pos-int?]]]
   [:deps {:optional true} collet.deps/deps-spec]
   [:config-spec {:optional true} [:or [:vector :any] :keyword]]
   [:tasks [:vector task-spec]]])


(defn index-by
  "Creates a map from the collection using the keyfn to extract the key."
  [keyfn coll]
  (persistent!
   (reduce (fn [m v]
             (let [k (keyfn v)]
               (assoc! m k v)))
           (transient {})
           coll)))


(def graph?
  (m/-simple-schema
   {:type :graph?
    :pred #(instance? MapDependencyGraph %)
    :type-properties
    {:error/message "should be an instance of MapDependencyGraph"}}))


(defn add-task-and-deps
  "Adds dependencies to the graph for the given task."
  {:malli/schema
   [:=> [:cat graph? :keyword [:maybe (mu/get-in task-spec [0 :inputs])]]
    graph?]}
  [graph task-key inputs]
  (if (seq inputs)
    (reduce
     (fn [g input]
       (dep/depend g task-key input))
     graph
     inputs)
    ;; add node without dependencies
    (dep/depend graph task-key ::root)))


(defn ->pipeline-graph
  "Creates a dependency graph from the tasks map."
  {:malli/schema [:=> [:cat [:map-of :keyword [:or task? task-spec]]]
                  graph?]}
  [tasks]
  (reduce-kv
   (fn [graph task-key {:keys [inputs]}]
     (add-task-and-deps graph task-key inputs))
   (dep/graph)
   tasks))


(defn extract-actions-types
  "Extract action types from setup, main actions and switch branches."
  [{:keys [setup actions]}]
  (mapcat (fn [{:keys [type] :as action}]
            (cond (= type :enrich) [(:action action)]
                  (= type :switch) (mapcat extract-actions-types (or (get-in action [:params :case]) (:case action)))
                  :else [type]))
   (concat setup (flatten actions))))


(def tasks->actions-namespaces-xf
  (comp (mapcat extract-actions-types)
        (filter (fn [action-type]
                  (let [action-ns (namespace action-type)]
                    (and (some? action-ns)
                         ;; clj namespace is reserved for clojure core
                         ;; functions
                         (not= action-ns "clj")
                         (not (string/ends-with? (name action-type) ".edn"))))))
        (map #(-> % namespace symbol))
        (distinct)
        (map vector)))


(defn get-actions-deps
  "Extracts the dependencies from the actions types from all tasks"
  [tasks]
  (transduce tasks->actions-namespaces-xf conj tasks))


(defn check-dependencies
  [deps tasks]
  (when (some? deps)
    (collet.deps/add-dependencies deps))

  (let [actions-deps (get-actions-deps tasks)]
    (when (seq actions-deps)
      (collet.deps/add-dependencies {:requires actions-deps}))))


(defn- non-durable-value!
  [path value]
  (throw
   (ex-info
    "Pipeline contains a value that cannot be stored durably."
    {:collet.error/type :collet.error/non-durable-value
     :path              path
     :value-type        (some-> value
                                class
                                .getName)})))


(defn- durable-value
  ([value]
   (durable-value [] value))

  ([path value]
   (durable/value
    path
    value
    {:extension?       #(or (var? %)
                            (instance? Pattern %))
     :encode-extension (fn [_ value]
                         (if (var? value)
                           (let [{:keys [ns name]} (meta value)]
                             (symbol (str (ns-name ns)) (str name)))
                           {:collet.runtime/type :regex
                            :pattern             (.pattern ^Pattern value)
                            :flags               (.flags ^Pattern value)}))
     :unsupported!     non-durable-value!})))


(defn- validate-code-value!
  [path value]
  (when-not (or (list? value)
                (and (symbol? value) (qualified-symbol? value)))
    (throw
     (ex-info
      "Durable custom code must be a quoted function form, a fully-qualified symbol, or a Var."
      {:collet.error/type :collet.error/non-durable-value
       :path              path
       :value-type        (some-> value
                                  class
                                  .getName)}))))


(defn- validate-action-code!
  [path action]
  (when (contains? action :fn)
    (validate-code-value! (conj path :fn) (:fn action)))
  (when (= :switch (:type action))
    (doseq [[case-index switch-case]     (map-indexed vector (:case action))
            [action-index nested-action] (map-indexed vector (:actions switch-case))]
      (validate-action-code!
       (conj path :case case-index :actions action-index)
       nested-action))))


(defn- invalid-task-graph!
  [problem data]
  (throw
   (ex-info
    "Invalid pipeline task dependencies."
    (assoc data
      :collet.error/type :collet.error/invalid-task-graph
      :problem problem))))


(defn validate-task-dependencies!
  [tasks]
  (let [task-names  (mapv :name tasks)
        known-names (set task-names)]
    (when-let [duplicate (->> task-names
                              frequencies
                              (some (fn [[task-name count]]
                                      (when (< 1 count)
                                        task-name))))]
      (invalid-task-graph! :duplicate-task-name {:task duplicate}))

    (doseq [{:keys [name inputs]} tasks
            input inputs]
      (when-not (contains? known-names input)
        (invalid-task-graph! :missing-input {:task name :input input})))

    (try
      (->pipeline-graph (index-by :name tasks))
      (catch Throwable error
        (invalid-task-graph! :cycle {:cause (ex-message error)})))))


(defn compile-pipeline
  "Validates and expands a pipeline into immutable data suitable for durable storage."
  {:malli/schema [:=> [:cat pipeline-spec] map?]}
  [{:keys [tasks deps] :as pipeline}]

  (when-not (m/validate pipeline-spec pipeline)
    (pretty/explain pipeline-spec pipeline)
    (->> (m/explain pipeline-spec pipeline)
         (me/humanize)
         (ex-info "Invalid pipeline spec.")
         (throw)))

  (when (contains? pipeline :config-spec)
    (compile-config-spec (:config-spec pipeline)))
  (check-dependencies deps tasks)
  (let [tasks    (mapv prepare-task-plan tasks)
        pipeline (-> pipeline
                     (utils/assoc-some
                      :version (:version pipeline)
                      :use-arrow (get pipeline :use-arrow true)
                      :max-parallelism (get pipeline :max-parallelism 10)
                      :tasks tasks)
                     (durable-value))]
    (doseq [[task-index task]     (map-indexed vector (:tasks pipeline))
            section               [:setup :actions]
            [action-index action] (map-indexed vector (get task section))]
      (validate-action-code! [:tasks task-index section action-index] action))
    (doseq [[task-index task] (map-indexed vector (:tasks pipeline))]
      (when (and (symbol? (:return task))
                 (not (qualified-symbol? (:return task))))
        (validate-code-value! [:tasks task-index :return] (:return task))))
    (validate-task-dependencies! (:tasks pipeline))
    pipeline))


;; Runtime compatibility facade. Pipeline compilation remains in this namespace;
;; process-lifetime execution is implemented in collet.runtime.


(def ->ArrowTaskResult runtime/->ArrowTaskResult)


(defn arrow-task-result?
  [x]
  (runtime/arrow-task-result? x))


(defn arrow->dataset
  [arrow-task-result]
  (runtime/arrow->dataset arrow-task-result))


(defn handle-task-result
  [task-name data options]
  (runtime/handle-task-result task-name data options))


(defn dependencies-met?
  [task tasks]
  (runtime/dependencies-met? task tasks))


(defn has-dependants?
  [task-name tasks-graph]
  (runtime/has-dependants? task-name tasks-graph))


(defn all-completed?
  [tasks]
  (runtime/all-completed? tasks))


(defn context
  "Creates a process-lifetime runtime context."
  ([]
   (runtime/context))
  ([options]
   (runtime/context options)))


(defn load-pipeline
  "Loads the latest or an exact persisted pipeline revision."
  ([ctx name]
   (runtime/load-pipeline ctx name))
  ([ctx name version]
   (runtime/load-pipeline ctx name version)))


(defn read-output
  "Resolve an active task output reference to its decoded value or dataset view."
  [ctx output]
  (runtime/read-output ctx output))


(defn- prep-runtime
  [pipeline resolve-coordinates?]
  (let [pipeline             (rehydrate-value pipeline)
        {:keys [tasks deps]} pipeline]
    (check-dependencies (cond-> deps (not resolve-coordinates?) (dissoc :coordinates)) tasks)
    (let [eval-context (utils/eval-ctx (:requires deps) (:imports deps))
          tasks-map    (->> tasks
                            (map #(compile-prepared-task eval-context %))
                            (index-by :name))]
      {:pipeline pipeline
       :tasks    tasks-map
       :graph    (->pipeline-graph tasks-map)})))


(defn start
  "Persists and starts a new run of an immutable compiled pipeline."
  ([ctx pipeline config]
   (start ctx pipeline config {}))
  ([ctx pipeline config {:keys [resolve-coordinates?] :or {resolve-coordinates? true}}]
   (let [config (prepare-config! pipeline config)]
     (runtime/start ctx pipeline config (prep-runtime pipeline resolve-coordinates?)))))


(defn pipe-status
  [run]
  (runtime/pipe-status run))


(defn pipe-error
  [run]
  (runtime/pipe-error run))


(defn pause
  [run]
  (runtime/pause run))


(defn resume
  [run]
  (runtime/resume run))


(defn stop
  [run]
  (runtime/stop run))


(defn delete-pipeline!
  "Delete a saved :version, or all versions using expected :latest-version, with run history."
  [ctx name options]
  (runtime/delete-pipeline! ctx name options))


(defn close
  "Stops active runs, closes the executor, and always closes the Store."
  [ctx]
  (runtime/close ctx))
