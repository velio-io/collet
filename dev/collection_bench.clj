(ns collection-bench
  "From the root run clojure -J-Xmx384m -J--add-opens=java.base/java.nio=ALL-UNNAMED -M dev/collection_bench.clj"
  (:require [clojure.java.io :as io]
            [collet.actions.jdbc :as jdbc]
            [collet.arrow :as arrow]
            [collet.runtime :as runtime]
            [collet.stream :as stream]
            [collet.utils :as utils]
            [tech.v3.dataset :as ds])
  (:import [com.sun.management ThreadMXBean]
           [java.io Closeable File]
           [java.lang.management ManagementFactory]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))


(def ^ThreadMXBean thread-bean (ManagementFactory/getThreadMXBean))


(def task {:name :bench :keep-state true})


(defn- cases [root]
  (let [rows  (mapv #(hash-map :id % :label (str "item-" %)) (range 12288))
        query (fn [n field]
                #(jdbc/make-query
                  {:connection    "jdbc:duckdb:"
                   :query         [(str "SELECT i AS id, " field " FROM range(" n ") t(i)")]
                   :prefix-table? false
                   :fetch-size    5000}))
        label "'item-' || i AS label"]
    [[:scratch (count rows) #(runtime/scratch-output! (str root) {:tasks [task]} task rows)]
     [:small 4999 (query 4999 label)]
     [:threshold 5000 (query 5000 label)]
     [:tail 5001 (query 5001 label)]
     [:arrow (count rows) (query (count rows) label)]
     [:json 5001 (query 5001 "i::DECIMAL(10,2) AS amount")]
     [:wide 32 (query 32 "repeat('x', 300000) AS label")]
     [:oversize 1 (query 1 "repeat('x', 9437184) AS label")]]))


(defn- check-width! [kind labels]
  (when-let [width ({:wide 300000 :oversize 9437184} kind)]
    (assert (every? #(= width (count (str %))) labels))))


(defn- check-rows! [kind data n]
  (if (utils/ds-seq? data)
    (assert (= n
               (reduce (fn [i batch]
                         (let [end (+ i (ds/row-count batch))]
                           (assert (= (range i end) (seq (:id batch))))
                           (check-width! kind (:label batch))
                           end))
                       0
                       data)))
    (do (assert (= (range n) (map :id data)))
        (check-width! kind (map :label data)))))


(defn- trial [[kind n collect]]
  (let [start-bytes (.getCurrentThreadAllocatedBytes thread-bean)
        start (System/nanoTime)
        [ready ready-bytes]
        (stream/with-resources
         (let [output      (collect)
               ready       (System/nanoTime)
               ready-bytes (.getCurrentThreadAllocatedBytes thread-bean)]
           (try
             (let [data (if (= kind :scratch) (runtime/read-scratch-output output) output)]
               (when-not (#{:wide :oversize} kind)
                 (assert (= (contains? #{:scratch :threshold :tail :arrow} kind) (boolean (utils/ds-seq? data)))))
               (check-rows! kind data n))
             (finally (when (= kind :scratch) (runtime/close-scratch-output! output))))
           [ready ready-bytes]))
        end (System/nanoTime)
        end-bytes (.getCurrentThreadAllocatedBytes thread-bean)]
    [(quot (- ready start) 1000) (- ready-bytes start-bytes)
     (quot (- end start) 1000) (- end-bytes start-bytes)]))


(defn- audit [[kind _ _ :as spec]]
  ;; Measure only the collector spill. Publication may re-encode parts using Paths.
  (let [target      (atom nil)
        batches     (atom [])
        size        (atom 0)
        make-writer arrow/make-writer
        reader      io/reader]
    (with-redefs [arrow/make-writer
                  (fn [file columns]
                    (let [^Closeable writer (make-writer file columns)]
                      (if (instance? File file)
                        (do (reset! target file)
                            (reify
                             arrow/PWriter
                             (write [_ batch]
                               (swap! batches conj (count batch))
                               (arrow/write writer batch))

                             Closeable
                             (close [_]
                               (.close writer)
                               (reset! size (.length ^File file)))))
                        writer)))
                  io/reader
                  (fn [file & opts]
                    (when (and (instance? File file) (.startsWith (.getName ^File file) "jdbc-query-data"))
                      (reset! target file)
                      (reset! size (.length ^File file)))
                    (apply reader file opts))]
      (trial spec))
    (println "audit" (name kind)
             "writes" @batches
             "staged-bytes" @size
             "files-after-scope" (if (and @target (.exists ^File @target)) 1 0))))


(try
  (doseq [path ["stream" "runtime" "actions/jdbc" "arrow"]]
    (println "source" (str (io/resource (str "collet/" path ".clj")))))
  (let [root (Files/createTempDirectory "collect-bench-" (make-array FileAttribute 0))]
    (try
      (println "kind collect-us collect-thread-bytes total-us total-thread-bytes")
      (doseq [[kind _ _ :as spec] (cases root)]
        (audit spec)
        (dotimes [_ 5] (trial spec))
        (dotimes [_ 11] (apply println (name kind) (trial spec))))
      (finally (stream/delete-tree! root))))
  (finally (shutdown-agents)))
