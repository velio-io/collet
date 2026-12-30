(ns collet.runtime
  (:require
   [collet.arrow :as arrow]
   [collet.artifact :as artifact]
   [collet.schema :as schema]
   [collet.store :as store]
   [collet.store.datalevin :as datalevin]
   [collet.stream :as stream]
   [collet.utils :as utils]
   [com.brunobonacci.mulog :as ml]
   [tech.v3.dataset :as ds]
   [weavejester.dependency :as dep])
  (:import
   [clojure.lang ExceptionInfo IDeref ILookup IteratorSeq RT]
   [java.io File]
   [java.util UUID]
   [java.util.concurrent ExecutorService Executors Future FutureTask TimeUnit]))


(deftype ArrowTaskResult
  [task-name columns file])


(defn arrow-task-result?
  [x]
  (instance? ArrowTaskResult x))


(defn arrow->dataset
  [^ArrowTaskResult arrow-task-result]
  (arrow/read-dataset
   (.-file arrow-task-result)
   (.-columns arrow-task-result)))


(defn- skip-arrow-conversion?
  [data]
  (true? (-> data meta :collet.arrow/skip-conversion?)))


(defn- logical-rows [batch decode]
  (if (ds/dataset? batch)
    (let [decode (or decode
                     (arrow/input-decoder (stream/schema batch) (stream/physical? batch)))]
      (cond->> (ds/rows batch) decode (map decode)))
    batch))


(defn- advancing-reducer [items]
  ;; A callback that captures a LazySeq pins every consumed element.
  ;; Keep only its moving iterator and pull a single element at a time.
  (if (seq? items)
    (let [it (RT/iter items)]
      (fn [rf init] (reduce rf init (IteratorSeq/create it))))
    (fn [rf init] (reduce rf init items))))


(defn- emit-rows! [emit! rows columns]
  (doseq [chunk (stream/chunks (RT/iter rows) stream/row-limit)]
    (emit! (cond-> chunk columns (vary-meta stream/schema-meta columns)))))


(defn- write-arrow-result!
  [task-name cursor {:keys [columns physical? batches inferred?]}]
  (let [decode (arrow/input-decoder columns physical?)
        consume (advancing-reducer batches)
        {:keys [file schema]}
        (stream/collect!
         (fn [_] (arrow/open-spill! (str "collet-" (name task-name)) columns inferred?))
         (fn [emit!]
           (emit! [])
           ;; Preserve the boundaries of incoming batches.
           (consume (fn [_ batch]
                      (emit-rows! emit! (logical-rows batch decode) (stream/replacement-schema batch)))
                    nil)
           ;; A close failure must still abort the uncommitted spill.
           (stream/close! cursor)))]
    (.deleteOnExit ^File file)
    (ArrowTaskResult. task-name schema file)))


(defn- arrow-result [task-name input]
  (let [{:keys [shape data]} (stream/classify-input input)]
    (if (= shape :value)
      (doall data)
      (stream/with-cursor [cur (if (= shape :rows) (with-meta [data] (meta data)) data)]
        (stream/call-with-writer-samples
         (fn [tails]
           (let [resolved (arrow/infer-batches (stream/discover-batches cur) tails)]
             (if (:columns resolved)
               (write-arrow-result! task-name cur resolved)
               ;; An untyped empty traversal is exhausted. Returning the input
               ;; here would reopen a view on the next read.
               []))))))))


(defn handle-task-result
  [task-name data {:keys [use-arrow keep-result]}]
  (if (not (or (sequential? data) (ds/dataset? data)))
    (when keep-result
      data)
    ;; process as a sequence
    (cond
      (and keep-result use-arrow)
      (if (skip-arrow-conversion? data)
        (doall data)
        (arrow-result task-name data))

      keep-result
      (doall data)

      :otherwise
      (do (doall data)
          nil))))


(defn dependencies-met?
  "Returns true when all of a durable task run's direct inputs completed."
  [task tasks]
  (every?
   (fn [input]
     (let [input-task (get tasks input)]
       (when-not input-task
         (throw (ex-info (str "Missing dependency: " input) {:input input})))
       (= (:task/status input-task) :completed)))
   (:task/inputs task)))


(defn has-dependants?
  "Returns true if the task has any dependants."
  [task-name tasks-graph]
  (seq (dep/immediate-dependents tasks-graph task-name)))


