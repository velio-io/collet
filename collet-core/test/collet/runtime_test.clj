(ns collet.runtime-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [collet.action :as action]
   [collet.actions.slicer :as slicer]
   [collet.arrow :as arrow]
   [collet.artifact :as artifact]
   [collet.core :as collet]
   [collet.runtime :as runtime]
   [collet.store :as store]
   [collet.store.datalevin :as datalevin]
   [collet.stream :as stream]
   [datalevin.core :as d]
   [tech.v3.dataset :as ds])
  (:import
   [java.io Closeable File]
   [java.nio.file FileVisitOption Files LinkOption Path]
   [java.nio.file.attribute FileAttribute]
   [java.util UUID]
   [java.util.concurrent AbstractExecutorService Executors Future ThreadPoolExecutor TimeUnit]))


(def task-gate (atom nil))


(def task-input-ready (atom nil))


(def active-tasks (atom 0))


(def max-active-tasks (atom 0))


(def task-executions (atom 0))


(def expansion-executions (atom 0))


(defn one []
  1)


(defn two []
  2)


(defn plus-two [value]
  (+ value 2))


(defn fail! []
  (throw (ex-info "boom" {:action :explode})))


(defn store? [value]
  (and (satisfies? store/PipelineStore value)
       (satisfies? store/RunStore value)))


(defn rows []
  [{:id 1} {:id 2}])


(defn empty-rows []
  [])


(defn record-execution []
  (swap! task-executions inc))


(defn counted-rows []
  (swap! task-executions inc)
  [{:id 1} {:id 2}])


(defn skipped-records []
  (with-meta (map identity [{:json {:a 1}}])
             {:collet.arrow/skip-conversion? true}))


(defn record-expansion []
  (swap! expansion-executions inc))


(defmethod action/action-fn :count-expansion
  [_]
  (fn [] nil))


