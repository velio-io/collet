(ns writer-bench
  "Run from the root with clojure -J-Xmx384m -M:dev dev/writer_bench.clj [heap|single|rows|lists|many-lists|deferred|pipeline]."
  (:require [clojure.java.io :as io]
            [collet.actions.file :as file]
            [collet.actions.slicer :as slicer]
            [collet.arrow :as arrow]
            [collet.runtime :as runtime]
            [collet.stream :as stream]
            [tech.v3.dataset :as ds])
  (:import [com.sun.management ThreadMXBean]
           [java.lang.management ManagementFactory]
           [java.lang.ref WeakReference]
           [java.nio.file Files Path]
           [java.nio.file.attribute FileAttribute]))


(def ^ThreadMXBean thread-bean (ManagementFactory/getThreadMXBean))


(def columns {:version 1 :fields [{:key :id :name "id" :type :int64}]})


(def task {:name :bench :keep-state true})


(def n 8192)


(defn- write! [mode source ^Path root]
  (if (= mode :scratch)
    (runtime/scratch-output! (str root) {:tasks [task]} task source)
    (file/write-into-file {:input source :file-name (str (.resolve root "out.parquet")) :format :parquet})))


(defn- check! [mode output mapped? rows]
  (try
    (stream/with-resources
     (let [data (if (= mode :scratch)
                  (runtime/read-scratch-output output)
                  (file/read-file {:path (:path output) :as :batches}))]
       (assert (= rows
                  (reduce (fn [i batch]
                            (let [end (+ i (ds/row-count batch))]
                              (assert (= (range i end) (seq (:id batch))))
                              (when mapped?
                                (assert (not (contains? batch :unused)))
                                (assert (= (range (inc i) (inc end)) (seq (:extra batch)))))
                              end))
                          0
                          data)))))
    (finally
     (when (= mode :scratch) (runtime/close-scratch-output! output)))))