(defn all-completed?
  [tasks]
  (not-any? #(contains? #{:waiting :running} (:task/status %)) tasks))


(def ^:private terminal-run-statuses
  #{:done :failed :stopped})


(def ^:private terminal-task-statuses
  #{:completed :failed :skipped :interrupted})


(defrecord Context
  [store
   artifact-dir
   executor
   runs
   closed?
   dev?
   on-task-start
   on-task-complete
   on-task-error
   on-task-skipped])


(declare deref-run)


(defn- lookup-artifact [ctx {:output/keys [artifact materialize?]}]
  (let [source (artifact/read-artifact (:artifact-dir ctx) artifact)]
    (if materialize?
      ;; Preserve dataset lookup without retaining exhausted cells or a
      ;; second copy of the output for the whole lifetime of the run.
      (stream/call-with-close
       source
       (fn [handle]
         (stream/with-cursor [cur handle]
           (vary-meta (apply ds/concat-inplace (seq cur)) stream/schema-meta (stream/schema handle)))))
      source)))


(deftype Run [ctx id]
  IDeref
  (deref [this]
    (deref-run this))

  ILookup
  (valAt [this key]
    (.valAt this key nil))

  (valAt [_ key not-found]
    (if (= key :run/id)
      id
      (let [results (:results (get @(:runs ctx) id))
            output  (when results (get @results key))]
        (cond
          (contains? output :output/value) (:output/value output)
          (:output/artifact output) (lookup-artifact ctx output)
          :else not-found)))))


(defn- run-context
  [^Run run]
  (.-ctx run))


(defn- run-id
  [^Run run]
  (.-id run))


(defn- run-runtime
  [^Run run]
  (get @(:runs (run-context run)) (run-id run)))


(defn- completion-outcome
  [run]
  (when-let [runtime (run-runtime run)]
    (when (realized? (:completion runtime))
      @(:completion runtime))))


(defn deref-run
  [run]
  (let [runtime (or (run-runtime run)
                    (throw
                     (ex-info "Unknown pipeline run."
                              {:run-id (run-id run)})))
        outcome @(:completion runtime)]
    (if-let [error (:error outcome)]
      (throw error)
      (:run outcome))))


(defn context
  "Creates a process-lifetime runtime context."
  ([]
   (context {}))
  ([{:keys [store data-dir artifact-dir dev?
            on-task-start on-task-complete on-task-error on-task-skipped]
     :or   {dev? false}}]
   (let [explicit-store? (some? store)
         layout          (when data-dir
                           (artifact/data-layout data-dir))
         artifact-dir    (artifact/ensure-artifact-dir!
                          (or artifact-dir
                              (:artifact-dir layout)
                              (when explicit-store?
                                "./.collet/artifacts")
                              (:artifact-dir (artifact/data-layout "./.collet"))))
         store           (or store
                             (let [layout (or layout (artifact/data-layout "./.collet"))]
                               (datalevin/store {:dir (str (:db-dir layout))})))]
     (map->Context
      {:store            store
       :artifact-dir     artifact-dir
       :executor         (Executors/newCachedThreadPool)
       :runs             (atom {})
       :closed?          (atom false)
       :dev?             dev?
       :on-task-start    on-task-start
       :on-task-complete on-task-complete
       :on-task-error    on-task-error
       :on-task-skipped  on-task-skipped}))))


(defn- ensure-open-context!
  [ctx]
  (when @(:closed? ctx)
    (throw
     (ex-info "Context is closed."
              {:collet.error/type :collet.error/context-closed})))
  ctx)


(defn load-pipeline
  "Loads the latest or an exact persisted pipeline revision."
  ([ctx name]
   (ensure-open-context! ctx)
   (store/load-pipeline (:store ctx) name))
  ([ctx name version]
   (ensure-open-context! ctx)
   (store/load-pipeline (:store ctx) name version)))


(defn read-output
  "Resolve an active task output reference to its decoded value or dataset view.

  Task inputs and run lookup perform this resolution automatically. This function
  is the explicit API for output references obtained from the Store while their
  owning Context remains open."
  [ctx output]
  (ensure-open-context! ctx)
  (let [output-ref (or (:output/ref output) output)]
    (when output-ref
      (let [[attribute id] output-ref
            artifact       (if (= :artifact/id attribute)
                             (store/get-artifact (:store ctx) id)
                             (throw (ex-info "Unsupported task output reference."
                                             {:collet.error/type :collet.error/unknown-output
                                              :output-ref        output-ref})))]
        (when-not artifact
          (throw (ex-info "Output artifact metadata is missing."
                          {:collet.error/type :collet.error/unknown-output
                           :output-ref        output-ref})))
        (when-not (contains? @(:runs ctx) (:artifact/run-id artifact))
          (throw (ex-info "Output artifact is not active in this Context."
                          {:collet.error/type :collet.error/unknown-output
                           :output-ref        output-ref})))
        (artifact/read-artifact (:artifact-dir ctx) artifact)))))


(defn- root-cause
  [error]
  (->> (iterate ex-cause error)
       (take-while identity)
       last))


(defn- sanitized-error
  [error task-name]
  (let [root (root-cause error)
        data (ex-data error)]
    (cond-> {:message (or (ex-message root) (str root))
             :task    (or (:task data) task-name)
             :type    (some-> root
                              class
                              .getName)}
      (:action data) (assoc :action (:action data))
      (:code data) (assoc :code (:code data))
      (:collet.error/type data) (assoc :code (:collet.error/type data))
      (= :collet.error/arrow-invalid-value (:collet.error/type data))
      (merge (select-keys data [:path :expected :actual-class :reason :hint])))))


(defn- safe-callback
  [callback task]
  (when (fn? callback)
    (try
      (binding [stream/*resources* nil]
        (callback task))
      (catch Throwable error
        (ml/log :collet/task-callback-failed
                :task (:task/name task)
                :message (ex-message error))))))


(def ^:private completed-runtime-keys
  [:completion :results])


(defn- keep-state-task-names
  [runtime]
  (into #{}
        (keep (fn [[task-name task]]
                (when (:keep-state task)
                  task-name)))
        (:tasks runtime)))


(defn- delete-released-artifacts!
  [ctx run-id artifacts]
  (when (seq artifacts)
    (try
      (artifact/delete-artifacts! (:artifact-dir ctx) artifacts)
      (catch Throwable error
        (ml/log :collet/artifact-cleanup-failed
                :run-id run-id
                :message (ex-message error))))))


(defn- log-run-state! [ctx run]
  (ml/with-context (:trace (get @(:runs ctx) (:run/id run)))
                   (ml/log :collet/run-state :run-id (:run/id run) :status (:run/status run))))


(defn- deliver-run! [ctx run-id run]
  (when-let [runtime (get @(:runs ctx) run-id)]
    (log-run-state! ctx run)
    (swap! (:runs ctx) update run-id #(select-keys % completed-runtime-keys))
    (deliver (:completion runtime) {:run run})))


(defn- finalize-terminal-run!
  [ctx run-id run-changes]
  (let [runtime             (get @(:runs ctx) run-id)
        retained-task-names (keep-state-task-names runtime)
        retained-task-ids   (if (seq retained-task-names)
                              (into #{}
                                    (keep (fn [task]
                                            (when (contains? retained-task-names (:task/name task))
                                              (:task/id task))))
                                    (store/get-task-runs (:store ctx) run-id))
                              #{})
        {:keys [run released-artifacts]}
        (store/finalize-run! (:store ctx)
                             run-id
                             run-changes
                             retained-task-ids)]
    (swap! (:results runtime) select-keys retained-task-names)
    (delete-released-artifacts! ctx run-id released-artifacts)
    (deliver-run! ctx run-id run)))


(defn- infrastructure-failure!
  [ctx run-id error]
  (when-let [runtime (get @(:runs ctx) run-id)]
    (when-some [halted-atom (:halted? runtime)]
      (reset! halted-atom true))
    (let [failure {:message "Pipeline persistence failed."
                   :type    (some-> error
                                    class
                                    .getName)
                   :cause   (sanitized-error error nil)}]
      (ml/log :collet/persistence-failed :run-id run-id :error failure)
      (try
        (let [run (store/update-run! (:store ctx)
                                     run-id
                                     {:run/status :failed
                                      :run/finished-at
                                      (System/currentTimeMillis)
                                      :run/error failure})]
          (deliver-run! ctx run-id run))
        (catch Throwable _
          (deliver (:completion runtime) {:error error}))))))


(defn- durable-tasks-by-name
  [ctx run-id]
  (into {}
        (map (juxt :task/name identity))
        (store/get-task-runs (:store ctx) run-id)))


(defn- skip-downstream-tasks!
  [ctx run-id task-name]
  (let [runtime    (get @(:runs ctx) run-id)
        dependants (dep/transitive-dependents (:graph runtime) task-name)
        tasks      (durable-tasks-by-name ctx run-id)
        now        (System/currentTimeMillis)]
    (doseq [dependent dependants
            :let      [task (get tasks dependent)]
            :when     (= :waiting (:task/status task))]
      (let [task' (store/update-task! (:store ctx)
                                      (:task/id task)
                                      {:task/status      :skipped
                                       :task/finished-at now})]
        (safe-callback (:on-task-skipped ctx) task')))))


(defn- input-output-refs
  [task tasks-by-id]
  (into {}
        (map (fn [input-id]
               (let [input-task (get tasks-by-id input-id)]
                 [(:task/name input-task) (:task/output input-task)])))
        (:task/inputs task)))


(defn- task-inputs
  [ctx task input-refs]
  (let [inputs (:inputs task)
        refs   (mapv (fn [input]
                       (if-let [entry (find input-refs input)]
                         (or (val entry)
                             (throw (ex-info "Completed task has no durable output."
                                             {:collet.error/type :collet.error/missing-task-output
                                              :task              (:name task)
                                              :input             input})))
                         (throw (ex-info "Missing durable task input."
                                         {:collet.error/type :collet.error/missing-task-input
                                          :task              (:name task)
                                          :input             input}))))
                     inputs)]
    (zipmap inputs (map #(read-output ctx %) refs))))


(defn- non-durable-output!
  [message data]
  (throw (ex-info message
                  (assoc data :collet.error/type :collet.error/non-durable-output))))


(defn- stream-output!
  "Keep scalar results in memory. Resolve a record schema only on the first
  flush, including an empty result whose schema arrives during traversal."
  [task-name schema-override read-source-schema cursor reduce-rows]
  (let [kind   (volatile! (when schema-override :dataset))
        open   (fn [batch]
                 (let [declared (or schema-override (read-source-schema))]
                   (arrow/open-spill! (str "collet-" (name task-name))
                                      (or declared (schema/infer batch))
                                      (nil? declared))))
        output (stream/collect!
                open
                (fn [emit!]
                  (let [rows (stream/buffered-rows!
                              emit!
                              {:first-limit schema/sample-limit
                               :sample?     #(not (or schema-override (read-source-schema)))}
                              (fn [append init]
                                (reduce-rows
                                 (fn
                                   ([acc rows columns]
                                    ;; Keep a late replacement out of adjacent declared batches.
                                    (let [acc (append acc)]
                                      (emit-rows! emit! rows columns)
                                      acc))
                                   ([acc row]
                                    (when (and (nil? @kind) (or cursor (some? row)))
                                      ;; Inside a batch every item is a record, including
                                      ;; an invalid nil that must reach schema validation.
                                      (vreset! kind (if (or cursor (map? row)) :dataset :scalar)))
                                    (if (= :dataset @kind)
                                      (append acc row)
                                      (conj! acc row))))
                                 init)))]
                    (if (or (= :dataset @kind) (read-source-schema))
                      (do (emit! rows)
                          (when cursor (stream/close! cursor)))
                      rows))))]
    (if-let [file (:file output)]
      {:output/kind :dataset :output/file file :output/schema (:schema output)}
      {:output/kind :scalar :output/value output})))


(defn- reduce-flat [accept acc item path]
  (cond
    (ds/dataset? item)
    (throw (ex-info "A flattened task output contains a nested dataset batch."
                    {:collet.error/type :collet.error/arrow-invalid-value
                     :path              path
                     :expected          "row map"
                     :actual-class      "dataset batch"
                     :reason            :nested-dataset-batch
                     :hint              "Emit rows before flattening, for example with collet.stream/rows."}))
    (sequential? item)
    (loop [acc   acc
           index 0
           items (seq item)]
      (if items
        (recur (reduce-flat accept acc (first items) (conj path index))
               (inc index)
               (next items))
        acc))

    :else (accept acc item)))


(defn- flattened-iterator-output [task result]
  (let [output-columns (some-> (get-in task [:spec :arrow-columns])
                               schema/normalize
                               schema/public)
        decode         (arrow/input-decoder (stream/schema result) (stream/physical? result))]
    (stream/call-with-writer-samples
     (fn [_]
       (stream-output! (:name task)
                       output-columns
                       #(schema/complete (stream/schema result))
                       nil
                       (fn [accept init]
                         (transduce (map-indexed vector)
                                    (completing
                                     (fn [acc [index item]]
                                       (if (ds/dataset? item)
                                         (reduce accept acc (logical-rows item decode))
                                         (reduce-flat accept acc item [index]))))
                                    init
                                    result)))))))


(defn- write-batches! [task-name data output-columns]
  (stream/with-cursor [cursor data]
    (stream/call-with-writer-samples
     (fn [tails]
       (let [{:keys [columns physical? batches]} (arrow/batch-input cursor output-columns cursor tails)
             consume (advancing-reducer batches)
             decode  (arrow/input-decoder columns physical?)]
         (stream-output! task-name
                         output-columns
                         (constantly columns)
                         cursor
                         (fn [accept init]
                           (consume (fn [acc batch]
                                      (let [rows (logical-rows batch decode)]
                                        (if-let [late (when-not output-columns (stream/replacement-schema batch))]
                                          (accept acc rows late)
                                          (reduce accept acc rows))))
                                    init))))))))


(defn- write-dataset-output! [task-name shape data schema-override]
  (let [output-columns (some-> schema-override
                               schema/normalize
                               schema/public)]
    (cond
      (= shape :batches) (write-batches! task-name data output-columns)
      (and (nil? output-columns) (:iteration (meta data)) (::schema/mapped? (stream/schema data)))
      ;; Keep the batch hint next to its row until the ordinary mapped
      ;; writer freezes the sample. Mapper still pulls only one row ahead.
      (let [metadata (meta data)]
        (write-batches! task-name (map #(with-meta [%] (stream/schema-meta {} (stream/metadata-schema metadata))) data) nil))
      (stream/managed? data) (write-batches! task-name (with-meta [data] (meta data)) output-columns)
      :else
      (let [metadata (meta data)]
        (stream/call-with-writer-samples
         (fn [_]
           (stream-output! task-name
                           output-columns
                           #(schema/complete (stream/metadata-schema metadata))
                           nil
                           (advancing-reducer data))))))))


(defn- retained-dataset [dataset output override]
  ;; The materialized result bypasses the artifact reader. Reuse the
  ;; exported description unless the writer projected a different shape.
  (if-let [columns (stream/schema dataset)]
    (let [public (if override (schema/public columns) (:output/schema output))]
      (if (identical? columns public) dataset (vary-meta dataset stream/schema-meta public)))
    dataset))


(defn- format-sequence-output
  [task result keep-result? use-arrow?]
  (let [result               (if (:iteration (meta result)) (with-meta (or (seq result) ()) (meta result)) result)
        formatted            (if (sequential? result)
                               (case (:state-format task)
                                 :latest (last result)
                                 :flatten (flatten result)
                                 result)
                               result)
        schema-override      (get-in task [:spec :arrow-columns])
        skip?                (skip-arrow-conversion? formatted)
        {:keys [shape data]} (if (and keep-result? (or use-arrow? skip?))
                               (stream/classify-input formatted)
                               {:shape :value :data formatted})
        records?             (and keep-result?
                                  (or (not= shape :value)
                                      (and schema-override (sequential? data))))]
    (when (and skip? records?)
      (non-durable-output! "A retained record dataset cannot skip Arrow conversion." {:task (:name task)}))
    (if (and use-arrow? records?)
      ;; Keep only a materialized dataset for lookup, never a lazy input head.
      (let [dataset (when (ds/dataset? data) data)
            replay? (and dataset (stream/deferred-cells? dataset))
            output  (write-dataset-output! (:name task) shape data schema-override)]
        (cond
          (not (and dataset (= :dataset (:output/kind output)))) output
          replay? (assoc output :output/materialize? true)
          :else (assoc output :output/value (retained-dataset dataset output schema-override))))
      {:output/kind  (if keep-result? :scalar :transient)
       :output/value (if (sequential? data) (doall data) data)})))


(defn- format-task-output [runtime task result]
  (try
    (let [iteration?   (:iteration (meta result))
          use-arrow?   (get-in runtime [:pipeline :use-arrow])
          keep-result? (or (:keep-state task) (has-dependants? (:name task) (:graph runtime)))]
      (cond
        (and iteration? (= :latest (:state-format task)))
        (format-sequence-output (dissoc task :state-format)
                                (reduce (fn [_ item] item) nil result)
                                keep-result?
                                use-arrow?)

        (and iteration? keep-result? use-arrow? (= :flatten (:state-format task)))
        (flattened-iterator-output task result)

        :else
        (format-sequence-output task result keep-result? use-arrow?)))
    (catch ExceptionInfo e
      (if (= :collet.error/arrow-invalid-value (:collet.error/type (ex-data e)))
        (let [spec   (:spec task)
              path   (:return spec)
              action (or (when (and (vector? path) (= :state (first path))) (second path))
                         (:name (last (:actions spec))))]
          (throw (ex-info (ex-message e) (merge {:task (:name task) :action action} (ex-data e)) e)))
        (throw e)))))


(defn scratch-output!
  "Apply normal task handoff in an owned transient artifact area, without Store writes."
  [artifact-dir pipeline task result]
  (let [retained? (or (:keep-state task) (some #(some #{(:name task)} (:inputs %)) (:tasks pipeline)))
        output    (format-task-output {:pipeline (update pipeline :use-arrow #(if (nil? %) true %)) :graph (dep/graph)}
                                      (assoc task
                                        :spec (or (:spec task) task)
                                        :keep-state retained?)
                                      result)]
    (try
      (let [publication (when (#{:dataset :scalar} (:output/kind output))
                          (artifact/publish-output! artifact-dir (UUID/randomUUID) (UUID/randomUUID) output))
            artifact    (:artifact publication)
            value       (:output/value output)
            reader      (if artifact
                          (stream/reader-factory #(artifact/read-artifact artifact-dir artifact)
                                                 #(artifact/delete-artifacts! artifact-dir [artifact]))
                          (stream/reader-factory (constantly value)
                                                 #(when (stream/managed? value) (stream/close! value))))]
        (cond-> {:artifact-dir   artifact-dir
                 :reader         reader
                 :representation (if (= :dataset (:output/kind output)) "dataset-batches" "value")}
          publication (assoc :artifact artifact)
          (nil? publication) (assoc :value value)))
      (finally (when-let [file (:output/file output)] (.delete ^File file))))))


(defn read-scratch-output [output]
  ((:reader output)))


(defn close-scratch-output! [output]
  (stream/close! (:reader output)))


(defn- handle-task-error!
  [ctx run-id task error]
  (let [task-name (:name task)
        root      (root-cause error)
        now       (System/currentTimeMillis)]
    (if (instance? InterruptedException root)
      (let [durable-task (some->> (store/get-task-runs (:store ctx) run-id)
                                  (utils/find-first #(= task-name
                                                        (:task/name %))))]
        (when-not (contains? terminal-task-statuses (:task/status durable-task))
          (store/update-task! (:store ctx)
                              (:task/id durable-task)
                              {:task/status      :interrupted
                               :task/finished-at now})))
      (let [failure (sanitized-error error task-name)
            task'   (store/update-task! (:store ctx)
                                        (:task/id task)
                                        {:task/status      :failed
                                         :task/finished-at now
                                         :task/error       failure})]
        (if (:skip-on-error task)
          (do
            (skip-downstream-tasks! ctx run-id task-name)
            (safe-callback (:on-task-error ctx) task'))
          (do
            (store/update-run! (:store ctx)
                               run-id
                               {:run/status      :failed
                                :run/finished-at now
                                :run/error       failure})
            (safe-callback (:on-task-error ctx) task')))))))


(defn- complete-run-task!
  [ctx run-id runtime {task-name :name task-id :task/id} retry-count output]
  (try
    (if (= :stopped (:run/status (store/get-run (:store ctx) run-id)))
      (store/update-task! (:store ctx)
                          task-id
                          {:task/status      :interrupted
                           :task/finished-at (System/currentTimeMillis)})
      (let [publication (when (#{:dataset :scalar} (:output/kind output))
                          (artifact/publish-output! (:artifact-dir ctx) run-id task-id output))
            task'       (store/complete-task!
                         (:store ctx)
                         task-id
                         (cond-> {:task/status      :completed
                                  :task/retry-count retry-count
                                  :task/outcome     :computed
                                  :task/finished-at (System/currentTimeMillis)}
                           publication
                           (merge publication
                                  {:task/output-records (get-in publication [:artifact :artifact/records])
                                   :task/output-bytes   (get-in publication [:artifact :artifact/bytes])})))]
        ;; A dependant resolves the artifact reference after the completion transaction.
        (swap! (:results runtime)
          assoc
          task-name
          (if (contains? output :output/value)
            {:output/value (:output/value output)}
            (cond-> {:output/artifact (:artifact publication)}
              (:output/materialize? output) (assoc :output/materialize? true))))

        (safe-callback (:on-task-complete ctx) task')))
    (finally
     (when-let [file (:output/file output)]
       (.delete ^File file)))))


(defn- execute-run-task!
  [ctx run-id task input-refs]
  (let [runtime     (get @(:runs ctx) run-id)
        task-name   (:name task)
        retry-count (atom 0)]
    (try
      ;; Publication and completion callbacks can still consume live task output.
      (stream/with-resources
       (let [outcome (try
                       (let [trace    (assoc (:trace runtime)
                                        :run-id run-id
                                        :task-id (:task/id task)
                                        :task task-name
                                        :pipeline (get-in runtime [:pipeline :name])
                                        :version (get-in runtime [:pipeline :version]))
                             task-ctx {:config          (:config runtime)
                                       :collet/on-retry (fn []
                                                          (let [n (swap! retry-count inc)]
                                                            (store/update-task! (:store ctx) (:task/id task) {:task/retry-count n})))
                                       :state           {}
                                       :inputs          (task-inputs ctx task input-refs)
                                       :store           (:store ctx)}]
                         (ml/with-context trace
                                          {:output (->> ((:task-fn task) task-ctx)
                                                        (format-task-output runtime task))}))
                       (catch Throwable error
                         {:error error}))]
         (if-let [error (:error outcome)]
           (do (store/update-task! (:store ctx) (:task/id task) {:task/retry-count @retry-count})
               (handle-task-error! ctx run-id task error))
           (complete-run-task! ctx run-id runtime task @retry-count (:output outcome)))))
      (catch Throwable error
        (infrastructure-failure! ctx run-id error)))))


(defn- start-ready-task!
  [ctx run-id {task-name :task/name task-id :task/id} input-refs]
  (let [runtime (get @(:runs ctx) run-id)
        task'   (store/update-task! (:store ctx)
                                    task-id
                                    {:task/status :running
                                     :task/retry-count 0
                                     :task/started-at
                                     (System/currentTimeMillis)})]
    (safe-callback (:on-task-start ctx) task')
    (let [task (assoc (get (:tasks runtime) task-name) :task/id task-id)
          task-futures (:task-futures runtime)
          pending? (atom true)
          unregister! #(swap! task-futures dissoc task-name)
          ^FutureTask future
          (proxy [FutureTask] [^Runnable #(execute-run-task! ctx run-id task input-refs) nil]
            (done []
              ;; Cancellation retires a queued task. Once the executor claims
              ;; the task, it retires the entry after the task exits.
              (when (compare-and-set! pending? true false)
                (unregister!))))]
      (swap! task-futures assoc task-name future)
      (try
        (.execute ^ExecutorService (:executor ctx)
                  (fn []
                    (when (compare-and-set! pending? true false)
                      (try
                        (.run future)
                        (finally (unregister!))))))
        (catch Throwable error
          (.cancel future false)
          (throw error))))))


(defn- aborting-task-failure?
  [runtime tasks]
  (some (fn [task]
          (and (= :failed (:task/status task))
               (not (:skip-on-error
                     (get (:tasks runtime) (:task/name task))))))
        tasks))


(defn- schedule-ready-tasks!
  [ctx run-id tasks max-parallelism]
  (let [tasks-by-id (into {} (map (juxt :task/id identity)) tasks)
        running     (count (filter #(= :running (:task/status %)) tasks))
        available   (max 0 (- max-parallelism running))
        ready       (->> tasks
                         (filter #(and (= :waiting (:task/status %))
                                       (dependencies-met? % tasks-by-id)))
                         (take available))]
    (doseq [task ready]
      (start-ready-task! ctx run-id task (input-output-refs task tasks-by-id)))))


(defn- run-scheduler!
  [ctx run-id]
  (let [runtime (get @(:runs ctx) run-id)]
    (try
      (loop []
        (let [run (store/get-run (:store ctx) run-id)]
          (cond
            (contains? terminal-run-statuses (:run/status run))
            (if (seq @(:task-futures runtime))
              (do
                (when (#{:failed :stopped} (:run/status run))
                  (doseq [[_ ^Future future] @(:task-futures runtime)]
                    (.cancel future true)))
                (Thread/sleep 50)
                (recur))
              (finalize-terminal-run! ctx run-id {}))

            @(:halted? runtime)
            nil

            (= :paused (:run/status run))
            (do
              (Thread/sleep 50)
              (recur))

            :else
            (let [tasks     (store/get-task-runs (:store ctx) run-id)
                  aborting? (aborting-task-failure? runtime tasks)]
              (when-not aborting?
                (schedule-ready-tasks! ctx run-id tasks (get-in runtime [:pipeline :max-parallelism])))
              (if (and (not aborting?)
                       (all-completed? tasks)
                       (empty? @(:task-futures runtime)))
                (finalize-terminal-run!
                 ctx
                 run-id
                 {:run/status      :done
                  :run/finished-at (System/currentTimeMillis)})
                (do
                  (Thread/sleep 50)
                  (recur)))))))
      (catch InterruptedException _)
      (catch Throwable error
        (infrastructure-failure! ctx run-id error)))))


(defn start
  "Persists and starts a new run of an immutable compiled pipeline.
  `prepared-runtime` is a process-local execution state produced by the compiler;
  it contains rebuilt task functions and is never persisted."
  [ctx pipeline config prepared-runtime]
  (ensure-open-context! ctx)
  (let [store      (:store ctx)
        pipeline   (store/save-pipeline! store ctx pipeline)
        run-id     (random-uuid)
        now        (System/currentTimeMillis)
        task-ids   (into {}
                         (map (fn [{:keys [name]}]
                                [name (random-uuid)]))
                         (:tasks pipeline))
        run        {:run/id         run-id
                    :run/pipeline   {:pipeline/name    (:name pipeline)
                                     :pipeline/version (:version pipeline)}
                    :run/status     :running
                    :run/created-at now
                    :run/started-at now}
        task-runs  (mapv (fn [{:keys [name inputs]}]
                           {:task/id         (get task-ids name)
                            :task/run        run-id
                            :task/name       name
                            :task/status     :waiting
                            :task/inputs     (mapv task-ids (or inputs []))
                            :task/created-at now})
                         (:tasks pipeline))
        runtime    (merge prepared-runtime
                          {:pipeline     pipeline
                           :trace        (ml/local-context)
                           :config       config
                           :results      (atom {})
                           :task-futures (atom {})
                           :completion   (promise)
                           :halted?      (atom false)})
        run-handle (Run. ctx run-id)]
    (store/create-run! store run task-runs)
    (swap! (:runs ctx) assoc run-id runtime)
    (log-run-state! ctx run)
    (try
      (.submit ^ExecutorService (:executor ctx)
               ^Runnable
               #(run-scheduler! ctx run-id))
      (catch Throwable error
        (infrastructure-failure! ctx run-id error)))
    run-handle))


(defn pipe-status
  [run]
  (if-let [outcome (completion-outcome run)]
    (some-> outcome
            :run
            :run/status)
    (:run/status (store/get-run (:store (run-context run)) (run-id run)))))


(defn pipe-error
  [run]
  (if-let [outcome (completion-outcome run)]
    (some-> outcome
            :run
            :run/error)
    (:run/error (store/get-run (:store (run-context run)) (run-id run)))))


(defn pause
  [run]
  (let [ctx (run-context run)
        id  (run-id run)]
    (when (= :running (:run/status (store/get-run (:store ctx) id)))
      (log-run-state! ctx (store/update-run! (:store ctx) id {:run/status :paused})))
    run))


(defn resume
  [run]
  (let [ctx (run-context run)
        id  (run-id run)]
    (when (= :paused (:run/status (store/get-run (:store ctx) id)))
      (log-run-state! ctx (store/update-run! (:store ctx) id {:run/status :running})))
    run))


(defn stop
  [run]
  (let [ctx     (run-context run)
        id      (run-id run)
        runtime (run-runtime run)
        current (store/get-run (:store ctx) id)]
    (when (and runtime
               (not (contains? terminal-run-statuses (:run/status current))))
      (try
        (let [now  (System/currentTimeMillis)
              run' (store/update-run! (:store ctx)
                                      id
                                      {:run/status      :stopped
                                       :run/finished-at now})]
          (doseq [[_ ^Future future] @(:task-futures runtime)]
            (.cancel future true))
          (doseq [task (store/get-task-runs (:store ctx) id)]
            (case (:task/status task)
              :running
              (store/update-task! (:store ctx)
                                  (:task/id task)
                                  {:task/status      :interrupted
                                   :task/finished-at now})

              :waiting
              (let [task' (store/update-task! (:store ctx)
                                              (:task/id task)
                                              {:task/status      :skipped
                                               :task/finished-at now})]
                (safe-callback (:on-task-skipped ctx) task'))

              nil))
          run')
        (catch Throwable error
          (infrastructure-failure! ctx id error))))
    run))


(defn delete-pipeline!
  "Delete a version, or a whole pipeline with :latest-version, and its completed runs."
  [ctx name options]
  (ensure-open-context! ctx)
  (let [busy-run? (:busy-run? options)
        result    (store/delete-pipeline! (:store ctx)
                                          name
                                          (assoc options
                                            :busy-run?
                                            (fn [id]
                                              (or (and busy-run? (busy-run? id))
                                                  (when-let [runtime (get @(:runs ctx) id)]
                                                    (or (and (:completion runtime) (not (realized? (:completion runtime))))
                                                        (seq (some-> runtime
                                                                     :task-futures
                                                                     deref))))))))
        ids       (set (:run-ids result))]
    (swap! (:runs ctx) #(apply dissoc % ids))
    (try
      (artifact/delete-runs! (:artifact-dir ctx) ids)
      result
      (catch Exception error
        (ml/log :collet/artifact-cleanup-failed :run-ids ids :message (ex-message error))
        (assoc result
          :cleanup-warning
          "History was deleted, but some internal output files could not be removed. Check the server logs.")))))


(defn close
  "Stops active runs, closes the executor, and always closes the Store."
  [ctx]
  (when (compare-and-set! (:closed? ctx) false true)
    (try
      (try
        (doseq [[run-id _] @(:runs ctx)
                :let       [run (Run. ctx run-id)]
                :when      (not (contains? terminal-run-statuses (pipe-status run)))]
          (stop run))
        (finally
         (.shutdownNow ^ExecutorService (:executor ctx))
         (.awaitTermination ^ExecutorService (:executor ctx)
                            5
                            TimeUnit/SECONDS)
         (doseq [[run-id {:keys [results task-futures completion]}] @(:runs ctx)]
           (let [run                (store/get-run (:store ctx) run-id)
                 released-artifacts (when (and (contains? terminal-run-statuses (:run/status run))
                                               (empty? (some-> task-futures
                                                               deref)))
                                      (try
                                        (:released-artifacts (store/finalize-run! (:store ctx) run-id {} #{}))
                                        (catch Throwable error
                                          (ml/log :collet/artifact-cleanup-failed
                                                  :run-id run-id
                                                  :message (ex-message error))
                                          nil)))]
             (when results
               (reset! results {}))
             (delete-released-artifacts! ctx run-id released-artifacts)
             (when (and completion (not (realized? completion)))
               (deliver-run! ctx run-id run))))))
      (finally
       (store/close! (:store ctx)))))
  nil)
