(ns ownership-bench
  "Run from the root with clojure -J-Xmx384m -J--add-opens=java.base/java.nio=ALL-UNNAMED -M dev/ownership_bench.clj"
  (:require [charred.api :as json]
            [clojure.java.io :as io]
            [collet.actions.file :as file]
            [collet.actions.http :as http]
            [collet.actions.join :as join]
            [collet.actions.slicer :as slicer]
            [collet.arrow :as arrow]
            [collet.stream :as stream]
            [tech.v3.dataset :as ds])
  (:import [com.sun.management ThreadMXBean]
           [java.io File]
           [java.lang.management ManagementFactory]
           [java.nio.file Files Path]
           [java.nio.file.attribute FileAttribute]))


(def ^ThreadMXBean thread-bean (ManagementFactory/getThreadMXBean))


(defn- parquet-input [data]
  (let [path (Files/createTempFile "ownership-" ".parquet" (make-array FileAttribute 0))]
    (try
      (file/write-into-file {:file-name (str path) :format :parquet :input data})
      (Files/readAllBytes path)
      (finally (Files/deleteIfExists path)))))


(defn- cases []
  (let [data  (ds/->dataset {:id (range 4608) :label (mapv #(str "item-" %) (range 4608))})
        input (parquet-input data)
        pages (mapv json/write-json-str (partition-all 128 (take 1024 (ds/rows data))))
        send  (fn [opts]
                {:status 200 :body (get pages (dec (get-in opts [:query-params "page"])) "[]")})]
    [[:join 4608
      #(slicer/prep-dataset {:sequence [data]
                             :apply    [[:join {:source :id :target :id :with [data]}]]})]
     [:http 1024
      #(:body (http/request-with-transport {:url        "http://fixture/items"
                                            :as         :json
                                            :pagination {:mode :page}}
                                           send))]
     [:parquet 4608 #(file/read-file {:input input :as :batches :format :parquet :batch-size 256})]]))


(defn- scan [kind source n early?]
  (let [rows (stream/reduce-batches
              (fn [offset batch]
                (let [end (+ offset (ds/row-count batch))]
                  (assert (= (range offset end) (seq (:id batch))))
                  (when (= kind :join)
                    (assert (= (seq (:right.id batch)) (seq (:id batch)))))
                  (if early? (reduced end) end)))
              0
              source)]
    (assert (= rows
               (if early?
                 (case kind
                   :join 4096
                   :parquet 256
                   :http 128)
                 n)))))


(defn- trial [[kind n make-source]]
  (let [allocated           (.getCurrentThreadAllocatedBytes thread-bean)
        start               (System/nanoTime)
        source              (make-source)
        ready               (System/nanoTime)
        [early full replay] (try
                              (when (= kind :http) (assert (= 8 (count source))))
                              (scan kind source n true)
                              (let [early (System/nanoTime)]
                                (scan kind source n false)
                                (let [full (System/nanoTime)]
                                  (scan kind source n false)
                                  [early full (System/nanoTime)]))
                              (finally (stream/close! source)))
        done                (System/nanoTime)
        bytes               (- (.getCurrentThreadAllocatedBytes thread-bean) allocated)]
    [(quot (- ready start) 1000)
     (quot (- early ready) 1000)
     (quot (- full early) 1000)
     (quot (- replay full) 1000)
     (quot (- done replay) 1000)
     (quot (- done start) 1000)
     bytes]))


(defn- audit [[kind n make-source]]
  ;; Keep counters and filesystem probes out of the timed trials.
  (let [root        (atom nil)
        connections (atom [])
        reads       (atom [])
        opens       (atom 0)
        closes      (atom 0)
        requests    (atom 0)
        connect     @#'join/connection
        read-page   @#'http/read-page
        request     @#'http/request-once
        writer      arrow/make-writer
        write!      @#'file/write-stream!
        wrap        arrow/reader->external-batches]
    (with-redefs [join/connection                (fn [dir]
                                                   (reset! root dir)
                                                   (let [db (connect dir)]
                                                     (swap! connections conj db)
                                                     db))
                  http/request-once              (fn [opts] (swap! requests inc) (request opts))
                  arrow/make-writer              (fn [^Path path schema]
                                                   (reset! root (.toFile (.getParent path)))
                                                   (writer path schema))
                  http/read-page                 (fn [dir i] (swap! reads conj i) (read-page dir i))
                  file/write-stream!             (fn [source ^Path path limit]
                                                   (reset! root (.toFile path))
                                                   (write! source path limit))
                  arrow/reader->external-batches (fn [reader names key-fn opts close!]
                                                   (swap! opens inc)
                                                   (wrap reader names key-fn opts #(do (swap! closes inc) (close!))))]
      (let [source        (make-source)
            ^File storage @root
            bytes         (reduce + (for [^File f (file-seq storage) :when (.isFile f)] (.length f)))]
        (try
          (assert (pos? bytes))
          (when (= kind :http)
            (assert (= 8 (count source)))
            (assert (empty? @reads)))
          (doseq [early? [true false false]]
            (scan kind source n early?)
            (assert (every? #(.isClosed ^java.sql.Connection %) @connections))
            (assert (= @opens @closes)))
          (case kind
            :join (assert (= 4 (count @connections)))
            :http (do (assert (= 9 @requests))
                      (assert (= (concat [0] (range 8) (range 8)) @reads)))
            :parquet (assert (= 3 @opens)))
          (finally (stream/close! source)))
        (assert (not (.exists storage)))
        (println "audit" (name kind)
                 "staged-bytes" bytes
                 "connections" (count @connections)
                 "requests" @requests
                 "page-reads" (count @reads)
                 "parquet-closes" @closes)))))


(defn- http-scans [[kind n make-source]]
  (let [source (make-source)]
    (try
      (dotimes [_ 40] (scan kind source n false))
      (println "kind full-us thread-bytes")
      (dotimes [_ 101]
        (let [allocated (.getCurrentThreadAllocatedBytes thread-bean)
              start     (System/nanoTime)]
          (scan kind source n false)
          (println "http"
                   (quot (- (System/nanoTime) start) 1000)
                   (- (.getCurrentThreadAllocatedBytes thread-bean) allocated))))
      (finally (stream/close! source)))))


(try
  (doseq [path ["stream" "actions/join" "actions/http" "actions/file" "arrow" "artifact"]]
    (println "source" (str (io/resource (str "collet/" path ".clj")))))
  (if (= "http" (first *command-line-args*))
    (http-scans (first (filter #(= :http (first %)) (cases))))
    (do
      (println "kind stage-us early-us full-us replay-us close-us total-us thread-bytes")
      (doseq [[kind _ _ :as spec] (cases)]
        (audit spec)
        (dotimes [_ 5] (trial spec))
        (dotimes [_ 11] (apply println (name kind) (trial spec))))))
  (finally (shutdown-agents)))
