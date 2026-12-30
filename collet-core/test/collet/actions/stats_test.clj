(ns collet.actions.stats-test
  (:require
   [clojure.test :refer :all]
   [collet.actions.stats :as sut]
   [collet.stream :as stream]
   [collet.test-fixtures :as tf]
   [tech.v3.dataset :as ds]))


(deftest statistics-consume-logical-columns-once
  (let [metrics     {:sum [:sum :id] :mean [:mean :id] :median [:median :id] :q [:quartiles :id]}
        measure     #(sut/calc-stats {:sequence % :metrics metrics})
        expected    (measure (ds/->dataset {:id [2 5 1 4]}))
        declaration (stream/declared-meta {:version 1 :fields [{:key :id :name "external" :type :int32}]})
        batch       #(with-meta (ds/->dataset {:external %}) declaration)
        batches     [nil (batch [2]) (ds/->dataset []) nil (batch [5 1 4])]
        events      (atom [])
        view        (stream/view (tf/tracked-reader events batches) declaration)]
    (is (= 12.0 (:sum expected)))
    (is (= expected (measure view)))
    (is (= [:open :read :read :read :read :read :close] @events))
    (is (= expected (measure (tf/single-use-input batches))))
    (is (= expected (measure (batch [2 5 1 4]))))
    (is (= expected (measure (tf/single-use-input [{:id 2} {:id 5} {:id 1} {:id 4}]))))
    (reset! events [])
    (is (thrown? Exception (sut/calc-stats {:sequence view :metrics {:bad [:bad :id]}})))
    (is (= [:open :read :read :read :read :read :close] @events))))


(deftest test-calc-stats
  (let [data    [{:a 1 :b 2} {:a 3 :b 4} {:a 5 :b 6}]
        metrics {:sum-a       [:sum :a]
                 :min-b       [:min :b]
                 :max-a       [:max :a]
                 :mean-b      [:mean :b]
                 :median-a    [:median :a]
                 :quartiles-b [:quartiles :b]}
        result  (sut/calc-stats {:sequence data
                                 :metrics  metrics})]
    (is (= 9.0 (:sum-a result)))
    (is (= 2.0 (:min-b result)))
    (is (= 5.0 (:max-a result)))
    (is (= 4.0 (:mean-b result)))
    (is (= 3.0 (:median-a result)))
    (is (= [2.0 2.0 4.0 6.0 6.0]
           (:quartiles-b result)))))
