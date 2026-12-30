(ns collet.workbench-data-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [collet.actions.slicer :as slicer]
            [collet.runtime :as runtime]
            [collet.stream :as stream]
            [collet.test-fixtures :as tf]
            [collet.workbench.data :as data]
            [collet.workbench.fixtures :as fixtures]
            [tech.v3.dataset :as ds])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))


(deftest community-edn-formatting
  (let
    [text
     ";; Keep this comment\n{:name :read-orders,:type :collet.actions.http/request,:params {:url \"https://example.test/orders\" :method :get},:fn (fn [row] (let [amount (:amount row)] (if (pos? amount) amount 0))),:note \"commas, stay in strings\"}\n;; Keep this too\n"
     formatted (data/format-edn text)]
    (is (= (data/read-edn text) (data/read-edn formatted)))
    (is (str/starts-with? formatted ";; Keep this comment\n"))
    (is (str/ends-with? formatted ";; Keep this too"))
    (is (str/includes? formatted "commas, stay in strings"))
    (is (str/includes? formatted "\n :type   :collet.actions.http/request"))
    (is (not (str/includes? formatted ":read-orders,")))
    (is (= formatted (data/format-edn formatted)) "Formatting is idempotent")
    (is (every? #(<= (count %) 88) (str/split-lines formatted))))
  (testing "Formatting parses syntax without evaluating forms or resolving tags"
    (is (string? (data/format-edn "(throw (Exception. \"must not run\"))")))
    (is (str/includes? (data/format-edn ";; Configuration\n{:token #env \"TOKEN\"}") "#env \"TOKEN\""))))


(deftest generated-edn-and-previews-serialize-without-formatting
  (let [value  {:name   :read-orders
                :type   :collet.actions.http/request
                :params {:url "https://example.test/orders" :method :get}}
        source (data/source value)]
    (is (= value (data/read-edn source)))
    (with-redefs [data/format-edn (fn [_] (throw (ex-info "Unexpected formatting" {})))]
      (is (= source (data/source value)))
      (is (= source (:edn (data/preview value))))))
  (let [pattern   (java.util.regex.Pattern/compile "foo\\d+" java.util.regex.Pattern/CASE_INSENSITIVE)
        source    (data/source {:pattern pattern})
        read-back (:pattern (data/read-edn source))]
    (is (str/includes? source "#rgx"))
    (is (= (.pattern pattern) (.pattern read-back)))
    (is (= (.flags pattern) (.flags read-back))))
  (let [preview (data/preview (vec (repeat 101 {:value (apply str (repeat 4001 "x"))})))]
    (is (:truncated preview))
    (is (<= (count (:edn preview)) 50000))))


(deftest formatting-rejects-unusable-input
  (doseq [text [nil {} (apply str (repeat 262145 "x"))]]
    (is (thrown-with-msg? Exception #"smaller than 256 KiB" (data/format-edn text))))
  (is (thrown? Exception (data/format-edn "{:broken [1}"))))


(deftest wide-rows-stop-at-the-preview-character-budget
  (let [opened  (atom 0)
        source  (stream/view #(repeatedly (fn [] (swap! opened inc) (ds/->dataset [{:base64 (apply str (repeat 8000 "a"))}]))) {})
        preview (data/preview source)]
    (is (:truncated preview))
    (is (< 0 @opened 15))
    (is (<= (reduce + (map #(count (get % "base64")) (:value preview))) 32768))
    (is (= "<deferred sequence; inspect the retained task output>" (:value (data/observe source))))))


(deftest nil-values-do-not-expand-preview-lookahead
  (let [pulls  (atom 0)
        input  (map (fn [n] (swap! pulls inc) (when (= n 10000) :end)) (take 10001 (iterate inc 0)))
        result (data/preview input)]
    (is (= 100 (:count result)))
    (is (:truncated result))
    (is (= 100 @pulls))))


(deftest preview-closes-standalone-rows
  (doseq [fail? [false true]]
    (let [events (atom [])
          source (stream/managed-seq (tf/tracked-reader events (repeat 101 {:id 1})) {} nil)]
      (try
        (if fail?
          (is (thrown-with-msg? Exception
                                #"assertion failed"
                                (data/preview source (fn [_] (throw (ex-info "assertion failed" {}))))))
          (is (= 100 (:count (data/preview source)))))
        (is (= {:open 1 :read (if fail? 1 100) :close 1} (frequencies @events)))
        (finally (stream/close! source))))))


(deftest preview-borrows-only-a-bounded-cursor
  (let [events (atom [])
        batch  (ds/->dataset {:id (range 100)})
        source (stream/managed-view
                #(do (swap! events conj :open)
                     (with-meta (lazy-seq
                                 (cons batch (lazy-seq (swap! events conj :extra) [batch])))
                                {:collet/close (fn [] (swap! events conj :close))}))
                {}
                #(swap! events conj :dispose))]
    (try
      (dotimes [_ 2]
        (let [sample (data/preview source)]
          (is (= 100 (:count sample)))
          (is (:truncated sample))))
      (is (= [:open :close :open :close] @events))
      (finally (stream/close! source)))
    (is (= :dispose (last @events)))))


(deftest preview-then-export-grouped-lists
  (let [path     (Files/createTempDirectory "preview-export" (make-array FileAttribute 0))
        events   (atom [])
        expected (mapv str (range 401))
        source   (stream/view
                  (fn []
                    (let [batch (ds/->dataset {:tags [(tf/single-use-input expected)]})]
                      ((tf/tracked-reader events [batch]))))
                  {})]
    (try
      (stream/with-resources
       (let [groups (slicer/prep-dataset {:sequence source :apply [[:partition {:size 1 :as :group}]]})]
         (is (:deferred (data/observation-preview groups)))
         (is (empty? @events))
         (is (= 1 (:count (data/preview groups))))
         (is (= [:open :read :close] @events))
         (let [out (runtime/scratch-output! path {} {:name :export :keep-state true} groups)]
           (try
             (is (= [:open :read :close :open :read :close] @events))
             (let [export (runtime/read-scratch-output out)]
               (is (= [{:group [{:tags expected}]}] (vec (stream/rows export))))
               (stream/with-cursor [cur export]
                 (is (.hasNext ^java.util.Iterator cur))
                 (runtime/close-scratch-output! out)
                 (is (false? (.hasNext ^java.util.Iterator cur)))))
             (finally (runtime/close-scratch-output! out))))))
      (is (not-any? #(.isFile ^java.io.File %) (file-seq (.toFile path))))
      (finally (stream/delete-tree! path)))))


(deftest preview-honors-reader-schema-even-without-rows
  (let [columns {:version 1
                 :fields  [{:key :item/id :name "item_id" :type :int64}
                           {:key :label :name "label" :type :string}]}]
    (doseq [batches [[] [(ds/->dataset {:item_id [7]})]]]
      (let [source  (stream/view #(with-meta batches (stream/declared-meta columns)) {})
            preview (data/preview source)]
        (is (= ["item/id" "label"] (:columns preview)))
        (is (= ["[:$mapper/item :item/id]" "[:$mapper/item :label]"] (:columnSelectors preview)))
        (is (= (if (seq batches) [[7 nil]] []) (:rows preview)))
        (is (= (count batches) (:count preview)))
        (is (= "dataset-batches" (:representation preview)))))))


(deftest one-shot-results-are-passive-until-explicit-preview
  (let [reads  (atom 0)
        source (reify
                clojure.lang.Sequential
                clojure.lang.Seqable
                (seq [_] (swap! reads inc) (seq [(ds/->dataset {:id [1 2]})])))]
    (is (:deferred (data/observation-preview {:input source})))
    (is (string? (:value (data/observe source))))
    (data/safe-value [source])
    (is (zero? @reads))
    (is (= [[1] [2]] (:rows (data/preview source))))
    (is (= 1 @reads))))


(deftest fixture-assertion-and-preview-share-a-traversal
  (let [events (atom [])
        rows   (mapv #(hash-map :id %) (range 100))
        source (stream/view #(do (swap! events conj :open)
                                 (with-meta [(ds/->dataset rows)]
                                            {:collet/close (fn [] (swap! events conj :close))}))
                            {})
        checks (atom {})
        spec   {:name :test :tasks [{:name :rows :actions [{:name :read :type :clj/identity :params [1]}]}]}
        result (#'fixtures/execute-case
                {}
                spec
                {:expect {:rows {:rows rows}}}
                {:scope "action" :task-name "rows" :index 0}
                (fn [a]
                  (assoc a
                    :type :custom
                    :fn (fn [& _] source)))
                checks)]
    (is (= {:rows true} @checks))
    (is (= 100 (get-in result [:result :preview :count])))
    (is (= [:open :close] @events))))


(deftest passive-preview-never-probes-a-counted-reader
  (let [reads  (atom 0)
        source (reify
                clojure.lang.Sequential
                clojure.lang.Counted
                (count [_] (swap! reads inc) 1)

                clojure.lang.Seqable
                (seq [_] (swap! reads inc) (seq [1])))]
    (is (:deferred (data/observation-preview source)))
    (is (zero? @reads))))


(deftest preview-preserves-nested-row-selectors
  (let [sample (data/preview (ds/->dataset [{:id 1 :nested {"x" 2}}]))]
    (is (some #{{:path [0 "nested" "x"] :selector "[:$mapper/item :nested \"x\"]"}} (:selectors sample)))
    (is (not-any? #(= [0] (:path %)) (:selectors sample)))))