(defmethod action/expand :count-expansion
  [task _]
  (update task
          :actions
          conj
          {:name :expansion-marker
           :type :custom
           :fn   'collet.runtime-test/record-expansion}))


(defn- faulting-store
  [delegate fault]
  (reify
   store/PipelineStore
   (save-pipeline! [_ ctx pipeline]
     (store/save-pipeline! delegate ctx pipeline))
   (load-pipeline [_ name]
     (store/load-pipeline delegate name))
   (load-pipeline [_ name version]
     (store/load-pipeline delegate name version))

   store/RunStore
   (close! [_]
     (store/close! delegate))
   (create-run! [_ run task-runs]
     (store/create-run! delegate run task-runs))
   (get-run [_ run-id]
     (store/get-run delegate run-id))
   (get-task-runs [_ run-id]
     (when-let [error (fault :get-task-runs {:run/id run-id})]
       (throw error))
     (store/get-task-runs delegate run-id))
   (update-run! [_ run-id changes]
     (when-let [error (fault :update-run changes)]
       (throw error))
     (store/update-run! delegate run-id changes))
   (update-task! [_ task-id changes]
     (when-let [error (fault :update-task changes)]
       (throw error))
     (store/update-task! delegate task-id changes))
   (complete-task! [_ task-id completion]
     (when-let [error (fault :complete-task completion)]
       (throw error))
     (store/complete-task! delegate task-id completion))
   (finalize-run! [_ run-id run-changes retained-task-ids]
     (when-let [error (fault :finalize-run
                             {:run/id            run-id
                              :run/changes       run-changes
                              :retained-task-ids retained-task-ids})]
       (throw error))
     (store/finalize-run! delegate run-id run-changes retained-task-ids))
   (get-artifact [_ artifact-id]
     (store/get-artifact delegate artifact-id))))


(defn gated-one
  []
  @(deref task-gate)
  1)


(defn gated-plus-two
  [value]
  @(deref task-gate)
  (+ value 2))


(defn gated-row-count
  [datasets]
  (let [row-count (reduce + (map ds/row-count datasets))]
    (deliver @task-input-ready row-count)
    @(deref task-gate)
    row-count))


(defn gated-fail!
  []
  @(deref task-gate)
  (fail!))


(defn counted-task
  []
  (let [active (swap! active-tasks inc)]
    (swap! max-active-tasks max active)
    (try
      (Thread/sleep 150)
      active
      (finally
       (swap! active-tasks dec)))))


(defn- temporary-store-path
  ^Path
  []
  (Files/createTempDirectory
   "collet-runtime-"
   (make-array FileAttribute 0)))


(defn- artifact-directory
  ^Path
  [ctx artifact]
  (.resolve ^Path (:artifact-dir ctx)
            (str "runs/"
                 (:artifact/run-id artifact)
                 "/tasks/"
                 (:artifact/task-id artifact)
                 "/"
                 (:artifact/id artifact))))


(defn- delete-store!
  [^Path path]
  (when (Files/exists path (make-array LinkOption 0))
    (with-open [paths (Files/walk path (make-array FileVisitOption 0))]
      (doseq [entry (sort-by str
                             #(compare %2 %1)
                             (iterator-seq (.iterator paths)))]
        (Files/deleteIfExists ^Path entry)))))


(defn- wait-until
  [pred]
  (loop [remaining 200]
    (when (and (not (pred)) (pos? remaining))
      (Thread/sleep 10)
      (recur (dec remaining))))
  (pred))


(defn- task-status
  [ctx run task-name]
  (->> (store/get-task-runs (:store ctx) (:run/id run))
       (some (fn [task]
               (when (= task-name (:task/name task))
                 (:task/status task))))))


(defn basic-pipeline
  ([]
   (basic-pipeline 1))
  ([version]
   (collet/compile-pipeline
    {:name    :orders
     :version version
     :tasks   [{:name       :fetch
                :keep-state true
                :actions    [{:name :fetch
                              :type :custom
                              :fn   'collet.runtime-test/one}]}
               {:name       :load
                :inputs     [:fetch]
                :keep-state true
                :actions    [{:name      :load
                              :type      :custom
                              :selectors '{value [:inputs :fetch]}
                              :params    '[value]
                              :fn        'collet.runtime-test/plus-two}]}
               {:name       :has-store
                :keep-state true
                :actions    [{:name      :has-store
                              :type      :custom
                              :selectors '{value [:store]}
                              :params    '[value]
                              :fn        'collet.runtime-test/store?}]}]})))


(deftest context-construction-opens-the-store
  (let [parent (temporary-store-path)
        path   (.resolve parent "db")
        db     (datalevin/store {:dir (str path)})
        ctx    (collet/context
                {:store db})]
    (try
      (is (Files/exists path (make-array LinkOption 0)))
      (is (map? ctx))
      (is (identical? db (:store ctx)))
      (is (= "./.collet/artifacts" (str (:artifact-dir ctx))))
      (finally
       (collet/close ctx)
       (delete-store! parent)))))


(deftest dev-context-replaces-an-existing-pipeline-revision
  (let [path        (temporary-store-path)
        db          (datalevin/store {:dir (str path)})
        ctx         (collet/context {:store db :dev? true})
        original    (basic-pipeline)
        replacement (assoc original :max-parallelism 1)]
    (try
      (is (true? (:dev? ctx)))
      (is (= :done (:run/status @(collet/start ctx original {}))))
      (is (= :done (:run/status @(collet/start ctx replacement {}))))
      (is (= replacement (collet/load-pipeline ctx :orders 1)))
      (is (= replacement (collet/load-pipeline ctx :orders)))
      (finally
       (collet/close ctx)
       (delete-store! path)))))


(deftest task-future-remains-registered-through-execution
  (let [run-id       (random-uuid)
        task-id      (random-uuid)
        task-name    :fast
        task-futures (atom {})
        runtime      {:tasks        {task-name {:name task-name}}
                      :task-futures task-futures}
        executor     (proxy [AbstractExecutorService] []
                       (shutdown [])
                       (shutdownNow [] [])
                       (isShutdown [] false)
                       (isTerminated [] false)
                       (awaitTermination [_ _] true)
                       (execute [command]
                         (.run ^Runnable command)))
        ctx          {:store    ::store
                      :executor executor
                      :runs     (atom {run-id runtime})}
        task         {:task/id   task-id
                      :task/name task-name}]
    (with-redefs-fn
      {#'store/update-task!
       (fn [_ _ changes]
         (merge task changes))
       #'runtime/execute-run-task!
       (fn [_ _ started-task _]
         (let [^Future future (get @task-futures (:name started-task))]
           (when (is (some? future))
             (is (.cancel future false))
             (is (identical? future (get @task-futures (:name started-task)))))))}
      #(do
         (#'runtime/start-ready-task! ctx run-id task {})
         (is (empty? @task-futures))))))


(deftest run-finalizes-when-a-task-is-cancelled-before-start
  (let [path     (temporary-store-path)
        ^ThreadPoolExecutor executor (Executors/newFixedThreadPool 1)
        ctx      (assoc (collet/context {:data-dir path}) :executor executor)
        pipeline (collet/compile-pipeline
                  {:name  :cancel-before-start
                   :tasks [{:name    :queued
                            :actions [{:name :queued
                                       :type :custom
                                       :fn   'collet.runtime-test/record-execution}]}]})]
    (try
      (reset! task-executions 0)
      (let [run        (collet/start ctx pipeline {})
            completion (get-in @(:runs ctx) [(:run/id run) :completion])]
        ;; The scheduler occupies the only worker, so the task must stay queued.
        (when (is (wait-until #(not (.isEmpty (.getQueue executor)))))
          (collet/stop run)
          (when (is (wait-until #(realized? completion)) "The run finalizes after the queued task is cancelled.")
            (is (= :stopped (:run/status @run)))
            (is (= :interrupted (task-status ctx run :queued)))
            (.shutdown executor)
            (is (.awaitTermination executor 5 TimeUnit/SECONDS))
            (is (zero? @task-executions)))))
      (finally
       (collet/close ctx)
       (delete-store! path)))))


(deftest durable-run-executes-through-the-store
  (let [path             (temporary-store-path)
        callbacks        (atom [])
        snapshot-readers (atom #{})
        db               (datalevin/store {:dir (str path)})
        observed-store   (faulting-store db
                                         (fn [operation _]
                                           (when (= :get-task-runs operation)
                                             (swap! snapshot-readers conj (Thread/currentThread)))
                                           nil))
        ctx              (collet/context
                          {:store            observed-store
                           :on-task-start    #(swap! callbacks conj [:start (:task/name %)])
                           :on-task-complete #(swap! callbacks conj
                                                [:complete (:task/name %)])})]
    (try
      (let [run    (collet/start ctx (basic-pipeline) {:secret "not-persisted"})
            result @run
            tasks  (store/get-task-runs db (:run/id result))]
        (is (= 1 (count @snapshot-readers)) "The scheduler owns the task snapshot reads.")
        (is (instance? UUID (:run/id result)))
        (is (= :done (:run/status result)))
        (is (= {:pipeline/name :orders :pipeline/version 1}
               (:run/pipeline result)))
        (is (= :done (collet/pipe-status run)))
        (is (nil? (collet/pipe-error run)))
        (is (= 1 (:fetch run)))
        (is (= 3 (:load run)))
        (is (true? (:has-store run)))
        (is (= #{:completion :results}
               (-> @(:runs ctx)
                   (get (:run/id result))
                   keys
                   set)))
        (is (every? #(= :completed (:task/status %)) tasks))
        (is (= #{[:start :fetch] [:complete :fetch]
                 [:start :load] [:complete :load]
                 [:start :has-store] [:complete :has-store]}
               (set @callbacks)))
        (is (not-any? #(contains? % :secret) (cons result tasks)))
        (is (not-any? #(contains? % :result) (cons result tasks))))
      (finally
       (collet/close ctx)
       (delete-store! path)))))


(deftest run-lookup-preserves-nil-and-false
  (let [path     (temporary-store-path)
        ctx      (collet/context {:data-dir path})
        values   {:nil-result nil :false-result false}
        pipeline (collet/compile-pipeline
                  {:name  :result-cache
                   :tasks (mapv (fn [[task-name value]]
                                  {:name       task-name
                                   :keep-state true
                                   :actions    [{:name :value :type :clj/identity :params [value]}]})
                                values)})]
    (try
      (let [run     (collet/start ctx pipeline {})
            result  @run
            results @(get-in @(:runs ctx) [(:run/id result) :results])]
        (is (= :done (:run/status result)))
        (doseq [[task-name value] values]
          (is (= {:output/value value} (get results task-name)))
          (is (= value (get run task-name ::missing))))
        (is (= ::missing (get run :missing-task ::missing))))
      (finally
       (collet/close ctx)
       (delete-store! path)))))


(deftest only-retained-results-publish-artifacts
  (let [path     (temporary-store-path)
        ctx      (collet/context {:data-dir path})
        pipeline (collet/compile-pipeline
                  {:name :retained-results
                   :tasks
                   [{:name    :unused
                     :actions [{:name :unused
                                :type :custom
                                :fn   'collet.runtime-test/record-execution}]}
                    {:name    :source
                     :actions [{:name :source
                                :type :custom
                                :fn   'collet.runtime-test/record-execution}]}
                    {:name    :dependent
                     :inputs  [:source]
                     :actions [{:name      :dependent
                                :type      :custom
                                :selectors '{value [:inputs :source]}
                                :params    '[value]
                                :fn        'collet.runtime-test/plus-two}]}
                    {:name       :kept
                     :keep-state true
                     :actions    [{:name :kept
                                   :type :custom
                                   :fn   'collet.runtime-test/record-execution}]}]})]
    (try
      (reset! task-executions 0)
      (let [run     (collet/start ctx pipeline {})
            result  @run
            by-name (into {}
                          (map (juxt :task/name identity))
                          (store/get-task-runs (:store ctx) (:run/id result)))]
        (is (= :done (:run/status result)))
        (is (nil? (:task/output (get by-name :unused))))
        (is (nil? (:task/output (get by-name :dependent))))
        (is (nil? (:task/output (get by-name :source))))
        (is (some? (:task/output (get by-name :kept))))
        (is (nil? (:source run)))
        (is (some? (:kept run)))
        (is (= :computed (:task/outcome (get by-name :source))))
        (is (= :computed (:task/outcome (get by-name :kept)))))
      (finally
       (collet/close ctx)
       (delete-store! path)))))


(deftest dataset-handoff-remains-until-running-readers-quiesce
  (let [path     (temporary-store-path)
        ctx      (collet/context {:data-dir path})
        pipeline (collet/compile-pipeline
                  {:name      :dataset-handoff-lifecycle
                   :use-arrow true
                   :tasks     [{:name    :source
                                :actions [{:name :source
                                           :type :custom
                                           :fn   'collet.runtime-test/rows}]}
                               {:name       :count-rows
                                :inputs     [:source]
                                :keep-state true
                                :actions    [{:name      :count-rows
                                              :type      :custom
                                              :selectors '{datasets [:inputs :source]}
                                              :params    '[datasets]
                                              :fn        'collet.runtime-test/gated-row-count}]}]})]
    (try
      (reset! task-gate (promise))
      (reset! task-input-ready (promise))
      (let [run (collet/start ctx pipeline {})]
        (is (= 2 (deref @task-input-ready 10000 ::timeout)))
        (let [tasks      (into {}
                               (map (juxt :task/name identity))
                               (store/get-task-runs (:store ctx) (:run/id run)))
              source     (get tasks :source)
              output-ref (:task/output source)
              artifact   (store/get-artifact (:store ctx) (second output-ref))
              directory  (artifact-directory ctx artifact)]
          (is (= :artifact/id (first output-ref)))
          (is (= :dataset (:artifact/kind artifact)))
          (is (Files/exists directory (make-array LinkOption 0)))
          (is (= [{:id 1} {:id 2}]
                 (mapv #(into {} %)
                       (mapcat ds/rows (collet/read-output ctx output-ref)))))

          (deliver @task-gate true)
          (is (= :done (:run/status @run)))
          (is (= 2 (:count-rows run)))
          (is (nil? (store/get-task-output (:store ctx) (:task/id source))))
          (is (nil? (store/get-artifact (:store ctx) (second output-ref))))
          (is (not (Files/exists directory
                                 (make-array LinkOption 0))))))
      (finally
       (deliver @task-gate true)
       (collet/close ctx)
       (delete-store! path)))))


(deftest store-release-failure-preserves-metadata-and-files
  (let [path          (temporary-store-path)
        db            (datalevin/store {:dir (str (.resolve path "db"))})
        artifact-dir  (.resolve path "artifacts")
        release-error (ex-info "release failed" {})
        ctx           (collet/context
                       {:store
                        (faulting-store
                         db
                         (fn [operation _]
                           (when (= :finalize-run operation)
                             release-error)))
                        :artifact-dir artifact-dir})
        pipeline      (collet/compile-pipeline
                       {:name  :store-release-failure
                        :tasks [{:name    :source
                                 :actions [{:name :source
                                            :type :custom
                                            :fn   'collet.runtime-test/one}]}
                                {:name    :dependent
                                 :inputs  [:source]
                                 :actions [{:name      :dependent
                                            :type      :custom
                                            :selectors '{value [:inputs :source]}
                                            :params    '[value]
                                            :fn        'collet.runtime-test/plus-two}]}]})]
    (try
      (let [run       (collet/start ctx pipeline {})
            result    @run
            tasks     (store/get-task-runs db (:run/id result))
            source    (some #(when (= :source (:task/name %)) %) tasks)
            output    (:task/output source)
            artifact  (store/get-artifact db (second output))
            directory (artifact-directory ctx artifact)]
        (is (= :failed (:run/status result)))
        (is (= "Pipeline persistence failed."
               (get-in result [:run/error :message])))
        (is (= "release failed" (get-in result [:run/error :cause :message])))
        (is (= :artifact/id (first output)))
        (is (= artifact (store/get-artifact db (second output))))
        (is (Files/exists directory (make-array LinkOption 0)))
        (collet/close ctx)
        (let [reopened (collet/context {:data-dir path})]
          (try
            (is (= artifact
                   (store/get-artifact (:store reopened) (second output))))
            (let [read-error (try
                               (collet/read-output reopened output)
                               nil
                               (catch clojure.lang.ExceptionInfo error
                                 error))]
              (is (= :collet.error/unknown-output
                     (:collet.error/type (ex-data read-error)))))
            (finally
             (collet/close reopened)))))
      (finally
       (collet/close ctx)
       (delete-store! path)))))


(deftest filesystem-delete-failure-leaves-an-invisible-orphan
  (let [path     (temporary-store-path)
        ctx      (collet/context {:data-dir path})
        pipeline (collet/compile-pipeline
                  {:name  :filesystem-release-failure
                   :tasks [{:name    :source
                            :actions [{:name :source
                                       :type :custom
                                       :fn   'collet.runtime-test/one}]}
                           {:name       :dependent
                            :inputs     [:source]
                            :keep-state true
                            :actions    [{:name      :dependent
                                          :type      :custom
                                          :selectors '{value [:inputs :source]}
                                          :params    '[value]
                                          :fn        'collet.runtime-test/gated-plus-two}]}]})]
    (try
      (reset! task-gate (promise))
      (let [run (collet/start ctx pipeline {})]
        (is (wait-until #(= :running (task-status ctx run :dependent))))
        (let [source     (some #(when (= :source (:task/name %)) %)
                               (store/get-task-runs (:store ctx) (:run/id run)))
              output-ref (:task/output source)
              artifact   (store/get-artifact (:store ctx) (second output-ref))
              directory  (artifact-directory ctx artifact)]
          (is (Files/exists directory (make-array LinkOption 0)))
          (with-redefs [artifact/delete-artifacts!
                        (fn [_ _]
                          (throw (ex-info "delete failed" {})))]
            (deliver @task-gate true)
            (is (= :done (:run/status @run))))
          (is (nil? (store/get-task-output (:store ctx) (:task/id source))))
          (is (nil? (store/get-artifact (:store ctx) (second output-ref))))
          (is (Files/exists directory (make-array LinkOption 0)))))
      (finally
       (deliver @task-gate true)
       (collet/close ctx)
       (delete-store! path)))))


(deftest failed-run-releases-ordinary-handoff-artifacts
  (let [path     (temporary-store-path)
        ctx      (collet/context {:data-dir path})
        pipeline (collet/compile-pipeline
                  {:name  :failed-handoff-cleanup
                   :tasks [{:name    :source
                            :actions [{:name :source
                                       :type :custom
                                       :fn   'collet.runtime-test/one}]}
                           {:name    :explode
                            :inputs  [:source]
                            :actions [{:name :explode
                                       :type :custom
                                       :fn   'collet.runtime-test/gated-fail!}]}]})]
    (try
      (reset! task-gate (promise))
      (let [run (collet/start ctx pipeline {})]
        (is (wait-until #(= :running (task-status ctx run :explode))))
        (let [source     (some #(when (= :source (:task/name %)) %)
                               (store/get-task-runs (:store ctx) (:run/id run)))
              output-ref (:task/output source)
              artifact   (store/get-artifact (:store ctx) (second output-ref))
              directory  (artifact-directory ctx artifact)]
          (is (Files/exists directory (make-array LinkOption 0)))
          (deliver @task-gate true)
          (is (= :failed (:run/status @run)))
          (is (nil? (store/get-task-output (:store ctx) (:task/id source))))
          (is (nil? (store/get-artifact (:store ctx) (second output-ref))))
          (is (not (Files/exists directory
                                 (make-array LinkOption 0))))))
      (finally
       (deliver @task-gate true)
       (collet/close ctx)
       (delete-store! path)))))


(deftest stopped-run-releases-ordinary-handoff-artifacts
  (let [path     (temporary-store-path)
        ctx      (collet/context {:data-dir path})
        pipeline (collet/compile-pipeline
                  {:name  :stopped-handoff-cleanup
                   :tasks [{:name    :source
                            :actions [{:name :source
                                       :type :custom
                                       :fn   'collet.runtime-test/one}]}
                           {:name    :dependent
                            :inputs  [:source]
                            :actions [{:name :dependent
                                       :type :custom
                                       :fn   'collet.runtime-test/gated-one}]}]})]
    (try
      (reset! task-gate (promise))
      (let [run (collet/start ctx pipeline {})]
        (is (wait-until #(= :running (task-status ctx run :dependent))))
        (let [source     (some #(when (= :source (:task/name %)) %)
                               (store/get-task-runs (:store ctx) (:run/id run)))
              output-ref (:task/output source)
              artifact   (store/get-artifact (:store ctx) (second output-ref))
              directory  (artifact-directory ctx artifact)]
          (is (Files/exists directory (make-array LinkOption 0)))
          (collet/stop run)
          (is (= :stopped (:run/status @run)))
          (is (nil? (store/get-task-output (:store ctx) (:task/id source))))
          (is (nil? (store/get-artifact (:store ctx) (second output-ref))))
          (is (not (Files/exists directory
                                 (make-array LinkOption 0))))))
      (finally
       (deliver @task-gate true)
       (collet/close ctx)
       (delete-store! path)))))


(deftest identical-runs-publish-distinct-run-owned-dataset-artifacts
  (let [path     (temporary-store-path)
        ctx      (collet/context {:data-dir path})
        pipeline (collet/compile-pipeline
                  {:name  :run-owned-datasets
                   :tasks [{:name       :fetch
                            :keep-state true
                            :actions    [{:name :fetch
                                          :type :custom
                                          :fn   'collet.runtime-test/counted-rows}]}]})]
    (try
      (reset! task-executions 0)
      (let [run-1       (collet/start ctx pipeline {})
            result-1    @run-1
            task-1      (first (store/get-task-runs (:store ctx) (:run/id result-1)))
            output-1    (:task/output task-1)
            artifact-1  (store/get-artifact (:store ctx) (second output-1))
            run-2       (collet/start ctx pipeline {})
            result-2    @run-2
            task-2      (first (store/get-task-runs (:store ctx) (:run/id result-2)))
            output-2    (:task/output task-2)
            artifact-2  (store/get-artifact (:store ctx) (second output-2))
            directory-1 (artifact-directory ctx artifact-1)
            directory-2 (artifact-directory ctx artifact-2)]
        (is (= 2 @task-executions))
        (is (= :computed (:task/outcome task-1)))
        (is (= :computed (:task/outcome task-2)))
        (is (not= (:run/id result-1) (:run/id result-2)))
        (is (not= output-1 output-2))
        (is (= :artifact/id (first output-1) (first output-2)))
        (is (not= (:artifact/id artifact-1) (:artifact/id artifact-2)))
        (is (not (contains? artifact-1 :artifact/uri)))
        (is (not= directory-1 directory-2))
        (is (Files/exists directory-1 (make-array LinkOption 0)))
        (is (Files/exists directory-2 (make-array LinkOption 0))))
      (finally
       (collet/close ctx)
       (delete-store! path)))))


(deftest explicitly-schematized-empty-records-publish-a-dataset-artifact
  (let [path     (temporary-store-path)
        ctx      (collet/context {:data-dir path})
        pipeline (collet/compile-pipeline
                  {:name  :empty-records
                   :tasks [{:name          :extract
                            :keep-state    true
                            :arrow-columns {:version 1
                                            :fields  [{:key  :id
                                                       :name "id"
                                                       :type :int64}]}
                            :actions       [{:name :extract
                                             :type :custom
                                             :fn   'collet.runtime-test/empty-rows}]}]})]
    (try
      (let [run      (collet/start ctx pipeline {})
            result   @run
            task     (first (store/get-task-runs (:store ctx) (:run/id result)))
            artifact (store/get-artifact (:store ctx)
                                         (second (:task/output task)))]
        (is (= :done (:run/status result)))
        (is (= :dataset (:artifact/kind artifact)))
        (is (= 0 (:artifact/records artifact)))
        (is (empty? (:extract run)) "An empty artifact must not trigger :not-empty? conditions")
        (is (= [:id] (mapv :key (-> run :extract stream/schema :fields))))
        (is (empty? (mapcat ds/rows (:extract run)))))
      (finally
       (collet/close ctx)
       (delete-store! path)))))


(deftest retained-records-cannot-skip-arrow-conversion
  (let [path     (temporary-store-path)
        ctx      (collet/context {:data-dir path})
        pipeline (collet/compile-pipeline
                  {:name      :reject-skipped-records
                   :use-arrow false
                   :tasks     [{:name       :records
                                :keep-state true
                                :actions    [{:name :records
                                              :type :custom
                                              :fn   'collet.runtime-test/skipped-records}]}]})]
    (try
      (let [result @(collet/start ctx pipeline {})
            task   (first (store/get-task-runs (:store ctx) (:run/id result)))]
        (is (= :failed (:run/status result)))
        (is (= :failed (:task/status task)))
        (is (nil? (:task/output task))))
      (finally
       (collet/close ctx)
       (delete-store! path)))))


(deftest prepared-task-plans-are-not-expanded-again-at-runtime
  (let [path     (temporary-store-path)
        ctx      (collet/context
                  {:store (datalevin/store {:dir (str path)})})
        pipeline (collet/compile-pipeline
                  {:name  :single-expansion
                   :tasks [{:name    :only-task
                            :actions [{:name :expander
                                       :type :count-expansion}]}]})]
    (try
      (reset! expansion-executions 0)
      (is (= [:expander :expansion-marker]
             (mapv :name (get-in pipeline [:tasks 0 :actions]))))
      (is (= :done (:run/status @(collet/start ctx pipeline {}))))
      (is (= 1 @expansion-executions))
      (finally
       (collet/close ctx)
       (delete-store! path)))))


(deftest keep-state-output-is-released-on-context-close
  (let [path     (temporary-store-path)
        ctx      (collet/context {:data-dir path})
        pipeline (collet/compile-pipeline
                  {:name      :persistence-boundary
                   :use-arrow true
                   :tasks     [{:name       :extract
                                :keep-state true
                                :actions    [{:name :extract
                                              :type :custom
                                              :fn   'collet.runtime-test/rows}]}]})]
    (try
      (let [run       (collet/start ctx pipeline {:secret "not-persisted"})
            result    @run
            run-id    (:run/id result)
            task      (first (store/get-task-runs (:store ctx) run-id))
            output    (:task/output task)
            artifact  (store/get-artifact (:store ctx) (second output))
            directory (artifact-directory ctx artifact)
            results   (get-in @(:runs ctx) [run-id :results])
            cached    (:extract @results)
            clears    (atom 0)]
        (is (= :artifact/id (first output)))
        (is (= #{:output/artifact} (set (keys cached))))
        (is (not (collet/arrow-task-result? (:extract run))))
        (is (= [{:id 1} {:id 2}]
               (mapv #(into {} %) (mapcat ds/rows (:extract run)))))
        (is (= [{:id 1} {:id 2}]
               (mapv #(into {} %)
                     (mapcat ds/rows (collet/read-output ctx output)))))
        (is (Files/exists directory (make-array LinkOption 0)))
        (add-watch results ::clear-count (fn [_ _ _ _] (swap! clears inc)))
        (collet/close ctx)
        (is (= 1 @clears))
        (is (= ::missing (get run :extract ::missing)))
        (is (not (Files/exists directory
                               (make-array LinkOption 0))))
        (let [reopened (collet/context {:data-dir path})]
          (try
            (let [db (d/db (:conn (:store reopened)))
                  task-ids (d/q '[:find [?task-id ...]
                                  :in $ ?run-id
                                  :where
                                  [?run :run/id ?run-id]
                                  [?task :task/run ?run]
                                  [?task :task/id ?task-id]]
                                db
                                run-id)
                  raw-run (d/pull db '[*] [:run/id run-id])
                  raw-tasks (mapv #(d/pull db '[*] [:task/id %]) task-ids)
                  artifact-ids
                  (d/q '[:find [?artifact-id ...]
                         :in $ ?run-id
                         :where
                         [?run :run/id ?run-id]
                         [?artifact :artifact/run ?run]
                         [?artifact :artifact/id ?artifact-id]]
                       db
                       run-id)
                  read-error
                  (try
                    (collet/read-output reopened output)
                    nil
                    (catch clojure.lang.ExceptionInfo error
                      error))]
              (is (= :done (:run/status (store/get-run (:store reopened) run-id))))
              (is (nil? (store/get-task-output (:store reopened) (:task/id task))))
              (is (nil? (store/get-artifact (:store reopened) (second output))))
              (is (= :collet.error/unknown-output
                     (:collet.error/type (ex-data read-error))))
              (is (empty? artifact-ids))
              (is (every? #{:db/id
                            :run/id
                            :run/pipeline
                            :run/status
                            :run/created-at
                            :run/started-at
                            :run/finished-at}
                          (keys raw-run)))
              (is
               (every?
                (fn [task]
                  (every? #{:db/id
                            :task/id
                            :task/run
                            :task/name
                            :task/key
                            :task/status
                            :task/outcome
                            :task/inputs
                            :task/retry-count
                            :task/output-records
                            :task/output-bytes
                            :task/created-at
                            :task/started-at
                            :task/finished-at}
                          (keys task)))
                raw-tasks))
              (is (not-any? #(contains? % :task/output) raw-tasks))
              (is (not-any? #(= "not-persisted" %)
                            (tree-seq coll? seq (cons raw-run raw-tasks)))))
            (finally
             (collet/close reopened)))))
      (finally
       (collet/close ctx)
       (delete-store! path)))))


(deftest task-lineage-survives-after-context-artifacts-are-released
  (let [path     (temporary-store-path)
        ctx      (collet/context {:data-dir path})
        pipeline (basic-pipeline)]
    (try
      (let [run       (collet/start ctx pipeline {})
            result    @run
            run-id    (:run/id result)
            by-name   (into {}
                            (map (juxt :task/name identity))
                            (store/get-task-runs (:store ctx) run-id))
            source-id (get-in by-name [:fetch :task/id])
            target-id (get-in by-name [:load :task/id])
            source    (store/get-task-output (:store ctx)
                                             source-id)
            target    (store/get-task-output (:store ctx)
                                             target-id)]
        (is (= 3 (:load run)))
        (is (= :scalar (:output/kind source)))
        (is (= [source-id]
               (mapv :task/id
                     (store/get-lineage (:store ctx) target-id :upstream))))
        (is (= [target-id]
               (mapv :task/id
                     (store/get-lineage (:store ctx) source-id :downstream))))
        (collet/close ctx)
        (let [reopened (collet/context {:data-dir path})]
          (try
            (is (nil? (store/get-task-output (:store reopened) source-id)))
            (is (nil? (store/get-task-output (:store reopened) target-id)))
            (is (= [source-id]
                   (mapv :task/id
                         (store/get-lineage (:store reopened)
                                            target-id
                                            :upstream))))
            (is (= [target-id]
                   (mapv :task/id
                         (store/get-lineage (:store reopened)
                                            source-id
                                            :downstream))))
            (is (= :collet.error/unknown-output
                   (:collet.error/type
                    (ex-data
                     (try
                       (collet/read-output reopened source)
                       nil
                       (catch clojure.lang.ExceptionInfo error
                         error))))))
            (finally
             (collet/close reopened)))))
      (finally
       (collet/close ctx)
       (delete-store! path)))))


(deftest saved-pipelines-run-in-a-fresh-context
  (let [path (temporary-store-path)
        ctx1 (collet/context
              {:store (datalevin/store {:dir (str path)})})]
    (try
      @(collet/start ctx1 (basic-pipeline) {})
      (collet/close ctx1)
      (let [ctx2     (collet/context
                      {:store (datalevin/store {:dir (str path)})})
            pipeline (collet/load-pipeline ctx2 :orders)
            run      (collet/start ctx2 pipeline {})]
        (try
          (is (= 1 (:version pipeline)))
          (is (= :done (:run/status @run)))
          (is (= 3 (:load run)))
          (finally
           (collet/close ctx2))))
      (finally
       (collet/close ctx1)
       (delete-store! path)))))


(defn- assert-uncommitted-publication [producer]
  (let [path              (temporary-store-path)
        persistence-error (ex-info "task write failed" {})
        db                (datalevin/store {:dir (str path)})
        artifact-dir      (.resolve path "artifacts")
        ctx               (collet/context
                           {:store
                            (faulting-store
                             db
                             (fn [operation changes]
                               (when (and (= :complete-task operation)
                                          (= :completed (:task/status changes)))
                                 persistence-error)))
                            :artifact-dir artifact-dir})
        pipeline          (collet/compile-pipeline
                           {:name :durable-write-failure
                            :max-parallelism 1
                            :tasks
                            [{:name       :first
                              :keep-state true
                              :actions    [{:name :first
                                            :type :custom
                                            :fn   producer}]}
                             {:name :second
                              :inputs [:first]
                              :actions
                              [{:name :second
                                :type :custom
                                :fn   'collet.runtime-test/record-execution}]}]})]
    (try
      (reset! task-executions 0)
      (let [result @(collet/start ctx pipeline {})
            tasks  (store/get-task-runs db (:run/id result))]
        (is (= :failed (:run/status result)))
        (is (= "Pipeline persistence failed."
               (get-in result [:run/error :message])))
        (is (= result (store/get-run db (:run/id result))))
        (is (= 1 @task-executions))
        (is (= #{:running :waiting} (set (map :task/status tasks))))
        (is (nil? (store/get-task-output
                   db
                   (:task/id (some #(when (= :first (:task/name %)) %) tasks)))))
        (with-open [paths (Files/walk artifact-dir
                                      (make-array FileVisitOption 0))]
          (let [entries (vec (iterator-seq (.iterator paths)))]
            (is (= artifact-dir (:artifact-dir ctx)))
            (when (= producer 'collet.runtime-test/counted-rows)
              (is (some #(= "data.parquet" (str (.getFileName ^Path %))) entries)))
            (is (some #(= "manifest.edn" (str (.getFileName ^Path %)))
                      entries)))))
      (finally
       (collet/close ctx)
       (delete-store! path)))))


(deftest persistence-failure-stops-scheduling-and-fails-the-run
  (doseq [producer '[collet.runtime-test/record-execution collet.runtime-test/counted-rows]]
    (testing (str producer)
      (assert-uncommitted-publication producer))))


(deftest a-failed-task-cannot-race-the-run-to-done
  (let [path (temporary-store-path)
        release-run-failure (promise)
        callback-run-status (promise)
        db (datalevin/store {:dir (str path)})
        faulting-db
        (faulting-store
         db
         (fn [operation changes]
           (when (and (= :update-run operation)
                      (= :failed (:run/status changes)))
             @release-run-failure
             nil)))
        ctx (collet/context
             {:store faulting-db
              :on-task-error
              (fn [task]
                (deliver callback-run-status
                         (:run/status
                          (store/get-run faulting-db (:task/run task)))))})
        pipeline (collet/compile-pipeline
                  {:name  :failure-race
                   :tasks [{:name    :explode
                            :actions [{:name :explode
                                       :type :custom
                                       :fn   'collet.runtime-test/fail!}]}]})]
    (try
      (let [run (collet/start ctx pipeline {})]
        (is (wait-until #(= :failed (task-status ctx run :explode))))
        (Thread/sleep 150)
        (is (= :running (collet/pipe-status run)))
        (deliver release-run-failure true)
        (is (= :failed (:run/status @run)))
        (is (= :failed (deref callback-run-status 1000 ::timeout)))
        (is (= :failed
               (:run/status (store/get-run db (:run/id run))))))
      (finally
       (deliver release-run-failure true)
       (collet/close ctx)
       (delete-store! path)))))


(deftest an-unpersistable-run-failure-is-thrown-on-deref
  (let [path              (temporary-store-path)
        persistence-error (ex-info "task write failed" {})
        fallback-error    (ex-info "run write failed" {})
        db                (datalevin/store {:dir (str path)})
        ctx               (collet/context
                           {:store
                            (faulting-store
                             db
                             (fn [operation changes]
                               (cond
                                 (and (= :complete-task operation)
                                      (= :completed (:task/status changes)))
                                 persistence-error

                                 (and (= :update-run operation)
                                      (= :failed (:run/status changes)))
                                 fallback-error)))})
        pipeline          (collet/compile-pipeline
                           {:name  :unpersistable-run-failure
                            :tasks [{:name    :only-task
                                     :actions [{:name :only-task
                                                :type :custom
                                                :fn   'collet.runtime-test/one}]}]})]
    (try
      (let [run    (collet/start ctx pipeline {})
            thrown (try
                     @run
                     nil
                     (catch Throwable error
                       error))]
        (is (identical? persistence-error thrown))
        (is (= :running (:run/status (store/get-run db (:run/id run))))))
      (finally
       (collet/close ctx)
       (delete-store! path)))))


(deftest runs-and-pipeline-versions-are-independent
  (let [path (temporary-store-path)
        ctx  (collet/context
              {:store (datalevin/store {:dir (str path)})})]
    (try
      (let [run1    (collet/start ctx (basic-pipeline 1) {})
            run2    (collet/start ctx (basic-pipeline 1) {})
            result1 @run1
            result2 @run2
            v2      (assoc (basic-pipeline 2)
                      :tasks
                      [{:name       :fetch
                        :keep-state true
                        :actions    [{:name :fetch
                                      :type :custom
                                      :fn   'collet.runtime-test/two}]}])
            run-v2  (collet/start ctx v2 {})]
        (is (not= (:run/id result1) (:run/id result2)))
        (is (= 1 (:fetch run1)))
        (is (= 1 (:fetch run2)))
        (is (= :done (:run/status @run-v2)))
        (is (= 2 (:fetch run-v2)))
        (is (= 1 (:fetch run1))))
      (finally
       (collet/close ctx)
       (delete-store! path)))))


(deftest a-running-revision-is-isolated-from-a-newer-revision
  (let [path (temporary-store-path)
        ctx  (collet/context
              {:store (datalevin/store {:dir (str path)})})
        v1   (collet/compile-pipeline
              {:name  :revision-isolation
               :tasks [{:name       :value
                        :keep-state true
                        :actions    [{:name :value
                                      :type :custom
                                      :fn   'collet.runtime-test/gated-one}]}]})
        v2   (collet/compile-pipeline
              {:name    :revision-isolation
               :version 2
               :tasks   [{:name       :value
                          :keep-state true
                          :actions    [{:name :value
                                        :type :custom
                                        :fn   'collet.runtime-test/two}]}]})]
    (try
      (reset! task-gate (promise))
      (let [run-v1 (collet/start ctx v1 {})]
        (is (wait-until #(= :running (task-status ctx run-v1 :value))))
        (let [run-v2 (collet/start ctx v2 {})]
          (is (= :done (:run/status @run-v2)))
          (is (= 2 (:value run-v2))))
        (deliver @task-gate true)
        (is (= :done (:run/status @run-v1)))
        (is (= 1 (:value run-v1))))
      (finally
       (deliver @task-gate true)
       (collet/close ctx)
       (delete-store! path)))))


(deftest failures-and-downstream-skips-are-durable
  (let [path (temporary-store-path)
        skipped (atom [])
        ctx (collet/context
             {:store           (datalevin/store {:dir (str path)})
              :on-task-skipped #(swap! skipped conj (:task/name %))})
        pipeline
        (collet/compile-pipeline
         {:name  :failure
          :tasks [{:name          :explode
                   :skip-on-error true
                   :actions       [{:name :explode
                                    :type :custom
                                    :fn   'collet.runtime-test/fail!}]}
                  {:name    :downstream
                   :inputs  [:explode]
                   :actions [{:name :downstream
                              :type :custom
                              :fn   'collet.runtime-test/one}]}]})]
    (try
      (let [run    (collet/start ctx pipeline {})
            result @run
            tasks  (into {}
                         (map (juxt :task/name identity))
                         (store/get-task-runs (:store ctx) (:run/id result)))]
        (is (= :done (:run/status result)))
        (is (= :failed (get-in tasks [:explode :task/status])))
        (is (= "boom" (get-in tasks [:explode :task/error :message])))
        (is (= :skipped (get-in tasks [:downstream :task/status])))
        (is (= [:downstream] @skipped)))
      (finally
       (collet/close ctx)
       (delete-store! path)))))


(deftest a-non-skippable-failure-persists-the-run-error-before-callback
  (let [path      (temporary-store-path)
        callbacks (atom [])
        ctx       (collet/context
                   {:store         (datalevin/store {:dir (str path)})
                    :on-task-error #(swap! callbacks conj %)})
        pipeline  (collet/compile-pipeline
                   {:name  :run-failure
                    :tasks [{:name    :explode
                             :actions [{:name :explode
                                        :type :custom
                                        :fn   'collet.runtime-test/fail!}]}]})]
    (try
      (let [run    (collet/start ctx pipeline {})
            result @run
            task   (first @callbacks)]
        (is (= :failed (:run/status result)))
        (is (= "boom" (get-in result [:run/error :message])))
        (is (= :failed (:task/status task)))
        (is (= "boom" (get-in task [:task/error :message])))
        (is (= result (store/get-run (:store ctx) (:run/id result)))))
      (finally
       (collet/close ctx)
       (delete-store! path)))))


(deftest pause-resume-and-stop-control-one-run
  (let [path     (temporary-store-path)
        ctx      (collet/context
                  {:store (datalevin/store {:dir (str path)})})
        pipeline (collet/compile-pipeline
                  {:name  :controlled
                   :tasks [{:name       :first
                            :keep-state true
                            :actions    [{:name :first
                                          :type :custom
                                          :fn   'collet.runtime-test/gated-one}]}
                           {:name    :second
                            :inputs  [:first]
                            :actions [{:name :second
                                       :type :custom
                                       :fn   'collet.runtime-test/one}]}]})]
    (try
      (reset! task-gate (promise))
      (let [run (collet/start ctx pipeline {})]
        (is (wait-until #(= :running (task-status ctx run :first))))
        (collet/pause run)
        (deliver @task-gate true)
        (is (wait-until #(= :completed (task-status ctx run :first))))
        (is (= :paused (collet/pipe-status run)))
        (is (= :waiting (task-status ctx run :second)))
        (collet/resume run)
        (is (= :done (:run/status @run))))

      (reset! task-gate (promise))
      (let [run (collet/start ctx (assoc pipeline :version 2) {})]
        (is (wait-until #(= :running (task-status ctx run :first))))
        (collet/stop run)
        (is (= :stopped (:run/status @run)))
        (is (= #{:interrupted :skipped}
               (set (map :task/status
                         (store/get-task-runs
                          (:store ctx)
                          (:run/id run)))))))
      (finally
       (deliver @task-gate true)
       (collet/close ctx)
       (delete-store! path)))))


(deftest max-parallelism-is-enforced-from-durable-status
  (let [path     (temporary-store-path)
        ctx      (collet/context
                  {:store (datalevin/store {:dir (str path)})})
        pipeline (collet/compile-pipeline
                  {:name            :parallel
                   :max-parallelism 2
                   :tasks           (mapv
                                     (fn [index]
                                       {:name (keyword (str "task-" index))
                                        :actions
                                        [{:name :count
                                          :type :custom
                                          :fn   'collet.runtime-test/counted-task}]})
                                     (range 6))})]
    (try
      (reset! active-tasks 0)
      (reset! max-active-tasks 0)
      (is (= :done (:run/status @(collet/start ctx pipeline {}))))
      (is (= 2 @max-active-tasks))
      (finally
       (collet/close ctx)
       (delete-store! path)))))


(deftest unretained-sequence-output-opens-one-cursor
  (let [opens  (atom 0)
        task   {:name :leaf}
        source (reify
                clojure.lang.Sequential
                clojure.lang.Seqable
                (seq [_]
                  (swap! opens inc)
                  (seq [{:id 1}])))
        output (runtime/scratch-output! nil {:tasks [task]} task source)]
    (try
      (is (identical? source (runtime/read-scratch-output output)))
      (is (= 1 @opens))
      (finally (runtime/close-scratch-output! output)))))


(deftest scratch-handoff-uses-normal-format-and-releases-artifacts
  (let [path (temporary-store-path)]
    (try
      (doseq [[task values expected]
              [[{:name :x :state-format :latest} [1 2 3] 3]
               [{:name :x :keep-state true} [] []]
               [{:name :x :keep-state true :state-format :flatten} [[1 2] [3]] [1 2 3]]]]
        (let [output (runtime/scratch-output! path {:tasks [task]} task values)]
          (try (is (= expected (runtime/read-scratch-output output)))
               (finally (runtime/close-scratch-output! output)))))
      (let [task   {:name          :x
                    :keep-state    true
                    :arrow-columns {:version 1
                                    :fields  [{:key :id :name "id" :type :int64}
                                              {:key    :nested
                                               :name   "nested"
                                               :type   :struct
                                               :fields [{:key :code :name "code" :type :string}]}]}}
            rows   [{:id 1 :nested {:code "a"}} {:id 2 :nested {:code "b"}}]
            output (runtime/scratch-output! path {:tasks [task]} task rows)]
        (try
          (is (= "dataset-batches" (:representation output)))
          (is (= rows (vec (mapcat ds/rows (runtime/read-scratch-output output)))))
          (is (= rows (vec (mapcat ds/rows (runtime/read-scratch-output output)))))
          (finally (runtime/close-scratch-output! output))))
      (is (empty? (filter #(.isFile %) (file-seq (.toFile path)))))
      (finally (delete-store! path)))))


(deftest pipeline-cleanup-removes-only-selected-history-and-internal-payloads
  (let [path (temporary-store-path)
        ctx  (collet/context {:data-dir (str path)})]
    (try
      (let [first-run   @(collet/start ctx (basic-pipeline 1) {})
            second-run  @(collet/start ctx (basic-pipeline 2) {})
            first-id    (:run/id first-run)
            second-id   (:run/id second-run)
            tasks       (store/get-task-runs (:store ctx) first-id)
            output-ref  (:task/output (first tasks))
            first-path  (.resolve (:artifact-dir ctx) (str "runs/" first-id))
            second-path (.resolve (:artifact-dir ctx) (str "runs/" second-id))]
        (is (Files/exists first-path (make-array LinkOption 0)))
        (is (= "pipeline-busy" (try (store/delete-pipeline! (:store ctx) :orders {:version 1 :busy-run? (constantly true)}) nil (catch Exception e (:code (ex-data e))))))
        (is (= "pipeline-changed" (try (collet/delete-pipeline! ctx :orders {:latest-version 1}) nil (catch Exception e (:code (ex-data e))))))
        (is (= [first-id] (:run-ids (collet/delete-pipeline! ctx :orders {:version 1}))))
        (is (nil? (store/get-run (:store ctx) first-id)))
        (is (empty? (store/get-task-runs (:store ctx) first-id)))
        (is (nil? (store/get-artifact (:store ctx) (second output-ref))))
        (is (not (contains? @(:runs ctx) first-id)))
        (is (not (Files/exists first-path (make-array LinkOption 0))))
        (is (store/get-run (:store ctx) second-id))
        (is (Files/exists second-path (make-array LinkOption 0)))
        (is (= [second-id] (:run-ids (collet/delete-pipeline! ctx :orders {:latest-version 2}))))
        (is (empty? (store/list-runs (:store ctx) 100))))
      (finally (collet/close ctx) (delete-store! path)))))


(deftest active-runs-prevent-pipeline-cleanup
  (let [path (temporary-store-path)
        ctx  (collet/context {:data-dir (str path)})
        gate (promise)]
    (reset! task-gate gate)
    (try
      (let [plan (collet/compile-pipeline {:name :busy-delete :tasks [{:name :wait :actions [{:name :wait :type :custom :fn 'collet.runtime-test/gated-one}]}]})
            run  (collet/start ctx plan {})]
        (is (= "pipeline-busy" (try (collet/delete-pipeline! ctx :busy-delete {:version 1}) nil (catch Exception e (:code (ex-data e))))))
        (is (store/load-pipeline (:store ctx) :busy-delete 1))
        (deliver gate true)
        (is (= :done (:run/status @run)))
        (is (:deleted (collet/delete-pipeline! ctx :busy-delete {:version 1}))))
      (finally (deliver gate true) (collet/close ctx) (delete-store! path)))))


(deftest deletion-and-version-reservation-survive-context-recreation
  (let [path     (temporary-store-path)
        ctx      (collet/context {:data-dir (str path)})
        external (.toFile (.resolve path "user-output.txt"))]
    (try
      (spit external "leave this output alone")
      (let [run @(collet/start ctx (basic-pipeline 1) {})]
        (collet/delete-pipeline! ctx :orders {:latest-version 1})
        (collet/close ctx)
        (let [reopened (collet/context {:data-dir (str path)})]
          (try
            (is (nil? (collet/load-pipeline reopened :orders 1)))
            (is (nil? (store/get-run (:store reopened) (:run/id run))))
            (is (empty? (store/list-pipelines (:store reopened) 100)))
            (is (= 2 (:version (store/save-pipeline! (:store reopened) {} (dissoc (basic-pipeline 1) :version)))))
            (is (= "leave this output alone" (slurp external)))
            (finally (collet/close reopened)))))
      (finally (collet/close ctx) (delete-store! path)))))


(deftest cleanup-waits-for-task-completion-callbacks
  (let [path    (temporary-store-path)
        ready   (promise)
        release (promise)
        ctx     (collet/context {:data-dir         (str path)
                                 :on-task-complete (fn [task]
                                                     (when (= :load (:task/name task))
                                                       (deliver ready true)
                                                       @release))})]
    (try
      (let [run (collet/start ctx (basic-pipeline 1) {})]
        (is (= true (deref ready 5000 false)))
        (is (= "pipeline-busy" (try (collet/delete-pipeline! ctx :orders {:version 1}) nil (catch Exception e (:code (ex-data e))))))
        (is (store/get-run (:store ctx) (:run/id run)))
        (deliver release true)
        (is (= :done (:run/status @run)))
        (is (:deleted (collet/delete-pipeline! ctx :orders {:version 1}))))
      (finally (deliver release true) (collet/close ctx) (delete-store! path)))))


(deftest cleanup-reports-payload-failure-after-committing-history-deletion
  (let [path (temporary-store-path)
        ctx  (collet/context {:data-dir (str path)})]
    (try
      (let [run    @(collet/start ctx (basic-pipeline 1) {})
            result (with-redefs [artifact/delete-runs! (fn [& _] (throw (java.io.IOException. "fixture failure")))]
                     (collet/delete-pipeline! ctx :orders {:version 1}))]
        (is (:deleted result))
        (is (string? (:cleanup-warning result)))
        (is (nil? (store/get-run (:store ctx) (:run/id run))))
        (is (nil? (collet/load-pipeline ctx :orders 1)))
        (is (not (contains? @(:runs ctx) (:run/id run)))))
      (finally (collet/close ctx) (delete-store! path)))))


(deftest wide-iterator-output-is-replayable-and-evaluated-once
  (let [path   (temporary-store-path)
        seen   (atom 0)
        source (with-meta (iteration (fn [i] (when (< i 12) (swap! seen inc) i))
                                     :initk 0
                                     :kf inc
                                     :vf (fn [i] [{:id i :text (apply str (repeat 800 "x"))}]))
                          {:iteration true})
        task   {:name :wide :keep-state true :state-format :flatten}]
    (try
      (with-redefs [stream/byte-target 2048]
        (let [output (runtime/scratch-output! path {:tasks [task]} task source)]
          (try
            (is (= 12 @seen))
            (is (= 6 (get-in output [:artifact :artifact/parts])))
            (let [handle (runtime/read-scratch-output output)]
              ;; Each two-row part should be read in smaller Arrow batches.
              (is (= (repeat 12 1) (mapv ds/row-count handle)))
              (dotimes [_ 2]
                (is (= (range 12) (mapv :id (mapcat ds/rows handle)))))
              (is (= 12 @seen)))
            (finally (runtime/close-scratch-output! output)))))
      (finally (delete-store! path)))))


(deftest empty-output-keeps-schema-from-a-single-source-traversal
  (let [path          (temporary-store-path)
        task          {:name :empty :keep-state true}
        schema        {:version 1 :fields [{:key :id :name "id" :type :int64}]}
        opens         (atom 0)
        steps         (atom 0)
        source-schema (volatile! nil)
        batches       (stream/view (fn []
                                     (swap! opens inc)
                                     [(vary-meta (ds/->dataset []) assoc :collet.schema/schema schema)])
                                   {})
        rows          (with-meta (iteration (fn [_]
                                              (swap! steps inc)
                                              (vreset! source-schema schema)
                                              nil))
                                 {:iteration true :collet.schema/schema source-schema})]
    (try
      (doseq [[source traversals] [[batches opens] [rows steps]]]
        (let [output (runtime/scratch-output! path {:tasks [task]} task source)]
          (try
            (let [value (runtime/read-scratch-output output)]
              (is (= "dataset-batches" (:representation output)))
              (is (empty? value))
              (is (= [:id] (mapv :key (-> value stream/schema :fields))))
              (is (= 1 @traversals)))
            (finally (runtime/close-scratch-output! output)))))
      (finally (delete-store! path)))))


(deftest arrow-task-result-discovers-reader-columns-without-reopening
  (let [columns {:version 1 :fields [{:key :id :name "id" :type :int32}]}]
    (doseq [batches [[] [(ds/->dataset {:id [1 2]}) (ds/->dataset {:id [3]})]]]
      (stream/with-resources
       (let [events (atom [])
             source (stream/managed-view
                     (fn []
                       (swap! events conj :open)
                       (with-meta batches (stream/schema-meta {:collet/close #(swap! events conj :close)} columns)))
                     {})
             result (collet/handle-task-result :reader source {:keep-result true :use-arrow true})]
         (is (= [:open :close] @events))
         (when (is (collet/arrow-task-result? result))
           (let [data (collet/arrow->dataset result)]
             (is (= [:int32] (mapv :type (:fields (stream/schema data)))))
             (is (= (mapv ds/row-count batches) (mapv ds/row-count data)))
             (is (= (mapcat :id batches) (mapcat :id data))))))))))


(deftest scratch-output-decodes-input-before-applying-output-columns
  (let [path    (temporary-store-path)
        columns {:version 1 :fields [{:key :app/id :name "source_id" :type :int32}]}
        task    {:name          :rename
                 :keep-state    true
                 :arrow-columns {:version 1 :fields [{:key :app/id :name "target_id" :type :int64}]}}
        batch   (ds/->dataset {:source_id [7 9]})
        typed   (vary-meta batch merge (stream/declared-meta columns))]
    (try
      (doseq [source [(stream/view #(with-meta [batch] (stream/declared-meta columns)) {})
                      (stream/view (constantly [typed]) {})
                      (with-meta [typed] {:iteration true})
                      typed]]
        (let [output (runtime/scratch-output! path {:tasks [task]} task source)]
          (try
            (let [value (runtime/read-scratch-output output)]
              (is (= [["target_id" :int64]] (mapv (juxt :name :type) (:fields (stream/schema value)))))
              (is (= [7 9] (mapv :app/id (stream/rows value)))))
            (finally (runtime/close-scratch-output! output)))))
      (finally (delete-store! path)))))


(deftest scratch-output-closes-the-reader-on-append-failure
  (let [path    (temporary-store-path)
        task    {:name :failing :keep-state true}
        reads   (atom 0)
        closes  (atom 0)
        files   (atom [])
        failure (ex-info "Append failed" {})
        cleanup (ex-info "Reader close failed" {})
        batch   (ds/->dataset {:id [1 2]})]
    (try
      (stream/with-resources
       (let [source (stream/managed-view
                     #(with-meta (iteration (fn [i] (when (< i 2) i))
                                            :initk 0
                                            :kf inc
                                            :vf (fn [_] (swap! reads inc) batch))
                                 {:collet/close (fn []
                                                  (when (= 1 (swap! closes inc))
                                                    (throw cleanup)))})
                     {})]
         (with-redefs [stream/byte-target 1
                       arrow/make-writer  (fn [target _]
                                            (swap! files conj target)
                                            (reify
                                             arrow/PWriter
                                             (write [_ _] (throw failure))

                                             Closeable
                                             (close [_])))]
           (is (identical? failure
                           (try (runtime/scratch-output! path {:tasks [task]} task source)
                                (catch Exception e e)))))
         (is (= 1 @reads) "The failed first batch must not pull the next batch.")
         (is (= 1 @closes))
         (is (= [cleanup] (vec (.getSuppressed ^Throwable failure))))
         (is (= 1 (count @files)))
         (is (not-any? #(.exists ^File %) @files))
         (is (empty? (filter #(.isFile ^File %) (file-seq (.toFile path)))))
         (is (= [2 2] (mapv ds/row-count source)))
         (is (= 3 @reads))
         (is (= 2 @closes))))
      (finally (delete-store! path)))))


(deftest task-output-preserves-write-failure-when-close-also-fails
  (doseq [mode [:public :scratch]]
    (let [path    (temporary-store-path)
          task    {:name :failed-write :keep-state true}
          target  (atom nil)
          primary (ex-info "append failed" {})
          cleanup (ex-info "close failed" {})
          closes  (atom 0)]
      (try
        (with-redefs [arrow/make-writer
                      (fn [file _]
                        (reset! target file)
                        (reify
                         arrow/PWriter
                         (write [_ _] (throw primary))

                         Closeable
                         (close [_] (swap! closes inc) (throw cleanup))))]
          (is (identical? primary
                          (try (case mode
                                 :scratch (runtime/scratch-output! path {} task [{:id 1}])
                                 :public (collet/handle-task-result :failed-write [{:id 1}] {:use-arrow true :keep-result true}))
                               (catch Throwable t t))))
          (is (= [cleanup] (vec (.getSuppressed ^Throwable primary))))
          (is (= 1 @closes))
          (is (not (.exists ^File @target))))
        (finally (delete-store! path))))))


(deftest runtime-first-flush-is-independent-of-regular-batch-size
  (let [rows        (mapv #(hash-map :id %) (range 4301))
        writes      (atom [])
        make-writer arrow/make-writer
        task        {:name :boundaries :keep-state true}
        path        (temporary-store-path)]
    (try
      (with-redefs [arrow/make-writer        (fn [file columns]
                                               (let [^Closeable writer (make-writer file columns)]
                                                 (reify
                                                  arrow/PWriter
                                                  (write [_ batch]
                                                    (swap! writes conj (count batch))
                                                    (arrow/write writer batch))

                                                  Closeable
                                                  (close [_] (.close writer)))))
                    artifact/publish-output! (fn [_ _ _ _] nil)]
        (runtime/scratch-output! path {} task rows)
        (is (= [200 4096 5] @writes))
        (reset! writes [])
        (stream/with-resources
         (let [result (collet/handle-task-result :boundaries rows {:keep-result true :use-arrow true})]
           (try (is (= [4096 205] @writes))
                (finally (.delete ^File (.-file ^collet.runtime.ArrowTaskResult result)))))))
      (finally (delete-store! path)))))


(deftest failed-iteration-closes-and-deletes-the-open-arrow-output
  (let [path        (temporary-store-path)
        task        {:name :interrupted-output :keep-state true}
        failure     (ex-info "Iteration failed" {})
        source      (with-meta (iteration (fn [i] (if (< i 2) i (throw failure)))
                                          :initk 0
                                          :kf inc
                                          :vf (fn [i] {:id i}))
                               {:iteration true})
        make-writer arrow/make-writer
        file        (volatile! nil)
        closed?     (volatile! false)]
    (try
      (with-redefs [stream/byte-target 32
                    arrow/make-writer  (fn [target schema]
                                         (vreset! file target)
                                         (let [^Closeable writer (make-writer target schema)]
                                           (reify
                                            arrow/PWriter
                                            (write [_ batch] (arrow/write writer batch))

                                            Closeable
                                            (close [_]
                                              (.close writer)
                                              (vreset! closed? true)))))]
        (is (identical? failure
                        (try (runtime/scratch-output! path {:tasks [task]} task source)
                             (catch Exception e e))))
        (is @closed?)
        (is (some? @file))
        (when-let [^File target @file]
          (is (not (.exists target)))))
      (finally (delete-store! path)))))


(deftest scratch-close-drains-all-readers-before-deleting-once
  (let [path    (temporary-store-path)
        events  (atom [])
        failure (ex-info "reader failed" {})
        output  (runtime/scratch-output! path {} {:name :x :keep-state true} [{:id 1}])
        delete! artifact/delete-artifacts!
        readers (atom [])]
    (try
      (with-redefs [artifact/read-artifact
                    (fn [_ _]
                      (let [id (count @readers)]
                        (stream/managed-view (constantly [])
                                             {}
                                             #(do (swap! events conj id)
                                                  (when (zero? id) (throw failure))))))
                    artifact/delete-artifacts!
                    (fn [dir artifacts] (swap! events conj :delete) (delete! dir artifacts))]
        (dotimes [_ 2] (swap! readers conj (runtime/read-scratch-output output)))
        (is (identical? failure
                        (try (runtime/close-scratch-output! output)
                             (catch Exception e e))))
        (is (= [1 0 :delete] @events))
        (runtime/close-scratch-output! output)
        (is (= [1 0 :delete] @events))
        (is (thrown? IllegalStateException (runtime/read-scratch-output output))))
      (is (not-any? #(.isFile ^File %) (file-seq (.toFile path))))
      (finally (delete-store! path)))))


(deftest scratch-reads-also-respect-the-calling-scope
  (let [path   (temporary-store-path)
        output (runtime/scratch-output! path {} {:name :rows :keep-state true} [{:id 1}])]
    (try
      (let [expired (stream/with-resources (runtime/read-scratch-output output))
            sibling (runtime/read-scratch-output output)]
        (is (thrown? Exception (seq expired)))
        (is (= [1] (mapv :id (stream/rows sibling))))
        (runtime/close-scratch-output! output)
        (is (thrown? Exception (seq sibling))))
      (finally (runtime/close-scratch-output! output) (delete-store! path)))))


(defn- scratch-rows [path task input]
  (let [output (runtime/scratch-output! path {:tasks [task]} task input)]
    (try
      (mapv #(into {} %) (stream/rows (runtime/read-scratch-output output)))
      (finally (runtime/close-scratch-output! output)))))


(deftest scratch-preserves-overlapping-physical-names-and-mapped-aliases
  (let [path    (temporary-store-path)
        task    {:name :alias :keep-state true}
        swapped {:version 1 :fields [{:key :b :name "a" :type :int64} {:key :a :name "b" :type :int64}]}
        alias   {:version 1 :fields [{:key :item/id :name "item_id" :type :int64}]}
        output  {:version 1 :fields [{:key :item/id :name "new_id" :type :int64} {:key :got :name "got" :type :int64}]}]
    (try
      (doseq [[columns rows] [[swapped [{:b 1 :a 2}]] [alias [{:item/id 7} {:item/id 9}]]]]
        (let [file (.resolve path "source.arrow")]
          (with-open [writer ^Closeable (arrow/make-writer file columns)]
            (arrow/write writer rows))
          (stream/with-resources
           (let [source (arrow/read-dataset file columns)
                 batch  (first source)]
             (is (= (stream/schema source) (stream/schema batch)))
             (is (stream/physical? batch))
             (is (= rows (scratch-rows path task source)))
             (when (= columns alias)
               (doseq [opts [task (assoc task :arrow-columns output)]]
                 (let [mapped (slicer/do-map-with source {:with (fn [r] {:got (:item/id r)})})]
                   (is (= [{:item/id 7 :got 7} {:item/id 9 :got 9}] (scratch-rows path opts mapped))))))))))
      (finally (delete-store! path)))))


(deftest mapped-replacement-reserves-its-physical-name
  (let [path    (temporary-store-path)
        task    {:name :alias :keep-state true}
        columns {:version 1 :fields [{:key :b :name "a" :type :int64} {:key :a :name "b" :type :int64}]}
        source  (with-meta (ds/->dataset {:a [1 2] :b [3 4]}) (stream/declared-meta columns))]
    (try
      (stream/with-resources
       (let [mapped (slicer/do-map-with [source] {:with (fn [{:keys [b]}] {:b (str b)})})]
         (is (= [{:b "1" :a 3} {:b "2" :a 4}] (scratch-rows path task mapped)))))
      (finally (delete-store! path)))))


(defn- standalone-rows [input]
  (let [result (collet/handle-task-result :lists input {:use-arrow true :keep-result true})]
    (try
      (stream/with-resources
       (mapv #(into {} %) (stream/rows (collet/arrow->dataset result))))
      (finally (.delete ^File (.-file ^collet.runtime.ArrowTaskResult result))))))


(defn- single-use [values opens]
  (let [it (.iterator ^Iterable values)]
    (eduction (map identity)
              (reify
               Iterable
               (iterator [_] (swap! opens inc) it)))))


(deftest absent-batches-do-not-terminate-record-output
  (doseq [input [[nil [{:id 1}] [{:id 2}]]
                 [[{:id 1}] nil [{:id 2}] nil]
                 (with-meta [[{:id 1}] nil [{:id 2}]] {:ds-seq true})]]
    (is (= [1 2] (mapv :id (standalone-rows input)))))
  (let [opens (atom 0)
        input (single-use [{:id 1} {:id 2}] opens)]
    (is (= [1 2] (mapv :id (standalone-rows [nil input]))))
    (is (= 1 @opens)))
  (is (= :non-record-result
         (try (standalone-rows [[{:id 1} nil {:id 2}]])
              (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))))


(deftest empty-batches-preserve-the-next-declaration
  (let [columns  {:version 1 :fields [{:key :id :name "external" :type :int32}]}
        logical  (with-meta [{:id 7}] (stream/schema-meta {} columns))
        physical (with-meta (ds/->dataset {:external [7]}) (stream/declared-meta columns))]
    (doseq [batch [logical physical]]
      (stream/with-resources
       (let [result (collet/handle-task-result :alias [[] (ds/->dataset []) batch] {:use-arrow true :keep-result true})]
         (try
           (let [data (collet/arrow->dataset result)]
             (is (= [[:id "external" :int32]] (mapv (juxt :key :name :type) (:fields (stream/schema data)))))
             (is (= [7] (mapv :external (stream/rows data)))))
           (finally (.delete ^File (.-file ^collet.runtime.ArrowTaskResult result)))))))))


(deftest both-writers-find-the-first-declared-dataset
  (let [path    (temporary-store-path)
        columns {:version 1 :fields [{:key :id :name "external" :type :int32}]}
        batch   (with-meta (ds/->dataset {:external [7]}) (stream/declared-meta columns))]
    (try
      (doseq [kind [:nil :dataset :iterator]]
        (stream/with-resources
         (let [source #(case kind
                         :nil [nil batch]
                         :dataset [(ds/->dataset []) batch]
                         :iterator (with-meta [(eduction identity []) batch] {:ds-seq true}))
               result (try (standalone-rows (source)) (catch Exception e (ex-message e)))]
           (is (= [{:external 7}] result) kind)
           (let [out (runtime/scratch-output! path {} {:name :alias :keep-state true} (source))]
             (try (let [reader (runtime/read-scratch-output out)]
                    (is (= [[:id "external" :int32]] (mapv (juxt :key :name :type) (:fields (stream/schema reader)))) kind)
                    (is (= [7] (mapv :id (stream/rows reader))) kind))
                  (finally (runtime/close-scratch-output! out)))))))
      (finally (delete-store! path)))))


(defn- partition-lists [input]
  (slicer/prep-dataset {:sequence input :apply [[:partition {:size 100 :as :group}]]}))


(deftest writer-validation-does-not-escape-task-handoff
  (stream/with-resources
   (doseq [data [[{:tags ["ok"]}] (partition-lists [(ds/->dataset [{:tags ["ok"]}])])]]
     (let [result (collet/handle-task-result :lists data {:use-arrow true :keep-result true})]
       (try
         (let [columns (stream/schema (collet/arrow->dataset result))]
           (is (not-any? #(or (:collet.arrow/strict? (meta %)) (:collet.schema/strict-lists (meta %)))
                         (tree-seq coll? seq columns))))
         (finally (.delete ^File (.-file ^collet.runtime.ArrowTaskResult result))))))))


(deftest failed-reader-close-aborts-the-spill
  (doseq [sink [:public :scratch]]
    (let [path   (temporary-store-path)
          task   {:name :lists :keep-state true}
          error  (ex-info "Reader close failed" {})
          closes (atom 0)
          files  (atom [])
          open   arrow/open-spill!
          data   (with-meta [{:tags (eduction (map str) (range 401))}]
                            {:collet/close #(do (swap! closes inc) (throw error))})]
      (try
        (with-redefs [arrow/open-spill! (fn [& args]
                                          (let [out (apply open args)]
                                            (swap! files conj (:file out))
                                            out))]
          (is (identical? error
                          (try (if (= sink :public) (standalone-rows data) (scratch-rows path task data))
                               (catch Throwable t t))))
          (is (= 1 @closes (count @files)))
          (is (not-any? #(.exists ^File %) @files)))
        (finally (delete-store! path))))))


(deftest sampled-cells-finish-before-their-reader-closes
  (let [path    (temporary-store-path)
        task    {:name :lists :keep-state true}
        tags    (mapv str (range 401))
        columns (arrow/infer-schema! [{:id 1 :tags ["a"]}])]
    (try
      (doseq [kind [:plain :managed-rows :batches :typed :mapped :partition]
              sink [:public :scratch]]
        (stream/with-resources
         (let [closed   (atom 0)
               opens    (atom 0)
               values   (eduction (map (fn [x]
                                         (when (pos? @closed) (throw (ex-info "Closed before replay" {})))
                                         x))
                                  (single-use tags opens))
               row      {:id 1 :tags values}
               metadata {:collet/close #(swap! closed inc)}
               source   (stream/managed-view #(with-meta [(ds/->dataset [row])] metadata)
                                             (if (#{:mapped :typed} kind) (stream/schema-meta {} columns) {}))
               data     (case kind
                          :plain (with-meta [row] metadata)
                          :managed-rows (stream/managed-seq (fn [] [row]) {} (:collet/close metadata))
                          :mapped (slicer/do-map-with source {:with (fn [_] {:n 1})})
                          :partition (partition-lists source)
                          source)
               rows     (try (if (= :public sink) (standalone-rows data) (scratch-rows path task data))
                             (catch Exception e (ex-message e)))
               result   (if (= :partition kind) (get-in rows [0 :group 0 :tags]) (get-in rows [0 :tags]))]
           (is (= 401 (count result)) [kind sink (when (string? rows) rows)])
           (when result (is (= tags result)))
           (is (= 1 @opens @closed) [kind sink]))))
      (finally (delete-store! path)))))


(deftest partition-preserves-inferred-list-validation
  (doseq [kind       [:new :replaced :late :untouched]
          partition? [false true]]
    (stream/with-resources
     (let [declared? (not= kind :new)
           columns   (arrow/infer-schema! [(cond-> {:id 1} declared? (assoc :tags ["old"]))])
           batch     (fn [ids tags]
                       (ds/->dataset (cond-> {:id ids} declared? (assoc :tags (repeat (count ids) tags)))))
           source    (with-meta [(batch (range 200) ["old"]) (batch [200] [42])]
                                (stream/schema-meta {} columns))
           opens     (atom 0)
           values    (single-use ["ok" 42] opens)
           mapped    (slicer/do-map-with source
                                         {:with (fn [{:keys [id]}]
                                                  (cond
                                                    (= kind :untouched) {:n 1}
                                                    (= id 200) {:tags values}
                                                    (= kind :late) {}
                                                    :else {:tags ["ok"]}))})
           data      (if partition? (partition-lists mapped) mapped)
           outcome   (try (let [row (last (standalone-rows data))]
                            (:tags (if partition? (last (:group row)) row)))
                          (catch clojure.lang.ExceptionInfo e (select-keys (ex-data e) [:reason :path])))]
       (if (= kind :untouched)
         (is (= ["42"] outcome))
         (do (is (= {:reason :mixed-values :path [:tags 1]} outcome) [kind partition?])
             (is (= 1 @opens))))))))


(deftest inferred-batches-replay-their-sampled-cells
  (let [path    (temporary-store-path)
        task    {:name :lists :keep-state true}
        columns (arrow/infer-schema! [{:id 1 :tags ["a"]}])]
    (try
      (doseq [kind [:records :dataset :mapped]
              sink [:public :scratch]]
        (stream/with-resources
         (let [opens  (atom 0)
               tags   (mapv str (range 401))
               row    {:id 1 :tags (single-use tags opens)}
               batch  (ds/->dataset [row])
               source (with-meta [batch (ds/->dataset [{:id 2 :tags ["old"]}])]
                                 (stream/schema-meta {} columns))
               input  (case kind
                        :records (if (= sink :public) [[row]] (with-meta [[row]] {:ds-seq true}))
                        :dataset [batch]
                        :mapped (slicer/do-map-with source {:with #(if (= 2 (:id %)) {:tags ["new"]} {})}))
               rows   (if (= sink :public) (standalone-rows input) (scratch-rows path task input))]
           (is (= tags (:tags (first rows))) [kind sink])
           (when (= kind :mapped) (is (= ["new"] (:tags (second rows)))))
           (is (= 1 @opens) [kind sink]))))
      (finally (delete-store! path)))))


(deftest sampling-closes-the-reader-on-cell-failure
  (let [closed  (atom 0)
        failure (ex-info "bad list" {})
        values  (eduction (map (fn [_] (throw failure))) [1])]
    (stream/with-resources
     (let [source (stream/managed-view
                   #(with-meta [(ds/->dataset [{:tags values}])] {:collet/close (fn [] (swap! closed inc))})
                   {})]
       (is (identical? failure (try (standalone-rows source) (catch Throwable t t))))
       (is (= 1 @closed))))
    (is (= 1 @closed))))


(deftest single-use-sampling-charges-prefix-bytes-before-spilling
  (let [path    (temporary-store-path)
        task    {:name :lists :keep-state true}
        columns (arrow/infer-schema! [{:id 1}])
        open    arrow/open-spill!
        values  (mapv #(str % (.repeat "x" 256)) (range 12))]
    (try
      (doseq [mapped? [false true]
              budget  [1 1024]]
        (stream/with-resources
         (let [reads   (atom 0)
               opens   (atom 0)
               at-open (atom nil)
               tags    (fn [_] {:tags (eduction (map (fn [s] (swap! reads inc) s)) (single-use values opens))})
               source  (with-meta [(ds/->dataset {:id (range 12)})] (stream/schema-meta {} columns))
               input   (if mapped? (slicer/do-map-with source {:with tags}) (mapv tags (range 12)))]
           (with-redefs [stream/byte-target budget
                         arrow/open-spill!  (fn [& args] (reset! at-open @reads) (apply open args))]
             (is (= (repeat 12 values) (map :tags (scratch-rows path task input))))
             (is (<= 1 @at-open (inc (quot budget 256))) [mapped? budget])
             (is (= 12 @opens))
             (is (= 144 @reads))))))
      (finally (delete-store! path)))))


(deftest mapped-validation-respects-untouched-declarations
  (let [columns (arrow/infer-schema! [{:id 1 :tags ["old"] :new ["old"]}])
        batch   (ds/->dataset [{:id 1 :tags [42] :new ["old"]}])
        source  (with-meta [batch] (stream/schema-meta {} columns))
        mapped  (slicer/do-map-with source {:with (fn [_] {:new ["changed"]})})]
    (stream/with-resources
     (is (= [{:id 1 :tags ["42"] :new ["changed"]}] (standalone-rows mapped))))))


(deftest late-list-replacements-retain-their-byte-estimate
  (let [columns (arrow/infer-schema! [{:tags ["old"]}])
        values  [(.repeat "x" 2048)]
        source  (with-meta [(ds/->dataset {:tags (repeat 200 ["old"])})
                            (ds/->dataset {:tags [["last"]]})]
                           (stream/schema-meta {} columns))
        mapped  (slicer/do-map-with source {:with #(if (= ["last"] (:tags %)) {:tags values} {})})]
    (stream/with-cursor [cur mapped]
      (let [{:keys [batches]} (arrow/batch-input cur)
            actual            (first (:tags (second batches)))]
        (is (= (stream/estimated-bytes values) (stream/estimated-bytes actual)))
        (is (= values (vec actual)))))))


(deftest inferred-lists-consume-single-use-values-once
  (let [path    (temporary-store-path)
        task    {:name :lists :keep-state true}
        columns {:version 1 :fields [{:key :id :name "id" :type :int64}]}
        source  (with-meta [(ds/->dataset {:id (range 200)}) (ds/->dataset {:id [200]})]
                           (stream/schema-meta {} columns))]
    (try
      (doseq [mapped? [false true]
              index   [0 200]
              tags    [["first" nil "" "Łódź" "東京" "🌍"] (mapv str (range 401))]]
        (stream/with-resources
         (let [opens  (atom 0)
               once   (single-use tags opens)
               row    (fn [id] {:tags (if (= id index) once ["other"])})
               input  (if mapped?
                        (slicer/do-map-with source {:with (fn [{:keys [id]}] (row id))})
                        (mapv row (range 201)))
               _ (is (zero? @opens))
               result (scratch-rows path task input)]
           (is (= tags (:tags (nth result index))) [mapped? index])
           (is (= 1 @opens) [mapped? index]))))
      (finally (delete-store! path)))))


(deftest inferred-string-lists-reject-late-non-strings
  (let [path    (temporary-store-path)
        task    {:name :lists :keep-state true}
        tags    (fn [id] (if (= id 200) [nil 42] ["ok" nil]))
        rows    (mapv (fn [i] {:tags (tags i)}) (range 201))
        columns {:version 1 :fields [{:key :id :name "id" :type :int64}]}
        source  (with-meta [(ds/->dataset {:id (range 200)}) (ds/->dataset {:id [200]})]
                           (stream/schema-meta {} columns))]
    (try
      (stream/with-resources
       (doseq [input [rows (slicer/do-map-with source {:with (fn [{:keys [id]}] {:tags (tags id)})})]]
         (is (= {:path [:tags 1] :reason :mixed-values}
                (try (scratch-rows path task input)
                     :published
                     (catch clojure.lang.ExceptionInfo e (select-keys (ex-data e) [:path :reason]))))))
       (is (= [:tags 200]
              (try (scratch-rows path task [{:tags (conj (vec (repeat 200 "a")) 42)}])
                   :published
                   (catch clojure.lang.ExceptionInfo e (:path (ex-data e))))))
       (let [typed  (with-meta [(ds/->dataset (subvec rows 0 200)) (ds/->dataset [{:tags ["last"]}])]
                               (stream/schema-meta {} (arrow/infer-schema! rows)))
             mapped (slicer/do-map-with typed {:with #(if (= ["last"] (:tags %)) {:tags [42]} {})})]
         (is (= [:tags 0]
                (try (scratch-rows path task mapped)
                     :published
                     (catch clojure.lang.ExceptionInfo e (:path (ex-data e)))))))
       (let [explicit (assoc task :arrow-columns (arrow/infer-schema! rows))]
         (is (= [nil "42"] (:tags (last (scratch-rows path explicit rows)))))))
      (finally (delete-store! path)))))


(deftest scratch-rejects-loss-after-inference
  (let [path        (temporary-store-path)
        task        {:name :late :keep-state true}
        override    (assoc task :arrow-columns {:version 1 :fields [{:key :id :name "id" :type :int64}]})
        make-writer arrow/make-writer
        files       (atom [])]
    (try
      (with-redefs [arrow/make-writer (fn [file columns]
                                        (swap! files conj (if (instance? Path file) (.toFile ^Path file) file))
                                        (make-writer file columns))]
        (doseq [[change expected] [[{:late 42} {:path [:late] :reason :unexpected-field}]
                                   [{:text 1} {:path [:text] :reason :mixed-values}]]]
          (let [row (fn [i] (cond-> {:id i :text "a"} (= 200 i) (merge change)))]
            (doseq [input [(map row (range 201))
                           (with-meta (iteration (fn [i] (when (< i 201) i)) :initk 0 :kf inc :vf row) {:iteration true})
                           (slicer/do-map-with [(ds/->dataset {:id (range 200)}) (ds/->dataset {:id [200]})]
                                               {:with (fn [r] (row (:id r)))})]]
              (stream/with-resources
               (is (= expected
                      (try (scratch-rows path task input)
                           :published
                           (catch clojure.lang.ExceptionInfo e (select-keys (ex-data e) [:path :reason])))))
               (is (not-any? #(.exists ^File %) @files))))
            (is (= {:id 200} (last (scratch-rows path override (map row (range 201))))))))
        (with-redefs [stream/byte-target 1]
          (is (= :unexpected-field
                 (try (scratch-rows path task [{:id 1} {:id 2 :late 42}])
                      :published
                      (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))))
      (finally (delete-store! path)))))


(deftest standalone-result-validates-inferred-fields
  (let [rows (conj (vec (repeat 200 {:id 1})) {:id 2 :late 42})]
    (doseq [input [rows [(subvec rows 0 200) (subvec rows 200)]]]
      (is (= :unexpected-field
             (try (let [result (collet/handle-task-result :late input {:keep-result true :use-arrow true})]
                    (.delete ^File (.-file ^collet.runtime.ArrowTaskResult result))
                    :published)
                  (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))))))
