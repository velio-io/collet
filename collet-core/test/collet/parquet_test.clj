(ns collet.parquet-test
  (:require
   [clojure.test :refer [deftest is]]
   [collet.arrow :as arrow]
   [collet.parquet :as sut]
   [collet.stream :as stream]
   [tech.v3.dataset :as ds])
  (:import
   [java.nio.file Files Path]
   [java.nio.file.attribute FileAttribute]))


(deftest parquet-open-preserves-setup-and-release-failures
  (doseq [read! [sut/open-batches sut/read-dataset]]
    (let [primary    (ex-info "statement failed" {})
          cleanup    (ex-info "connection close failed" {})
          closes     (atom 0)
          connection (reify
                      java.sql.Connection
                      (createStatement [_] (throw primary))
                      (close [_] (swap! closes inc) (throw cleanup)))]
      (with-redefs [sut/streaming-duckdb (constantly connection)]
        (is (identical? primary
                        (try (read! "unused" identity)
                             (catch Throwable t t))))
        (is (= 1 @closes))
        (is (= [cleanup] (vec (.getSuppressed ^Throwable primary))))))))


(deftest standalone-scan-preserves-physical-names-and-declared-keys
  (let [root    (Files/createTempDirectory "parquet-scan-" (make-array FileAttribute 0))
        source  (.resolve root "source.arrow")
        target  (.resolve root "owner's.parquet")
        columns {:version 1 :fields [{:key :item/id :name "item_id" :type :int64}]}
        rows    (mapv #(hash-map :item/id %) [9 3 7])]
    (try
      (with-open [writer ^java.io.Closeable (arrow/make-writer source columns)]
        (arrow/write writer rows))
      (is (= target (sut/arrow-ipc->parquet! source target)))
      (is (= [9 3 7] (vec (get (sut/read-dataset target identity) "item_id"))))
      (stream/with-resources
       (let [external (sut/open-batches target identity 2)
             declared (sut/open-typed-batches target columns 1)]
         (is (= [2 1] (mapv ds/row-count external)))
         (is (= ["item_id"] (mapv :key (:fields (stream/schema (first external))))))
         (is (= [1 1 1] (mapv ds/row-count declared)))
         (is (= rows (vec (stream/rows declared))))))
      (doseq [mode [:early :error :normal]]
        (let [open   arrow/reader->external-batches
              closes (atom 0)]
          (with-redefs [arrow/reader->external-batches
                        (fn [reader names key-fn opts close]
                          (open reader names key-fn opts #(do (swap! closes inc) (close))))]
            (let [source (sut/open-batches target keyword 1)]
              (try
                (case mode
                  :early (is (= 1 (stream/reduce-batches (fn [_ _] (reduced 1)) 0 source)))
                  :error (is (thrown-with-msg? Exception
                                               #"stop"
                                               (stream/reduce-batches (fn [_ _] (throw (ex-info "stop" {}))) 0 source)))
                  :normal (is (= 3 (stream/reduce-batches (fn [n _] (inc n)) 0 source))))
                (is (= 1 @closes) (name mode))
                (finally (stream/close! source)))
              (is (= 1 @closes))))))
      (finally (stream/delete-tree! root)))))


(deftest failing-part-copy-closes-the-source-and-removes-the-private-ipc
  (let [root    (Files/createTempDirectory "parquet-parts-" (make-array FileAttribute 0))
        source  (.resolve root "physical.arrow")
        failure (ex-info "part copy" {})
        columns {:version 1 :fields [{:key :id :name "id" :type :int64}]}
        closes  (atom 0)
        writes  (atom [])]
    (try
      (with-redefs [arrow/read-arrow-record-batches
                    (fn [_ _]
                      (with-meta [[{:id 1}] [{:id 2}] [{:id 3}]]
                                 {:collet/close #(swap! closes inc)}))
                    sut/arrow-ipc->parquet!
                    (fn [^Path piece target ordered?]
                      (is (pos? (Files/size piece)))
                      (is (false? ordered?))
                      (swap! writes conj target)
                      (when (= 1 target) (throw failure)))]
        (is (identical? failure
                        (try (sut/write-parts! source columns identity)
                             (catch Throwable t t))))
        (is (= 1 @closes))
        (is (= [0 1] @writes))
        (is (empty? (.listFiles (.toFile root)))))
      (finally (stream/delete-tree! root)))))


(deftest directory-names-do-not-replace-columns
  (let [root (Files/createTempDirectory "parquet-hive-" (make-array FileAttribute 0))]
    (try
      (doseq [folder ["id=9" "year=2024"]]
        (let [directory (Files/createDirectory (.resolve root ^String folder) (make-array FileAttribute 0))
              source    (.resolve directory "source.arrow")
              target    (.resolve directory "data.parquet")
              columns   {:version 1 :fields [{:key :id :name "id" :type :int64}]}]
          (with-open [writer ^java.io.Closeable (arrow/make-writer source columns)]
            (arrow/write writer [{:id 1} {:id 2}]))
          (sut/arrow-ipc->parquet! source target)
          (is (= [{:id 1} {:id 2}] (vec (ds/rows (sut/read-dataset target keyword)))))
          (is (= [{:id 1} {:id 2}]
                 (stream/with-resources (into [] (mapcat ds/rows) (sut/open-batches target keyword)))))))
      (finally (stream/delete-tree! root)))))
