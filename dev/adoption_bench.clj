(ns adoption-bench
  "From the root run clojure -J-Xmx384m -J--add-opens=java.base/java.nio=ALL-UNNAMED -M dev/adoption_bench.clj"
  (:require [clojure.java.io :as io]
            [collet.parquet :as parquet]
            [collet.runtime :as runtime]
            [collet.stream :as stream]
            [collet.workbench.data :as data]
            [tech.v3.dataset :as ds])
  (:import [com.sun.management ThreadMXBean]
           [java.lang.management ManagementFactory]
           [java.nio.file Files Path]
           [java.nio.file.attribute FileAttribute]
           [java.sql Connection]))


(def ^ThreadMXBean thread-bean (ManagementFactory/getThreadMXBean))


(defn- measure [f]
  (let [before    (.getCurrentThreadAllocatedBytes thread-bean)
        start     (System/nanoTime)
        preview   (f)
        micros    (quot (- (System/nanoTime) start) 1000)
        allocated (- (.getCurrentThreadAllocatedBytes thread-bean) before)]
    (assert (= 100 (:count preview)))
    (assert (= (range 100) (map #(get % "id") (:value preview))))
    [micros allocated]))


(defn- report [mode f]
  (dotimes [_ 5] (measure f))
  (dotimes [_ 11]
    (let [[micros allocated] (measure f)]
      (println "sample" (name mode) micros allocated))))


(defn- audit [batch output]
  (let [opens       (atom 0)
        pulls       (atom 0)
        closes      (atom 0)
        input       (stream/view
                     (fn []
                       (swap! opens inc)
                       (with-meta (repeatedly 2 #(do (swap! pulls inc) batch))
                                  {:collet/close #(swap! closes inc)}))
                     {})
        probes      (atom 0)
        source      (reify
                     clojure.lang.Sequential
                     clojure.lang.Seqable
                     (seq [_] (swap! probes inc) (seq [batch])))
        connections (atom [])
        connect     @#'parquet/streaming-duckdb
        adopted?    (some? (ns-resolve 'collet.workbench.data 'observe))]
    (data/observation-preview source)
    (println "audit observation-opens" @probes)
    (when adopted? (assert (zero? @probes)))
    (reset! probes 0)
    (measure #(data/preview source))
    (println "audit explicit-opens" @probes)
    (when adopted? (assert (= 1 @probes)))
    (stream/with-resources
     (measure #(data/preview input))
     (println "audit opens pulls immediate-closes" @opens @pulls @closes)
     (when adopted? (assert (= [1 1 1] [@opens @pulls @closes]))))
    (assert (= @opens @closes))
    (with-redefs [parquet/streaming-duckdb (fn []
                                             (let [c (connect)]
                                               (swap! connections conj c)
                                               c))]
      (stream/call-with-close
       (runtime/read-scratch-output output)
       (fn [value]
         (measure #(data/preview value))
         (let [closed (count (filter #(.isClosed ^Connection %) @connections))]
           (println "audit scratch-scans immediate-closes payload-bytes"
                    (count @connections)
                    closed
                    (get-in output [:artifact :artifact/bytes]))
           (assert (= 1 (count @connections)))
           (when adopted? (assert (= 1 closed)))))))
    (assert (every? #(.isClosed ^Connection %) @connections))))


(defn- run-cases [^Path root]
  (let [rows      (mapv (fn [id] {:id id :label (str "row-" id)}) (range 8192))
        batch     (ds/->dataset (subvec rows 0 100))
        dataset   (ds/->dataset (subvec rows 0 128))
        view      (stream/view (fn [] [batch batch]) {:rows-count 200})
        observe   (ns-resolve 'collet.workbench.data 'observe)
        old-value (ns-resolve 'collet.workbench.data 'observed-value)
        output    (runtime/scratch-output! root {} {:name :bench :keep-state true} rows)]
    (try
      (audit batch output)
      (report :dataset #(data/preview dataset))
      ;; The inspector retains both Clojure data and a JSON-safe preview.
      (report :inspector
              #(if observe
                 (:preview (observe dataset))
                 (let [preview (data/observation-preview dataset)]
                   (old-value dataset)
                   preview)))
      (report :batches #(stream/with-resources (data/preview view)))
      (report :scratch #(stream/call-with-close (runtime/read-scratch-output output) data/preview))
      (finally (runtime/close-scratch-output! output)))
    (assert (not-any? #(.isFile ^java.io.File %) (file-seq (.toFile root))))))


(println "source" (str (io/resource "collet/workbench/data.clj")) (str (io/resource "collet/stream.clj")))


(let [root (Files/createTempDirectory "adoption-bench-" (make-array FileAttribute 0))]
  (try (run-cases root)
       (finally (stream/delete-tree! root) (shutdown-agents))))
