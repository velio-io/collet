(ns collet.workbench.data
  (:require [clojure.edn :as edn]
            [clojure.walk :as walk]
            [collet.arrow :as arrow]
            [collet.core :as collet]
            [collet.stream :as stream]
            [collet.utils :as utils]
            [collet.validation :as validation]
            [tech.v3.dataset :as ds]
            [zprint.core :as zprint])
  (:import [java.io StringReader]
           [clojure.lang LineNumberingPushbackReader]
           [java.util UUID]
           [java.util.regex Pattern]))


(defn label [x]
  (if (keyword? x) (subs (str x) 1) (str x)))


(defn- read-regex [value]
  (if (string? value)
    (re-pattern value)
    (Pattern/compile (:pattern value) (int (:flags value)))))


(defn read-edn [text]
  (when-not (and (string? text) (<= (count text) 262144))
    (throw (ex-info "Provide EDN text smaller than 256 KiB." {:status 400})))
  (with-open [reader (LineNumberingPushbackReader. (StringReader. text))]
    (let [options {:eof ::eof :readers {'rgx read-regex}}
          value   (edn/read options reader)]
      (when (or (= ::eof value)
                (not= ::eof (edn/read options reader)))
        (throw (ex-info "Provide exactly one EDN value." {:status 400})))
      value)))


(defn format-edn [text]
  (when-not (and (string? text) (<= (count text) 262144))
    (throw (ex-info "Provide EDN text smaller than 256 KiB." {:status 400})))
  (zprint/zprint-str text
                     {:parse-string-all? true
                      :width             88
                      :style             :community
                      :map               {:indent 0 :comma? false :justify? true :sort? false}
                      :binding           {:indent 0 :justify? true}
                      :vector            {:wrap-after-multi? false}
                      :comment           {:wrap? false}}))


(defn source [value]
  (str (pr-str (walk/postwalk #(if (instance? Pattern %)
                                 (tagged-literal 'rgx {:pattern (.pattern ^Pattern %) :flags (.flags ^Pattern %)})
                                 %)
                              value))
       "\n"))


(defn authoring-spec [plan]
  (if-let [source (:collet.workbench/source plan)]
    (assoc (read-edn source) :version (:version plan))
    (if-not (:version plan)
      plan
      ;; Older revisions contain only compiled data, including expanded parallel paths.
      (-> (walk/postwalk #(if (and (map? %) (= :regex (:collet.runtime/type %))) (read-regex %) %) plan)
          (update :tasks
                  (fn [tasks]
                    (mapv (fn [task]
                            (if-not (:parallel task)
                              task
                              (walk/postwalk
                               #(if (and (vector? %) (= [:state :$parallel/item] (vec (take 2 %))))
                                  (into [:$parallel/item] (drop 2 %))
                                  %)
                               task)))
                          tasks)))))))


(defn compile-plan
  ([spec]
   (compile-plan spec (source (dissoc spec :version :collet.workbench/source))))
  ([spec edn]
   (assoc (collet/compile-pipeline spec) :collet.workbench/source edn)))


(def ^:private preview-limit 100)


(defn- bounded
  ([value consume-deferred?]
   (bounded value consume-deferred? nil))
  ([value consume-deferred? total]
   (let [nodes      (volatile! 2000)
         characters (volatile! 32768)
         clipped    (volatile! false)
         deferred   (volatile! false)
         clip       (fn [] (vreset! clipped true) "…")]
     (letfn
       [(visit [x depth]
          (cond
            (or (> depth 6) (neg? (vswap! nodes dec)) (neg? @characters)) (clip)
            (and (or (not consume-deferred?) (pos? depth)) (stream/deferred? x))
            (do (vreset! deferred true) "<deferred sequence; inspect the retained task output>")
            (string? x) (let [n (min 4000 (max 0 @characters) (count x))]
                          (vswap! characters - n)
                          (when (< n (count x)) (vreset! clipped true))
                          (subs x 0 n))
            (map? x) (do (when (> (count x) 50) (vreset! clipped true))
                         (into {} (map (fn [[k v]] [k (visit v (inc depth))])) (take 50 x)))
            (or (sequential? x) (set? x))
            ;; Test the budget before asking a cursor for its next batch.
            (loop [tail  x
                   items []]
              (if (or (= preview-limit (count items)) (not (pos? @characters)) (not (pos? @nodes)))
                (let [n (or (when (zero? depth) total)
                            (when (or (vector? x) (set? x) (list? x)) (count x)))]
                  (when (not= n (count items)) (vreset! clipped true))
                  items)
                (if-let [xs (seq tail)]
                  (recur (rest xs) (conj items (visit (first xs) (inc depth))))
                  items)))
            (or (nil? x)
                (boolean? x)
                (number? x)
                (keyword? x)
                (symbol? x)
                (instance? UUID x)
                (inst? x)) x
            (instance? Throwable x) (visit (ex-message x) depth)
            :else (str "<" (.getName (class x)) ">")))]
       (let [result (visit value 0)] {:value result :truncated @clipped :deferred @deferred})))))


(defn- json-value [value]
  (cond
    (map? value) (into {} (map (fn [[k v]] [(label k) (json-value v)])) value)
    (sequential? value) (mapv json-value value)
    (or (nil? value) (boolean? value) (number? value) (string? value)) value
    :else (str value)))


(defn safe-value [value]
  (json-value (:value (bounded value false))))


(def ^:private error-status
  {"invalid-config-spec"              400
   "invalid-cursor"                   400
   :collet.error/invalid-draft-source 400
   "pipeline-not-found"               404
   :collet.error/draft-not-found      404
   "invalid-configuration"            409
   "pipeline-busy"                    409
   "pipeline-changed"                 409
   :draft-conflict                    409
   :collet.error/draft-already-exists 409})


(defn error-details [error]
  (let [{:keys [code status] :collet.error/keys [type] :as details} (ex-data error)]
    (if-let [http-status (and (nil? status) (error-status (or code type)))]
      (cond-> (assoc details :status http-status)
        (nil? code) (dissoc :collet.error/type))
      details)))


(defn error-data [error]
  {:message (or (ex-message error) "Execution failed")
   :details (safe-value (error-details error))
   :causes  (->> (iterate ex-cause error)
                 (take-while some?)
                 (take 6)
                 (mapv #(or (ex-message %) (str (class %)))))})


(defn- selector-paths
  ([value row-context?]
   (into []
         (comp (take 500)
               (filter #(or (not row-context?) (> (count (:path %)) 1)))
               (map (fn [{:keys [selector] :as entry}]
                      (assoc entry :selector (pr-str (if row-context? (assoc selector 0 :$mapper/item) selector))))))
         (selector-paths value [] [] 0)))
  ([value path selector depth]
   (when (< depth 6)
     (mapcat (fn [[k v]]
               (let [path'     (conj path (if (number? k) k (label k)))
                     selector' (conj selector k)]
                 (cons {:path path' :selector selector'}
                       (selector-paths v path' selector' (inc depth)))))
      (cond (map? value) (take 50 value)
            (sequential? value) (map-indexed vector (take 100 value)))))))


(defn- render-preview [projection representation fields]
  (let [shown        (:value projection)
        row-context? (not= "value" representation)
        records      (or row-context? (sequential? shown))
        rows         (when (and records (or (seq shown) (seq fields)) (every? map? shown)) shown)
        names        (when rows (into [] (comp (distinct) (take 31)) (concat fields (mapcat keys rows))))
        columns      (take 30 names)
        printable    (source shown)]
    {:value           (json-value shown)
     :edn             (subs printable 0 (min 50000 (count printable)))
     :columns         (mapv label columns)
     :representation  representation
     :selectorContext (when row-context? "mapper-row")
     :columnSelectors (mapv #(pr-str (if row-context? [:$mapper/item %] [0 %])) columns)
     :selectors       (selector-paths shown row-context?)
     :rows            (when rows (mapv #(mapv (fn [k] (json-value (get % k))) columns) rows))
     :count           (when records (count shown))
     :truncated       (boolean (or (:truncated projection)
                                   (> (count printable) 50000)
                                   (> (count names) 30)))
     :type            (cond rows "table"
                            records "sequence"
                            (map? shown) "map"
                            :else "scalar")}))


(defn- sample-table [input check!]
  (stream/with-cursor [cur input]
    (let [{:keys [columns physical? batches rows-count]} (stream/discover-batches cur)
          dataset? (ds/dataset? input)
          decode   (arrow/input-decoder columns physical?)
          rows     (cond->> (stream/rows batches) decode (map decode))
          fields   (or (some->> (:fields columns)
                                (map :key))
                       (when dataset? (ds/column-names input)))
          total    (if dataset? (ds/row-count input) rows-count)]
      (when check! (check! rows))
      (let [projection (bounded rows true total)]
        {:value   (:value projection)
         :preview (render-preview projection (if dataset? "dataset" "dataset-batches") fields)}))))


(defn preview
  "Sample an explicit result. Optional row assertions share the same bounded
  traversal and must consume their input before returning."
  ([value]
   (preview value nil))
  ([value check!]
   (let [input (stream/writer-input value preview-limit)]
     (if (or (ds/dataset? input) (utils/ds-seq? input))
       (:preview (sample-table input check!))
       (let [sample (fn [items]
                      (when check! (check! items))
                      (render-preview (bounded items true) "value" nil))]
         (if (stream/managed? input)
           (stream/call-with-close input sample)
           (sample input)))))))


(defn observe
  "Derive the inspector value and its wire preview from one passive sample."
  [value]
  (if (ds/dataset? value)
    (sample-table value nil)
    (let [projection (bounded value false)]
      {:value   (:value projection)
       :preview (assoc (render-preview projection "value" nil) :deferred (:deferred projection))})))


(defn observation-preview [value]
  (:preview (observe value)))


(defn validate [spec]
  (when-not (map? spec)
    (throw (ex-info "A pipeline definition must be an EDN map." {:status 400})))
  (let [result (validation/validate :pipeline spec)]
    (when-not (:valid result)
      (throw (ex-info "Invalid pipeline definition." (assoc result :status 400)))))
  spec)


(defn document
  ([definition]
   (document definition {}))
  ([definition {:keys [overview? raw]}]
   (let [spec (authoring-spec definition)]
     (cond-> {:name    (label (:name spec))
              :version (:version spec)
              :tasks   (mapv (fn [task]
                               {:name      (label (:name task))
                                :inputs    (mapv label (:inputs task))
                                :complex   (boolean (or (:iterator task) (:parallel task)))
                                :keepState (boolean (:keep-state task))
                                :actions   (mapv (fn [index action]
                                                   (cond-> {:index index
                                                            :name  (label (:name action))
                                                            :type  (label (:type action))}
                                                     (not overview?) (assoc :edn (source action))))
                                                 (range)
                                                 (flatten (:actions task)))})
                             (:tasks spec))}
       (not overview?) (assoc :edn (or raw (:collet.workbench/source definition) (source spec)))))))


(defn- fresh-name [prefix names]
  (first (remove (set names) (map #(keyword (str prefix %)) (range 1 10000)))))


(defn edit [spec {:keys [op task source target index direction actionEdn taskEdn]}]
  (let [task-name  (some-> task
                           keyword)
        task-index (first (keep-indexed #(when (= task-name (:name %2)) %1) (:tasks spec)))
        task-path  [:tasks task-index]
        flat!      (fn []
                     (when-not (every? map? (get-in spec (conj task-path :actions)))
                       (throw (ex-info "Edit nested action groups in EDN." {:status 400}))))
        remove-at  (fn [xs i] (vec (concat (take i xs) (drop (inc i) xs))))]
    (when (and task (nil? task-index))
      (throw (ex-info "Task no longer exists." {:status 409})))
    (when (and (#{"replace-action" "remove-action" "move-action"} op)
               (not (and (nat-int? index) (< index (count (get-in spec (conj task-path :actions)))))))
      (throw (ex-info "Action position no longer exists." {:status 409 :code "action-not-found"})))
    (when (#{"connect" "disconnect"} op)
      (doseq [name [source target]]
        (when-not (some #(= (keyword name) (:name %)) (:tasks spec))
          (throw (ex-info "Connection task does not exist." {:status 409 :code "task-not-found" :task name})))))
    (validate
     (case op
       "add-task" (let [added (if taskEdn
                                (read-edn taskEdn)
                                {:name       (fresh-name "task-" (map :name (:tasks spec)))
                                 :keep-state true
                                 :actions    [{:name :value :type :clj/identity :params [nil]}]})]
                    (when (some #(= (:name added) (:name %)) (:tasks spec))
                      (throw (ex-info "Task name already exists." {:status 409 :code "task-name-conflict"})))
                    (update spec :tasks conj added))
       "replace-task" (assoc-in spec task-path (read-edn taskEdn))
       "remove-task" (update spec
                             :tasks
                             #(mapv (fn [t] (update t :inputs (fn [xs] (vec (remove #{task-name} xs)))))
                                    (remove (fn [t] (= task-name (:name t))) %)))
       "connect" (update spec
                         :tasks
                         #(mapv (fn [t]
                                  (if (= (keyword target) (:name t))
                                    (update t :inputs (fn [xs] (vec (distinct (conj (vec xs) (keyword source))))))
                                    t))
                                %))
       "disconnect" (update spec
                            :tasks
                            #(mapv (fn [t]
                                     (if (= (keyword target) (:name t))
                                       (update t :inputs (fn [xs] (vec (remove #{(keyword source)} xs))))
                                       t))
                                   %))
       "add-action" (let [path    (conj task-path :actions)
                          actions (get-in spec path)
                          at      (if (some? index) (do (flat!) index) (count actions))
                          action  (if actionEdn
                                    (read-edn actionEdn)
                                    {:name   (fresh-name "step-" (map :name (flatten actions)))
                                     :type   :clj/identity
                                     :params [nil]})
                          _ (when (some #{(:name action)} (map :name (flatten actions)))
                              (throw (ex-info "Action name already exists." {:status 409 :code "action-name-conflict"})))]
                      (when-not (and (integer? at) (<= 0 at (count actions)))
                        (throw (ex-info "Action position no longer exists." {:status 409})))
                      (assoc-in spec path (into (conj (vec (take at actions)) action) (drop at actions))))
       "replace-action" (do (flat!) (assoc-in spec (conj task-path :actions index) (read-edn actionEdn)))
       "remove-action" (do (flat!) (update-in spec (conj task-path :actions) remove-at index))
       "move-action" (do (flat!)
                         (let [path  (conj task-path :actions)
                               xs    (get-in spec path)
                               other (+ index (if (= direction "up") -1 1))]
                           (if (<= 0 other (dec (count xs)))
                             (assoc-in spec
                              path
                              (assoc xs
                                index (nth xs other)
                                other (nth xs index)))
                             spec)))
       (throw (ex-info "Unknown graph edit." {:status 400}))))))
