(ns collet.test-fixtures
  (:require
   [clojure.java.io :as io]
   [malli.instrument :as mi])
  (:import
   [java.nio.file Files]
   [java.nio.file.attribute FileAttribute]))


(defn resource-path [resource-name]
  (some-> resource-name
          io/resource
          io/file
          str))


(defn- delete-tree!
  [^java.io.File root]
  (when (.exists root)
    (doseq [file (reverse (file-seq root))]
      (io/delete-file file true))))


(defn- with-temp-dir
  [test]
  (let [root (.getCanonicalFile (io/file "tmp"))]
    (delete-tree! root)
    (.mkdirs root)
    (try
      (test)
      (finally
       (delete-tree! root)))))


(defn instrument! [ns]
  (fn [test]
    (with-temp-dir
     (fn []
       (mi/collect! {:ns ns})
       (mi/instrument!)
       (test)))))


(defn run-pipeline!
  "Runs a compiled pipeline in an isolated Context and returns the terminal run
  metadata merged with task results captured before Artifact cleanup."
  [pipeline config]
  (let [dir       (-> (Files/createTempDirectory
                       "collet-test-"
                       (make-array FileAttribute 0))
                      .toFile)
        context   (requiring-resolve 'collet.core/context)
        start     (requiring-resolve 'collet.core/start)
        close     (requiring-resolve 'collet.core/close)
        results   (atom {})
        run-ready (promise)
        ctx       (context
                   {:data-dir         (.getAbsolutePath dir)
                    :on-task-complete (fn [task]
                                        (let [run    @run-ready
                                              name   (:task/name task)
                                              result (get run name)]
                                          (swap! results assoc
                                            name
                                            (cond
                                              (:ds-seq (meta result))
                                              (try (with-meta (into [] result) (dissoc (meta result) :collet/close))
                                                   (finally (when-let [close (:collet/close (meta result))] (close))))
                                              (seq? result) (doall result)
                                              :else result))))})]
    (try
      (let [run (start ctx pipeline config)]
        (deliver run-ready run)
        (merge @run @results))
      (finally
       (close ctx)
       (delete-tree! dir)))))


(defn counted-input
  "An untagged sequence. Count every attempt to start a traversal."
  [opens items]
  (reify
   clojure.lang.Sequential
   clojure.lang.Seqable
   (seq [_] (swap! opens inc) (seq items))))


(defn single-use-input
  "An unchunked eduction whose underlying iterator can only be acquired once."
  [items]
  (let [opened (atom false)]
    (eduction identity
              (reify
               Iterable
               (iterator [_]
                 (when-not (compare-and-set! opened false true)
                   (throw (ex-info "Input traversed twice" {})))
                 (clojure.lang.RT/iter items))))))


(defn typed-pipeline [rows]
  {:name  :typed-handoff
   :tasks [{:name          :load
            :keep-state    true
            :arrow-columns {:version 1 :fields [{:key :id :name "external" :type :int32}]}
            :actions       [{:name :rows :type :clj/identity :params [rows]}]}]})


(defn tracked-reader
  "Record pulls without chunking or prefetching. Pass to stream/view as its open function."
  [events batches]
  (fn []
    (swap! events conj :open)
    (let [^java.util.Iterator items (clojure.lang.RT/iter batches)]
      (with-meta
        (reify
         java.util.Iterator
         (hasNext [_] (.hasNext items))
         (next [_] (swap! events conj :read) (.next items)))
        {:collet/close #(swap! events conj :close)}))))
