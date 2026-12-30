(ns slicer-mapper-bench
  "Run from the root with clojure -J-Xmx384m -M:dev dev/slicer_mapper_bench.clj [heap]."
  (:require [clojure.java.io :as io]
            [collet.actions.mapper :as mapper]
            [collet.actions.slicer :as slicer]
            [collet.stream :as stream]
            [tech.v3.dataset :as ds])
  (:import [com.sun.management ThreadMXBean]
           [java.lang.management ManagementFactory]))


(def ^ThreadMXBean thread-bean (ManagementFactory/getThreadMXBean))


(def n 8192)


(def columns
  {:version 1
   :fields  [{:key :id :name "id" :type :int64}
             {:key :bucket :name "bucket" :type :int64}]})


(def operations
  {:order  [:order {:by :id :comp compare}]
   :group  [:group {:by :bucket :join-groups false}]
   :fold   [:fold {:by :bucket :columns {:n :row-count :total [:sum :id]}}]
   :filter [:filter {:by :id :predicate odd?}]})


(defn- map-rows [source]
  (let [params {:sequence source}]
    (loop [state (mapper/map-sequence params nil)
           id    (dec n)]
      (assert (= id (get-in state [:current :id])))
      (if (:next state)
        (recur (mapper/map-sequence params state) (dec id))
        (assert (zero? id))))))


(defn- consume! [op source]
  (if (= op :mapper)
    (map-rows source)
    (let [result (slicer/prep-dataset {:sequence source :apply [(operations op)]})]
      (case op
        :order (assert (= (range n) (seq (:id result))))
        :group (do (assert (= 16 (count result)))
                   (doseq [[k d] result]
                     (assert (= (range (+ k (- n 16)) -1 -16) (seq (:id d))))))
        :fold (do (assert (= 16 (ds/row-count result)))
                  (assert (= n (reduce + (:n result))))
                  (assert (== (quot (* n (dec n)) 2) (reduce + (:total result)))))
        :filter (assert (= (range (dec n) 0 -2) (mapcat :id result)))))))


(defn- trial [op location batches]
  (let [events      (atom [])
        metadata    (if (= location :physical)
                      (stream/declared-meta columns)
                      (stream/schema-meta {} columns))
        start-bytes (.getCurrentThreadAllocatedBytes thread-bean)
        start       (System/nanoTime)]
    (stream/with-resources
     (let [source (stream/managed-view
                   (fn []
                     (swap! events conj :open)
                     (with-meta batches
                                (cond-> {:collet/close #(swap! events conj :close)}
                                  (= location :reader) (merge metadata))))
                   (if (= location :reader) {} metadata))]
       (consume! op source)
       (assert (= [:open :close] @events))))
    [(quot (- (System/nanoTime) start) 1000)
     (quot (- (.getCurrentThreadAllocatedBytes thread-bean) start-bytes) 1024)]))


(defn- timings []
  (let [batches (mapv (fn [ids] (ds/->dataset {:id ids :bucket (mapv #(mod % 16) ids)}))
                      (partitionv-all 256 (range (dec n) -1 -1)))]
    (doseq [location [:logical :reader :physical]
            op       [:mapper :order :group :fold :filter]]
      (dotimes [_ 5] (trial op location batches))
      (dotimes [_ 9] (apply println (name location) (name op) (trial op location batches))))))


(defn- heap-check []
  ;; These paths can consume a bounded amount at a time. Sorting and grouping
  ;; intentionally materialize results, so they are excluded.
  (doseq [op [:mapper :fold :filter]]
    (stream/with-resources
     (let [opens  (atom 0)
           sample (fn [i]
                    (when (zero? (mod i 128))
                      (System/gc)
                      (prn op
                           i
                           :post-gc-MiB
                           (quot (.getUsed (.getHeapMemoryUsage (ManagementFactory/getMemoryMXBean))) 1048576)))
                    (let [start (- (dec n) (* i 16))
                          ids   (range start (- start 16) -1)]
                      (with-meta (ds/->dataset {:id ids :bucket (mapv #(mod % 16) ids)})
                                 (assoc (stream/declared-meta columns) ::marker (byte-array 1048576)))))
           source (stream/view (fn []
                                 (swap! opens inc)
                                 (iteration (fn [i] (when (< i 512) i)) :initk 0 :kf inc :vf sample))
                               {})]
       (consume! op source)
       (assert (= 1 @opens))))))


(println "source" (str (io/resource "collet/actions/slicer.clj")))


(println "schema operation elapsed-us allocated-KiB")


(try (if (= "heap" (first *command-line-args*)) (heap-check) (timings)) (finally (shutdown-agents)))
