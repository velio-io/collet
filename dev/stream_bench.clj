(ns stream-bench
  "Run from the root with clojure -J-Xmx512m -M:dev dev/stream_bench.clj"
  (:require [collet.arrow :as arrow]
            [collet.parquet :as parquet]
            [collet.stream :as stream]
            [tech.v3.dataset :as ds])
  (:import [com.sun.management ThreadMXBean]
           [java.lang.management ManagementFactory]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.sql DriverManager]))


(def ^ThreadMXBean thread-bean (ManagementFactory/getThreadMXBean))


(defn- stats [measurements]
  (let [v (vec (sort measurements))]
    [(first v) (v (quot (count v) 2)) (peek v)]))


(defn- trial [open mode]
  (let [bytes           (.getCurrentThreadAllocatedBytes thread-bean)
        start           (System/nanoTime)
        [rows first-ns] (stream/with-resources
                         (let [source   (stream/managed-view open {})
                               first-ns (volatile! nil)
                               step     (fn [n batch]
                                          (when (nil? @first-ns) (vreset! first-ns (- (System/nanoTime) start)))
                                          (assert (= n (first (:id batch))))
                                          (let [n (+ n (ds/row-count batch))]
                                            (if (= mode :early) (reduced n) n)))
                               rows     (reduce step 0 source)]
                           (when (= mode :replay) (assert (= rows (reduce step 0 source))))
                           [rows @first-ns]))
        elapsed         (- (System/nanoTime) start)
        allocated       (- (.getCurrentThreadAllocatedBytes thread-bean) bytes)]
    (assert (= (if (= mode :early) 256 32768) rows))
    [allocated (quot elapsed 1000) (quot first-ns 1000)]))


(defn- bench [kind open]
  (doseq [mode [:early :full :replay]]
    (let [[warmups trials] (if (= kind :memory) [3000 1001] [5 11])
          opens            (atom 0)
          trial!           #(trial (fn [] (swap! opens inc) (open)) mode)]
      (dotimes [_ warmups] (trial!))
      (let [samples (repeatedly trials trial!)]
        (prn {:source          kind
              :mode            mode
              :allocated-bytes (stats (map first samples))
              :elapsed-us      (stats (map second samples))
              :first-us        (stats (map last samples))
              :opens           @opens})
        (assert (= @opens (* (+ warmups trials) (if (= mode :replay) 2 1))))))))


(let [dir     (Files/createTempDirectory "batch-benchmark" (make-array FileAttribute 0))
      path    (.resolve dir "test.parquet")
      batches (mapv #(ds/->dataset {:id (range % (+ % 256))}) (range 0 32768 256))
      readers (atom 0)
      closes  (atom 0)
      wrap    arrow/reader->external-batches]
  (try
    (with-open [db   (DriverManager/getConnection "jdbc:duckdb:")
                stmt (.prepareStatement db "COPY (SELECT i AS id, repeat('a',64) AS label FROM range(32768) t(i)) TO ? (FORMAT PARQUET)")]
      (.setString stmt 1 (str path))
      (.execute stmt))
    (bench :memory (fn [] batches))
    (with-redefs [arrow/reader->external-batches
                  (fn [reader names key-fn opts close]
                    (swap! readers inc)
                    (wrap reader names key-fn opts #(do (swap! closes inc) (close))))]
      (let [open #(parquet/open-batches path keyword 256)]
        (bench :parquet open)
        (stream/with-resources
         (let [source (stream/managed-view open {})
               rows   (reduce (fn [_ batch] (reduced (ds/row-count batch))) 0 source)
               live   (- @readers @closes)]
           (assert (= 256 rows))
           (prn {:live-after-early-reduction live})
           (when (ns-resolve 'collet.stream 'open-cursor) (assert (zero? live)))
           (java.lang.ref.Reference/reachabilityFence source)))))
    (prn {:readers @readers :closes @closes})
    (assert (= 65 @readers @closes))
    (finally
     (Files/deleteIfExists path)
     (Files/deleteIfExists dir)
     (shutdown-agents))))
