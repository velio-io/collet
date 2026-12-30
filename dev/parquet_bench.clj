(ns parquet-bench
  "From the root run clojure -J-Xmx384m -J--add-opens=java.base/java.nio=ALL-UNNAMED -M dev/parquet_bench.clj"
  (:require [clojure.java.io :as io]
            [collet.actions.file :as file]
            [collet.arrow :as arrow]
            [collet.artifact :as artifact]
            [collet.runtime :as runtime]
            [collet.stream :as stream]
            [tech.v3.dataset :as ds])
  (:import [com.sun.management ThreadMXBean]
           [java.lang.management ManagementFactory]
           [java.lang.ref WeakReference]
           [java.nio.file Files Path]
           [java.nio.file.attribute FileAttribute]
           [java.sql Connection]))


(def ^ThreadMXBean thread-bean (ManagementFactory/getThreadMXBean))


(defn- sample [f]
  (let [before    (.getCurrentThreadAllocatedBytes thread-bean)
        start     (System/nanoTime)
        result    (f)
        elapsed   (quot (- (System/nanoTime) start) 1000)
        allocated (- (.getCurrentThreadAllocatedBytes thread-bean) before)]
    [result elapsed allocated]))


(defn- scan [view n early?]
  (let [counted (stream/reduce-batches
                 (fn [i batch]
                   (let [end (+ i (ds/row-count batch))]
                     (assert (= (range i end) (seq (:id batch))))
                     (when (= n 1)
                       (assert (= (* 9 1024 1024) (count (first (:label batch))))))
                     (when-let [items (:items batch)]
                       (assert (= [(str i) nil] (first items))))
                     (if early? (reduced end) end)))
                 0
                 view)]
    (assert (if early? (<= 1 counted n) (= n counted)))))


(defn- write-file [^Path target input]
  (file/write-into-file {:input input :file-name (str target) :format :parquet}))


(defn- check-file [^Path target n]
  (let [data (file/read-file {:path (str target) :as :dataset})]
    (assert (= (range n) (seq (:id data))))))


