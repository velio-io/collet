(ns join-bench
  "Run from the root with clojure -J-Xmx384m -M:dev dev/join_bench.clj [heap]."
  (:require [clojure.java.io :as io]
            [collet.actions.slicer :as slicer]
            [collet.stream :as stream]
            [tech.v3.dataset :as ds])
  (:import [com.sun.management ThreadMXBean]
           [java.lang.management ManagementFactory]))


(def ^ThreadMXBean thread-bean (ManagementFactory/getThreadMXBean))


(def columns
  {:version 1
   :fields  [{:key :id :name "id" :type :string}
             {:key :hash :name "hash" :type :string}]})


(def ids (mapv #(str "item-" %) (range 4608)))


(defn- input-batches [values]
  (mapv (fn [part]
          (ds/->dataset {:id part :hash (mapv #(str "hash-" %) part)}))
        (partitionv-all 128 values)))


(defn- source [location batches events side]
  (let [metadata #(when (= % location) (stream/schema-meta {} columns))]
    (stream/managed-view
     (fn []
       (swap! events conj [side :open])
       (with-meta batches (assoc (metadata :reader) :collet/close #(swap! events conj [side :close]))))
     (metadata :handle))))


(defn- consume! [output]
  (stream/with-cursor [cursor output]
    (let [head     (seq cursor)
          first-at (System/nanoTime)]
      (assert (= (count ids)
                 (reduce (fn [offset batch]
                           (let [end (+ offset (ds/row-count batch))]
                             (assert (= (subvec ids offset end) (seq (:id batch)) (seq (:right.id batch))))
                             (assert (= (seq (:hash batch)) (seq (:right.hash batch))))
                             end))
                         0
                         head)))
      first-at)))


(defn- trial [location left right]
  (stream/with-resources
   (let [events       (atom [])
         lhs          (source location left events :left)
         rhs          (source location right events :right)
         expected     [[:left :open] [:left :close] [:right :open] [:right :close]]
         options      {:sequence lhs
                       :apply    [[:join
                                   {:source :id
                                    :target :id
                                    :with   rhs
                                    :strict {:source-hash :hash :target-hash :hash}}]]}
         allocated    (.getCurrentThreadAllocatedBytes thread-bean)
         start        (System/nanoTime)
         output       (slicer/prep-dataset options)
         staged       (System/nanoTime)
         staged-bytes (- (.getCurrentThreadAllocatedBytes thread-bean) allocated)
         _ (assert (= expected @events))
         first-at     (consume! output)
         done         (System/nanoTime)
         total-bytes  (- (.getCurrentThreadAllocatedBytes thread-bean) allocated)
         _ (consume! output)
         replay       (System/nanoTime)]
     (stream/close! output)
     (assert (= expected @events))
     [(quot (- staged start) 1000)
      (quot (- first-at staged) 1000)
      (quot (- done start) 1000)
      (quot (- replay done) 1000)
      (quot staged-bytes 1024)
      (quot total-bytes 1024)])))


(defn- timings []
  (println "schema stage-us first-batch-after-stage-us through-read-us replay-us stage-KiB through-read-KiB")
  (let [left  (input-batches ids)
        right (input-batches (rseq ids))]
    (doseq [location [:handle :reader :batch :untyped]]
      (let [prepare (fn [batches]
                      (if (= location :batch)
                        (mapv #(vary-meta % stream/schema-meta columns) batches)
                        batches))
            left    (prepare left)
            right   (prepare right)]
        (dotimes [_ 5] (trial location left right))
        (dotimes [_ 9] (apply println (name location) (trial location left right)))))))


(defn- heap-check []
  ;; Each side produces 512 MiB of fresh, non-row metadata on a 384 MiB heap.
  (stream/with-resources
   (let [source (fn [side]
                  (let [sample (fn [i]
                                 (when (zero? (mod i 128))
                                   (System/gc)
                                   (prn side
                                        i
                                        :post-gc-MiB
                                        (quot (.getUsed (.getHeapMemoryUsage (ManagementFactory/getMemoryMXBean))) 1048576)))
                                 (let [part (subvec ids (* 9 i) (* 9 (inc i)))]
                                   (with-meta (ds/->dataset {:id part :hash part})
                                              (stream/schema-meta {::marker (byte-array 1048576)} columns))))]
                    (stream/view #(iteration (fn [i] (when (< i 512) i)) :initk 0 :kf inc :vf sample) {})))
         output (slicer/prep-dataset {:sequence (source :left)
                                      :apply    [[:join {:source :id :target :id :with (source :right)}]]})]
     (consume! output)
     (stream/close! output))))


(println "source" (str (io/resource "collet/actions/join.clj")))


(if (= "heap" (first *command-line-args*)) (heap-check) (timings))