(defn- trial [^Path root batches location mode]
  (let [path      (.resolve root "out.parquet")
        opens     (atom 0)
        closes    (atom 0)
        mapped?   (= location :mapped)
        metadata  (if (= location :batch) {} (stream/schema-meta {} columns))
        _ (case mode
            :fresh (Files/deleteIfExists path)
            :overwrite (spit (str path) "previous")
            nil)
        before    (.getCurrentThreadAllocatedBytes thread-bean)
        start     (System/nanoTime)
        output    (stream/with-resources
                   (let [input (stream/managed-view
                                (fn []
                                  (swap! opens inc)
                                  (with-meta batches {:collet/close #(swap! closes inc)}))
                                metadata)
                         data  (if mapped?
                                 (slicer/do-map-with input {:with (fn [{:keys [id]}] {:extra (inc id)})})
                                 input)
                         out   (write! mode data root)]
                     (assert (= 1 @opens @closes))
                     out))
        elapsed   (- (System/nanoTime) start)
        allocated (- (.getCurrentThreadAllocatedBytes thread-bean) before)]
    (check! mode output mapped? n)
    [(quot elapsed 1000) (quot allocated 1024)]))


(defn- summary [numbers]
  (let [v (vec (sort numbers))]
    [(first v) (v (quot (count v) 2)) (peek v)]))


(defn- bench [root]
  (doseq [location [:handle :batch :mapped]]
    (let [batches (mapv (fn [start]
                          (cond-> (ds/->dataset {:id (range start (+ start 128))})
                            (= location :batch) (vary-meta stream/schema-meta columns)))
                        (range 0 n 128))
          modes   [:fresh :overwrite :scratch]
          run     #(mapv (partial trial root batches location) modes)]
      (dotimes [_ 12] (run))
      (let [samples (repeatedly 21 run)]
        (doseq [[i mode] (map-indexed vector modes)]
          (prn location
               mode
               :us (summary (map #(get-in % [i 0]) samples))
               :KiB (summary (map #(get-in % [i 1]) samples))))))))


(defn- pipeline-trial [^Path root input mode]
  (let [path         (.resolve root "out.parquet")
        opens        (atom 0)
        closes       (atom 0)
        read-batches arrow/reader->external-batches]
    (if (= mode :fresh) (Files/deleteIfExists path) (spit (str path) "previous"))
    (with-redefs [arrow/reader->external-batches
                  (fn [reader names key-fn opts close]
                    (swap! opens inc)
                    (read-batches reader names key-fn opts #(do (swap! closes inc) (close))))]
      (let [before    (.getCurrentThreadAllocatedBytes thread-bean)
            start     (System/nanoTime)
            output    (stream/with-resources
                       (let [source (file/read-file {:path input :as :batches :batch-size 256})
                             data   (slicer/prep-dataset {:sequence source
                                                          :apply    [[:select {:columns [:id]}]
                                                                     [:map {:with (fn [row] {:extra (inc (:id row))})}]]})
                             out    (write! mode data root)]
                         (assert (= 1 @opens @closes))
                         out))
            elapsed   (- (System/nanoTime) start)
            allocated (- (.getCurrentThreadAllocatedBytes thread-bean) before)]
        ;; Check the destination separately from the source scan.
        (check! mode output true n)
        (assert (= 2 @opens @closes))
        [(quot elapsed 1000) allocated (Files/size path)]))))


(defn- pipeline [^Path root]
  (let [input (str (.resolve root "in.parquet"))]
    (file/write-into-file {:file-name input
                           :format    :parquet
                           :input     (ds/->dataset {:id (range n) :unused (repeat n "drop")})})
    (doseq [mode [:fresh :overwrite]]
      (let [trial #(pipeline-trial root input mode)]
        (dotimes [_ 5] (trial))
        (let [samples (repeatedly 11 trial)]
          (prn :pipeline mode
               :us (summary (map first samples))
               :bytes (summary (map second samples))
               :file-bytes (summary (map last samples))))))))


(defn- heap-check [root batch-size marker-size]
  ;; A fresh marker on each dataset exposes retention of a consumed prefix.
  ;; Only the heap case makes retaining the full traversal exceed the heap limit.
  (doseq [mode     [:fresh :scratch]
          location [:batch :mapped]]
    (let [mapped?    (= location :mapped)
          markers    (atom [])
          checkpoint (fn [i]
                       (System/gc)
                       (prn mode
                            location
                            i
                            :post-gc-MiB
                            (quot (.getUsed (.getHeapMemoryUsage (ManagementFactory/getMemoryMXBean))) 1048576)
                            :live-markers (count (remove #(.refersTo ^WeakReference % nil) @markers))))
          sample     (fn [i]
                       (when (or (zero? (mod i 128)) (and (= 1 batch-size) (#{199 201} i)))
                         (checkpoint i))
                       (let [marker (byte-array marker-size)
                             batch  (vary-meta (ds/->dataset {:id (range (* batch-size i) (* batch-size (inc i)))}) stream/schema-meta columns)]
                         (swap! markers conj (WeakReference. marker))
                         (vary-meta (if mapped? (slicer/do-map-with batch {:with (fn [{:keys [id]}] {:extra (inc id)})}) batch)
                                    assoc
                                    ::marker
                                    marker)))
          source     (stream/view #(iteration (fn [i] (when (< i 512) i)) :initk 0 :kf inc :vf sample) {})]
      (check! mode (stream/with-resources (write! mode source root)) mapped? (* batch-size 512))
      (checkpoint :done))))


(defn- row-retention [root]
  ;; A new marker per row makes a pinned lazy head visible across flushes.
  (doseq [mode [:rows :iterator]]
    (let [markers (java.util.ArrayList.)
          sample  (fn [i]
                    (when (#{230 4420 5500 8100} i)
                      (System/gc)
                      (prn mode i :live-markers (count (remove #(.refersTo ^WeakReference % nil) markers))))
                    (let [marker (byte-array 4096)]
                      (.add markers (WeakReference. marker))
                      (with-meta {:id i} {::marker marker})))]
      (check! :scratch
              (stream/with-resources
               (write! :scratch
                       (case mode
                         :rows (map sample (range n))
                         :iterator (with-meta (iteration (fn [i] (when (< i n) i)) :initk 0 :kf inc :vf sample)
                                              {:iteration true}))
                       root))
              false
              n))))


(defn- list-retention [root]
  ;; The source hands out the same iterator on every request. Count live
  ;; source strings separately from the decoded strings in the result.
  (doseq [mode [:plain :mapped :managed]]
    (let [size       65536
          opens      (atom 0)
          closes     (atom 0)
          markers    (java.util.ArrayList.)
          checkpoint (fn [i]
                       (System/gc)
                       (prn mode i :live-strings (count (remove #(.refersTo ^WeakReference % nil) markers))))
          item       (fn [i] (str "value-" i))
          sample     (fn [i]
                       (when (#{4096 32768 65535} i) (checkpoint i))
                       (assert (zero? @closes) "Reader released before list replay completed")
                       (let [s (item i)]
                         (.add markers (WeakReference. s))
                         s))
          it         (.iterator ^Iterable (range size))
          tags       (eduction (map sample)
                               (reify
                                Iterable
                                (iterator [_] (swap! opens inc) it)))
          batch      (vary-meta (ds/->dataset {:id [1]}) stream/schema-meta columns)
          rows       (case mode
                       :mapped (slicer/do-map-with [batch] {:with (fn [_] {:tags tags})})
                       :managed (stream/managed-seq (fn [] [{:tags tags}]) {} #(swap! closes inc))
                       :plain [{:tags tags}])]
      (stream/with-resources
       (let [out (write! :scratch rows root)]
         (try
           (let [values (:tags (first (stream/rows (runtime/read-scratch-output out))))]
             (assert (= 1 @opens))
             (when (= mode :managed) (assert (= 1 @closes)))
             (assert (= size (count markers) (count values)))
             (assert (every? #(= (item %) (nth values %)) (range size))))
           (finally (runtime/close-scratch-output! out)))))
      (checkpoint :done))))


(defn- many-lists-trial [root mapped?]
  ;; Count source payload separately from allocation or retained heap.
  (let [opens   (volatile! 0)
        reads   (volatile! 0)
        at-open (volatile! nil)
        open    arrow/open-spill!
        tags    (fn [_]
                  (let [it (.iterator ^Iterable (range 201))]
                    {:tags (eduction (map (fn [_] (vswap! reads inc) (.repeat "x" 512)))
                                     (reify
                                      Iterable
                                      (iterator [_] (vswap! opens inc) it)))}))
        ids     (range 200)
        batch   (vary-meta (ds/->dataset {:id ids}) stream/schema-meta columns)]
    (stream/with-resources
     (let [input     (if mapped? (slicer/do-map-with [batch] {:with tags}) (mapv tags ids))
           before    (.getCurrentThreadAllocatedBytes thread-bean)
           start     (System/nanoTime)
           out       (with-redefs [arrow/open-spill!
                                   (fn [prefix schema inferred?]
                                     (vreset! at-open [@opens @reads (* 512 @reads)])
                                     (open prefix schema inferred?))]
                       (write! :scratch input root))
           elapsed   (quot (- (System/nanoTime) start) 1000)
           allocated (- (.getCurrentThreadAllocatedBytes thread-bean) before)]
       (try
         (assert (= 200 @opens))
         (assert (= (* 200 201) @reads))
         (let [rows (stream/rows (runtime/read-scratch-output out))]
           (assert (= 200
                      (reduce (fn [n row]
                                (assert (= 201 (count (:tags row))))
                                (inc n))
                              0
                              rows))))
         [@at-open elapsed allocated]
         (finally (runtime/close-scratch-output! out)))))))


(defn- many-lists [root]
  (doseq [mapped? [false true]]
    (let [trial #(many-lists-trial root mapped?)]
      (dotimes [_ 5] (trial))
      (let [samples (repeatedly 11 trial)]
        (assert (apply = (map first samples)))
        (prn (if mapped? :mapped :plain)
             :before-open
             [:iterators :elements :payload-bytes]
             (ffirst samples)
             :us (summary (map second samples))
             :bytes (summary (map last samples)))))))


(defn- deferred-trial [kind]
  (stream/with-resources
   (let [reads                     (volatile! 0)
         item                      (fn [id] (vswap! reads inc) (str "value-" id))
         values                    (case kind
                                     :lazy (map item (range n))
                                     :managed (stream/managed-seq #(map item (range n)) {} nil)
                                     :eduction (eduction (map item) (range n)))
         batch                     (ds/->dataset {:tags [values]})
         before                    (.getCurrentThreadAllocatedBytes thread-bean)
         start                     (System/nanoTime)
         {:keys [columns batches]} (arrow/infer-batches {:batches [batch]})
         elapsed                   (quot (- (System/nanoTime) start) 1000)
         allocated                 (- (.getCurrentThreadAllocatedBytes thread-bean) before)
         sampled                   @reads]
     (assert (= :string (get-in columns [:fields 0 :element :type])))
     ;; Verify replay outside the measured interval.
     (let [tags (:tags (first (stream/rows batches)))]
       (assert (= n (reduce (fn [i x] (assert (= x (str "value-" i))) (inc i)) 0 tags) @reads)))
     [sampled elapsed allocated])))


(defn- deferred []
  (doseq [kind [:lazy :managed :eduction]]
    (let [trial #(deferred-trial kind)]
      (dotimes [_ 30] (trial))
      (let [samples (repeatedly 31 trial)]
        (prn kind
             :sampled (summary (map first samples))
             :us (summary (map second samples))
             :bytes (summary (map last samples)))))))


(let [root (Files/createTempDirectory "collet-writer-bench-" (make-array FileAttribute 0))]
  (try
    (println "sources" (str (io/resource "collet/stream.clj")) (str (io/resource "collet/actions/slicer.clj")))
    (case (first *command-line-args*)
      "pipeline" (pipeline root)
      "heap" (heap-check root 16 1048576)
      "single" (heap-check root 1 262144)
      "rows" (row-retention root)
      "lists" (list-retention root)
      "many-lists" (many-lists root)
      "deferred" (deferred)
      (bench root))
    (finally
     (file/delete-file {:path (str root) :recursive? true})
     (shutdown-agents))))
