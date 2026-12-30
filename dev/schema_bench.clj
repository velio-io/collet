(ns schema-bench
  "Run from the root with clojure -J-Xmx768m -M:dev dev/schema_bench.clj [compare]"
  (:require [clojure.java.io :as io]
            [collet.actions.slicer :as slicer]
            [collet.stream :as stream]
            [tech.v3.dataset :as ds])
  (:import [com.sun.management ThreadMXBean]
           [java.lang.management ManagementFactory]))


(def ^ThreadMXBean thread-bean (ManagementFactory/getThreadMXBean))


(defn- inputs [width mode]
  (let [extra  (mapv #(keyword (str "field" %)) (range (- width 2)))
        schema {:version 1
                :fields  (into [{:key :id :name "id" :type :int64}
                                {:key :label :name "label" :type :string}]
                               (map (fn [k] {:key k :name (name k) :type :int64}))
                               extra)}
        batch  (fn [n]
                 (let [data (ds/->dataset (reduce #(assoc %1 %2 (range 256))
                                                  {:id (range 256) :label (repeat 256 (str "a" n))}
                                                  extra))]
                   (cond-> data (= mode :canonical) (vary-meta stream/schema-meta schema))))]
    (with-meta (mapv batch (range 50))
               (cond-> {:ds-seq true} (= mode :declared) (merge (stream/declared-meta schema))))))


(defn- measure [params k expected read-cell]
  (let [before    (.getCurrentThreadAllocatedBytes thread-bean)
        start     (System/nanoTime)
        checksum  (stream/with-resources
                   (let [output (slicer/prep-dataset params)]
                     (reduce + (map #(long (read-cell (get % k))) output))))
        elapsed   (- (System/nanoTime) start)
        allocated (- (.getCurrentThreadAllocatedBytes thread-bean) before)]
    (assert (= expected checksum))
    [(quot allocated 1024) (quot elapsed 1000)]))


(defn- summary [numbers]
  (let [ordered (vec (sort numbers))]
    [(first ordered) (ordered (quot (count ordered) 2)) (peek ordered)]))


(defn- bench [width mode op run]
  (let [params           {:sequence (inputs width mode)
                          :apply    [(if (= op :select)
                                       [:select {:columns [:id]}]
                                       [:map {:with (fn [row] {:total (* 3 (:id row))})}])]}
        [k expected]     (if (= op :select) [:id 12750] [:total 38250])
        [warmups trials] (case run
                           :original [15 31]
                           (if (= op :select) [650 301] [100 101]))
        ;; Both consumers read the final value. Only last walks the full column.
        read-cell        (if (= run :indexed) #(nth % 255) last)
        trial            #(measure params k expected read-cell)
        sample           (stream/with-resources (first (slicer/prep-dataset params)))]
    (assert (= (if (= op :select) 1 (inc width)) (ds/column-count sample)))
    (assert (= (if (= op :select) (range 256) (map #(* 3 %) (range 256))) (seq (get sample k))))
    (dotimes [_ warmups] (trial))
    (let [results (repeatedly trials trial)]
      (prn {:run        run
            :width      width
            :mode       mode
            :op         op
            :thread-KiB (summary (map first results))
            :elapsed-us (summary (map second results))}))))


(try
  (println "sources" (str (io/resource "collet/stream.clj")) (str (io/resource "collet/actions/slicer.clj")))
  (doseq [run (if (= "compare" (first *command-line-args*)) [:original :warm :indexed] [:original])]
    (bench 2 :declared :map run)
    (doseq [width [2 20]
            op    [:select :map]
            mode  [:canonical :untyped]]
      (bench width mode op run)))
  (finally (shutdown-agents)))
