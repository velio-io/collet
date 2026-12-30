(ns review-bench
  "Run with clojure -J-Xmx384m -J--add-opens=java.base/java.nio=ALL-UNNAMED -M dev/review_bench.clj"
  (:require [collet.actions.slicer :as slicer]
            [collet.arrow :as arrow]
            [collet.stream :as stream]
            [tech.v3.dataset :as ds])
  (:import [com.sun.management ThreadMXBean]
           [java.lang.management ManagementFactory]))


(def ^ThreadMXBean thread-bean (ManagementFactory/getThreadMXBean))


(defn- measure [label f]
  (dotimes [_ 30] (f))
  (let [trial   (fn []
                  (let [bytes (.getCurrentThreadAllocatedBytes thread-bean)
                        start (System/nanoTime)]
                    (f)
                    [(quot (- (System/nanoTime) start) 1000)
                     (- (.getCurrentThreadAllocatedBytes thread-bean) bytes)]))
        samples (repeatedly 31 trial)
        median  #(nth (sort (map % samples)) 15)]
    (prn {:case label :us (median first) :bytes (median second)})))


(defn- spill [columns inferred? rows]
  (let [{:keys [file]} (stream/collect! (fn [_] (arrow/open-spill! "review" columns inferred?))
                                        (fn [emit!] (emit! rows)))]
    (try (assert (pos? (.length ^java.io.File file)))
         (finally (stream/delete-file! file)))))


(let [ids     (vec (range 4096))
      fields  [{:key :id :name "external" :type :int64} {:key :x :name "x" :type :int64}]
      structs {:version 1 :fields [{:key :s :name "s" :type :struct :fields fields}]}
      nested  (mapv #(hash-map :s {:id % :x 42}) ids)
      tags    (mapv #(hash-map :id % :tags ["a" nil "b" "c"]) ids)
      columns (arrow/infer-schema! tags)
      input   (with-meta (ds/->dataset {:external ids :x ids})
                         (stream/declared-meta {:version 1 :fields fields}))
      opts    {:with (fn [{:keys [id]}] {:id (inc id)})}]
  (measure :struct #(spill structs false nested))
  (let [decode (arrow/row-decoder structs)
        rows   (mapv #(hash-map :s {"external" % "x" 42}) ids)]
    (measure :physical-struct
             #(let [result (mapv decode rows)]
                (assert (= 4096 (count result)))
                (assert (= {:id 4095 :x 42} (:s (peek result)))))))
  (let [{:keys [file]} (stream/collect! (fn [_] (arrow/open-spill! "read-struct" structs false))
                                        (fn [emit!] (emit! nested)))]
    (try
      (measure :read-struct
               #(stream/with-resources
                 (let [batch (first (arrow/read-dataset file structs))]
                   (assert (= 4096 (ds/row-count batch)))
                   (assert (= {:id 4095 :x 42} (last (:s batch)))))))
      (finally (stream/delete-file! file))))
  (measure :lists #(spill columns true tags))
  (measure :explicit-lists #(spill columns false tags))
  (let [mapped (slicer/do-map-with input {:with (fn [_] {:tags ["a" nil "b" "c"]})})]
    (measure :mapped-lists
             #(stream/with-cursor [cur mapped]
                (let [{:keys [columns batches]} (arrow/batch-input cur)]
                  (assert (= 4096 (ds/row-count (first batches))))
                  (assert (nil? (next batches)))
                  (spill columns false (first batches))))))
  (let [rows   (vec (repeat 32 {:tags (vec (repeat 2048 "item"))}))
        schema (arrow/infer-schema! rows)]
    (measure :long-lists #(spill schema true rows)))
  (measure :map #(assert (= 4096 (last (:id (slicer/do-map-with input opts))))))
  (measure :managed
           #(let [closed (volatile! 0)
                  rows   (stream/managed-seq (constantly ids) {} (fn [] (vswap! closed inc)))]
              (assert (= 8386560 (reduce + 0 rows)))
              (assert (= 1 @closed))))
  (measure :raw
           #(let [closed (volatile! 0)]
              (dotimes [_ 256]
                (let [it     (.iterator ^Iterable ids)
                      reader (reify
                              java.util.Iterator
                              (hasNext [_] (.hasNext it))
                              (next [_] (.next it))

                              java.io.Closeable
                              (close [_] (vswap! closed inc)))]
                  (stream/with-cursor [cur reader] (assert (zero? (.next cur))))))
              (assert (= 256 @closed)))))
