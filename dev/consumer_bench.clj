(ns consumer-bench
  "Use the JVM flags from collet-action-queue/deps.edn for Chronicle.
   Pass heap for the retention probe. See docs/batch-streaming.md for both commands."
  (:require [clojure.java.io :as io]
            [collet.actions.jdbc :as jdbc]
            [collet.actions.lucene :as lucene]
            [collet.actions.queue :as queue]
            [collet.core :as core]
            [collet.stream :as stream]
            [collet.utils :as utils]
            [cues.queue :as q]
            [malli.instrument :as mi]
            [tech.v3.dataset :as ds])
  (:import [com.sun.management ThreadMXBean]
           [java.lang.management ManagementFactory]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.sql DriverManager]))


(def ^ThreadMXBean thread-bean (ManagementFactory/getThreadMXBean))


(def ids (vec (range 1024)))


(def batches
  (apply list (map #(ds/->dataset {:id %}) (partitionv-all 32 ids))))


(defn- heap-source [op events]
  ;; The 512 MiB of fresh markers exceed the 384 MiB heap if a consumer
  ;; retains the traversal head. The event log contains only keywords.
  (stream/view
   (fn []
     (swap! events conj :open)
     (let [batch (fn [i]
                   (when (zero? (mod i 128))
                     (System/gc)
                     (println "heap"
                              (name op)
                              i
                              (quot (.getUsed (.getHeapMemoryUsage (ManagementFactory/getMemoryMXBean))) 1048576)))
                   (swap! events conj :read)
                   (let [id (* 2 i)]
                     (vary-meta (ds/->dataset {:id [id (inc id)]}) assoc ::marker (byte-array 1048576))))]
       (with-meta (iteration #(when (< % 512) %) :initk 0 :kf inc :vf batch)
                  {:collet/close #(swap! events conj :close)})))
   {}))


(defn- source [kind events]
  (let [open (fn []
               (swap! events conj :open)
               (map (fn [batch] (swap! events conj :read) batch) batches))]
    (case kind
      :untagged (reify
                 clojure.lang.Sequential
                 clojure.lang.Seqable
                 (seq [_] (seq (open))))
      :view (stream/view #(with-meta (open) {:collet/close (fn [] (swap! events conj :close))}) {}))))


(defn- parallel-task []
  (let [run (:task-fn (core/compile-task
                       (utils/eval-ctx)
                       {:name     :bench
                        :parallel {:items [:state :items] :threads 4}
                        :actions  [{:name      :read-id
                                    :type      :custom
                                    :selectors {'item [:$parallel/item]}
                                    :params    ['item]
                                    :fn        (fn [item] (:id item))}]}))]
    #(run {:state {:items %} :config {}})))


(defn- insert! [input]
  (with-open [db        (DriverManager/getConnection "jdbc:duckdb:")
              statement (.createStatement db)]
    (.execute statement "CREATE TABLE samples (id BIGINT)")
    (with-redefs [jdbc/prep-connection (constantly db)]
      (jdbc/execute-statement {:connection    "jdbc:duckdb:"
                               :prefix-table? false
                               :statement     {:insert-into :samples
                                               :columns     [:id]
                                               :values      input
                                               :returning   [:id]}}))))


(defn- trial [kind op consume check baseline?]
  (let [events (atom [])
        input  (if (= kind :heap) (heap-source op events) (source kind events))
        bytes  (.getCurrentThreadAllocatedBytes thread-bean)
        start  (System/nanoTime)
        result (stream/with-resources (consume input))
        us     (quot (- (System/nanoTime) start) 1000)
        kib    (quot (- (.getCurrentThreadAllocatedBytes thread-bean) bytes) 1024)
        counts (frequencies @events)
        opens  (:open counts)
        reads  (:read counts)
        closes (:close counts 0)]
    (check result)
    (assert (= closes (if (= kind :untagged) 0 opens)))
    (when-not baseline?
      (assert (= [1 (if (= kind :heap) 512 (count batches))] [opens reads]) [kind op counts]))
    [(name kind) (name op) us kib opens reads closes]))


(defn- benchmark [root baseline? heap?]
  (let [path  (str root "/index")
        queue (q/queue :consumer-bench {:queue-path (str root "/queue") :roll-cycle :fast-daily})]
    (try
      (let [appender (q/appender queue)
            tailer   (q/tailer queue)
            actions  [[:parallel (parallel-task) #(assert (= ids %))]
                      [:queue #(queue/write-into-queue {:input % :queue-name :consumer-bench ::queue/appender appender})
                       (fn [_]
                         (doseq [id ids] (assert (= id (:id (q/read tailer)))))
                         (assert (nil? (q/read tailer))))]
                      [:jdbc insert! #(assert (= ids (mapv :id %)))]
                      [:lucene #(lucene/index! {:input % :index-path path :open-mode :create})
                       #(assert (= (count ids) (:indexed %)))]]]
        (doseq [kind               (if heap? [:heap] [:view :untagged])
                [op consume check] actions]
          (dotimes [_ (if heap? 0 4)] (trial kind op consume check baseline?))
          (dotimes [_ (if heap? 1 7)] (apply println (trial kind op consume check baseline?))))
        (let [docs (lucene/search {:index-path path :query "*:*" :limit (count ids)})]
          (assert (= ids (sort (map parse-long (:id docs)))))))
      (finally (q/delete-queue! queue true)))))


(defn- run-benchmark! []
  (doseq [path ["collet/core.clj" "collet/actions/queue.clj" "collet/actions/jdbc.clj" "collet/actions/lucene.clj"]]
    (println "source" (str (io/resource path))))
  (mi/collect! {:ns 'collet.actions.queue})
  (mi/instrument!)
  (println "input consumer elapsed-us calling-thread-KiB opens reads closes")
  (let [root (.toFile (Files/createTempDirectory (.toPath (io/file ".")) ".collet-consumers-" (make-array FileAttribute 0)))]
    (try
      (let [flags (set *command-line-args*)]
        (benchmark root (flags "baseline") (flags "heap")))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))


(try (run-benchmark!) (finally (shutdown-agents)))