(defn- cases [^Path root]
  (let [n        8192
        rows     (mapv (fn [id] {:id id :label (str "row-" id)}) (range n))
        data     (ds/->dataset rows)
        source   (doto (.resolve root "source.parquet") (write-file data))
        bytes    (Files/readAllBytes source)
        target   (.resolve root "out.parquet")
        task     {:name :bench :keep-state true}
        input    #(file/read-file {:path (str source) :as :batches})
        wide     (mapv (fn [id] {:id id :label (str id (apply str (repeat 32000 "x")))}) (range 300))
        oversize [{:id 0 :label (.repeat "x" (* 9 1024 1024))}]
        nested   (mapv (fn [id] {:id id :items [(str id) nil]}) (range 2048))
        schema   {:version 1
                  :fields  [{:key :id :name "item_id" :type :int64}
                            {:key :items :name "items" :type :list :element {:type :string}}]}]
    (concat
     (for [mode [:fresh :overwrite]]
       ;; One source scan and one untimed read of the written destination.
       [mode 2
        (fn []
          (if (= mode :fresh)
            (Files/deleteIfExists target)
            (spit (str target) "old contents"))
          (let [[_ us allocated] (sample #(write-file target (input)))]
            (check-file target n)
            [us allocated (Files/size target)]))])
     [[:dataset 1
       (fn []
         (let [[_ us allocated] (sample #(check-file source n))]
           [us allocated (Files/size source)]))]]
     (for [[mode open] [[:batches input]
                        [:staged #(file/read-file {:input bytes :as :batches :format :parquet})]]]
       [mode 3
        (fn []
          (let [[view first-us first-bytes] (sample #(let [v (open)]
                                                       (scan v n true)
                                                       v))
                [_ us allocated]            (sample #(do (scan view n false) (scan view n false)))]
            [(+ first-us us) (+ first-bytes allocated) (Files/size source) first-us]))])
     (for [[mode records parts opts] [[:single rows nil task]
                                      [:nested nested nil (assoc task :arrow-columns schema)]
                                      [:split wide 2 task]
                                      [:oversize oversize 1 task]]]
       [mode (inc (* 2 (or parts 1)))
        (fn []
          (let [[out us allocated] (sample #(runtime/scratch-output! (str root) {} opts records))
                art                (:artifact out)]
            (try
              (assert (= parts (:artifact/parts art)))
              (assert (= (if parts 2 1) (:artifact/version art)))
              (let [[_ read-us read-bytes]
                    (sample #(let [view (runtime/read-scratch-output out)]
                               (assert (= (:artifact/schema art) (stream/schema view)))
                               (doseq [early? [true false false]] (scan view (count records) early?))))]
                [(+ us read-us) (+ allocated read-bytes) (:artifact/bytes art) us])
              (finally (runtime/close-scratch-output! out)))))]))))


(defn- trial [[_ _ run]]
  (stream/with-resources (run)))


(defn- audit [[mode scans :as spec]]
  ;; The baseline opened DuckDB from artifact. Resolve its new owner when
  ;; available so exactly the same probe runs on both source snapshots.
  (let [adapter (or (find-ns 'collet.parquet) (the-ns 'collet.artifact))
        open-var (ns-resolve adapter 'streaming-duckdb)
        copy-var (ns-resolve adapter 'arrow-ipc->parquet!)
        copy! @copy-var
        open @open-var
        copies (atom [])
        connections (atom [])
        ipc-sizes (atom [])
        stats-count (atom 0)
        records arrow/read-arrow-record-batches
        stats @#'artifact/payload-stats
        [_ _ bytes]
        (with-redefs-fn
          {open-var (fn []
                      (let [c (open)]
                        (swap! connections conj c)
                        c))
           copy-var (fn
                      ([source target] (copy! source target))
                      ([source target ordered?]
                       (swap! copies conj (Files/size ^Path source))
                       (copy! source target ordered?)))
           #'arrow/read-arrow-record-batches
           (fn [source columns]
             (swap! ipc-sizes conj (Files/size (.toPath (io/file (str source)))))
             (records source columns))
           #'artifact/payload-stats
           (fn [paths] (swap! stats-count inc) (stats paths))}
          #(trial spec))]
    (assert (= scans (count @connections)) [mode scans (count @connections)])
    (assert (every? #(.isClosed ^Connection %) @connections))
    (assert (= (case mode
                 :split 2
                 (:single :nested :oversize :fresh :overwrite) 1
                 0)
               (count @copies)))
    (assert (= (case mode
                 (:split :oversize) 2
                 (:single :nested) 1
                 0)
               (count @ipc-sizes)))
    (assert (= (if (seq @ipc-sizes) 3 0) @stats-count))
    (println "audit" (name mode)
             "closed" scans
             "ipc-input-bytes" @ipc-sizes
             "copy-input-bytes" @copies
             "payload-scans" @stats-count
             "parquet-bytes" bytes)))


(defn- check-retention! [root]
  ;; Separate from timing. Check reachability at the last batch of each IPC pass.
  (let [detach  @#'arrow/root->records
        seen    (atom [])
        live    (atom [])
        task    {:name          :bench
                 :keep-state    true
                 :arrow-columns {:version 1
                                 :fields  [{:key :id :name "id" :type :int64}
                                           {:key :payload :name "payload" :type :binary}]}}
        payload (byte-array (* 512 1024))
        rows    (mapv (fn [id] {:id id :payload payload}) (range 120))]
    (with-redefs [arrow/root->records
                  (fn [root columns]
                    (let [batch (detach root columns)]
                      (when (= 7 (mod (count @seen) 8))
                        (System/gc)
                        (swap! live conj (count (filter #(.get ^WeakReference %) (take-last 7 @seen)))))
                      (swap! seen conj (WeakReference. batch))
                      batch))]
      (stream/with-resources
       (let [out (runtime/scratch-output! (str root) {} task rows)]
         (try
           (println "detached" (count @seen)
                    "previous batches still live" @live
                    "parts" (get-in out [:artifact :artifact/parts]))
           (assert (= 16 (count @seen)))
           (assert (every? #(<= % 1) @live))
           (finally (runtime/close-scratch-output! out))))))))


(try
  (doseq [path ["artifact" "actions/file" "arrow" "stream"]]
    (println "source" (str (io/resource (str "collet/" path ".clj")))))
  (println "adapter" (boolean (find-ns 'collet.parquet)))
  (println "kind elapsed-us thread-bytes parquet-bytes [early-or-publish-us]")
  (let [root (Files/createTempDirectory "parquet-bench-" (make-array FileAttribute 0))]
    (try
      (if (= ["heap"] (vec *command-line-args*))
        (check-retention! root)
        (doseq [[mode _ _ :as spec] (cases root)]
          (audit spec)
          (dotimes [_ 5] (trial spec))
          (dotimes [_ 11] (apply println (name mode) (trial spec)))))
      (finally (stream/delete-tree! root))))
  (finally (shutdown-agents)))
