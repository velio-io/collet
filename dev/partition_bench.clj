(ns partition-bench
  "Run from the root with clojure -J-Xmx384m -M:dev dev/partition_bench.clj [heap]."
  (:require [collet.actions.slicer :as slicer]
            [collet.stream :as stream]
            [tech.v3.dataset :as ds])
  (:import [com.sun.management ThreadMXBean]
           [java.lang.management ManagementFactory]))


(def ^ThreadMXBean thread-bean (ManagementFactory/getThreadMXBean))


(def columns {:version 1 :fields [{:key :id :name "id" :type :int64}]})


(defn- partition-input [input]
  (slicer/prep-dataset {:sequence input :apply [[:partition {:size 100}]]}))


(defn- trial [batches location early?]
  (let [opens       (atom 0)
        closes      (atom 0)
        first-ns    (volatile! nil)
        before      (.getCurrentThreadAllocatedBytes thread-bean)
        start       (System/nanoTime)
        [rows live] (stream/with-resources
                     (let [source (stream/managed-view
                                   (fn []
                                     (swap! opens inc)
                                     (with-meta batches {:collet/close #(swap! closes inc)}))
                                   (if (= location :handle) (stream/schema-meta {} columns) {}))
                           output (partition-input source)
                           n      (reduce (fn [n batch]
                                            (when (zero? n) (vreset! first-ns (- (System/nanoTime) start)))
                                            (let [items (first (:items batch))
                                                  end   (+ n (count items))]
                                              (assert (= n (:id (first items))))
                                              (assert (= (dec end) (:id (peek items))))
                                              (if early? (reduced end) end)))
                                          0
                                          output)]
                       [n (- @opens @closes)]))
        elapsed     (- (System/nanoTime) start)
        allocated   (- (.getCurrentThreadAllocatedBytes thread-bean) before)]
    (assert (= rows (if early? 100 8192)))
    (assert (= @opens @closes))
    [(quot elapsed 1000) (quot @first-ns 1000) (quot allocated 1024) @opens live]))


(defn- summary [numbers]
  (let [v (vec (sort numbers))]
    [(first v) (v (quot (count v) 2)) (peek v)]))


(defn- bench []
  (doseq [location [:handle :batch :untyped]
          early?   [true false]]
    (let [batches (mapv (fn [start]
                          (cond-> (ds/->dataset {:id (range start (+ start 256))})
                            (= location :batch) (vary-meta stream/schema-meta columns)))
                        (range 0 8192 256))
          measure #(trial batches location early?)]
      (dotimes [_ (if early? 1000 350)] (measure))
      (let [samples (repeatedly 151 measure)]
        (prn location
             (if early? :early :full)
             (zipmap [:us :first-us :KiB :opens :live-before-scope-exit]
                     (map (fn [i] (summary (map #(nth % i) samples))) (range 5))))))))


(defn- heap-check []
  ;; Each incoming batch holds 1 MiB. A retained input head exceeds the heap.
  (stream/with-resources
   (let [shape      (update columns :fields conj {:key :payload :name "payload" :type :binary})
         make-batch (fn [i]
                      (ds/->dataset {:id      (range (* 100 i) (* 100 (inc i)))
                                     :payload (repeat 100 (byte-array 1048576))}))
         source     (stream/managed-view
                     #(iteration (fn [i] (when (< i 512) i)) :initk 0 :kf inc :vf make-batch)
                     (stream/schema-meta {} shape))
         heap       (.getHeapMemoryUsage (ManagementFactory/getMemoryMXBean))
         used       #(quot (.getUsed (.getHeapMemoryUsage (ManagementFactory/getMemoryMXBean))) 1048576)]
     (prn :max-MiB (quot (.getMax heap) 1048576))
     (assert (= 512
                (reduce (fn [i batch]
                          (assert (= (* 100 i) (:id (first (first (:items batch))))))
                          (when (zero? (mod (inc i) 128))
                            (System/gc)
                            (prn :groups (inc i) :post-gc-MiB (used)))
                          (inc i))
                        0
                        (partition-input source)))))))


(try
  (if (= "heap" (first *command-line-args*)) (heap-check) (bench))
  (finally (shutdown-agents)))
