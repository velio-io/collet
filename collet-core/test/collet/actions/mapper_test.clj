(ns collet.actions.mapper-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [collet.actions.mapper :as sut]
   [collet.arrow :as collet.arrow]
   [collet.core :as collet]
   [collet.stream :as stream]
   [collet.test-fixtures :as tf]
   [collet.utils :as utils]
   [tech.v3.dataset :as ds]))


(use-fixtures :once (tf/instrument! 'collet.actions.mapper))


(deftest basic-mapper-test
  (testing "map over a simple sequence"
    (let [params {:sequence [1 2 3]}
          result (sut/map-sequence params nil)]
      (is (= {:current 1
              :idx     0
              :next    true
              :dataset [1 2 3]}
             (select-keys result [:current :idx :next :dataset])))
      (let [result (sut/map-sequence {:sequence [:whatever]} result)]
        (is (= {:current 2
                :idx     1
                :next    true
                :dataset [1 2 3]}
               (select-keys result [:current :idx :next :dataset])))
        (let [result (sut/map-sequence {:sequence [:whatever]} result)]
          (is (= {:current 3
                  :idx     2
                  :next    false
                  :dataset [1 2 3]}
                 (select-keys result [:current :idx :next :dataset])))))))

  (testing "map over a dataset"
    (let [params {:sequence [{:a 1 :b 2} {:a 3 :b 4} {:a 5 :b 6}]}
          result (sut/map-sequence params nil)]
      (is (= {:a 1 :b 2}
             (:current result)))
      (is (ds/dataset? (:dataset result)))))

  (testing "map over a dataset sequence"
    (let [data-seq [[{:a 1 :b 2 :c "text"} {:a 3 :b 4 :c "text"} {:a 5 :b 6 :c "text"}]
                    [{:a 7 :b 8 :c "text"} {:a 9 :b 10 :c "text"} {:a 11 :b 12 :c "text"}]
                    [{:a 13 :b 14 :c "text"} {:a 15 :b 16 :c "text"} {:a 17 :b 18 :c "text"}
                     {:a 19 :b 20 :c "last item"}]]
          columns  (collet.arrow/get-columns (first data-seq))]
      (with-open [writer (collet.arrow/make-writer "tmp/mapper-arrow-test.arrow" columns)]
        (doseq [data data-seq]
          (collet.arrow/write writer data)))
      (let [params {:sequence (collet.arrow/read-dataset "tmp/mapper-arrow-test.arrow" columns)}
            result (sut/map-sequence params nil)]
        (is (nil? (:rows-count result)))
        (is (= {:a 1 :b 2 :c "text"} (:current result)))
        (is (:next result))

        (let [result (loop [result (sut/map-sequence {:sequence [:whatever]} result)]
                       (if (:next result)
                         (recur (sut/map-sequence {:sequence [:whatever]} result))
                         result))]
          (is (false? (:next result)))
          (is (= 9 (:idx result)))
          (is (= {:a 19 :b 20 :c "last item"} (:current result)))))
      (io/delete-file "tmp/mapper-arrow-test.arrow"))))


(deftest mapper-copies-dependent-cells-before-lookahead
  (doseq [kind [:managed :single-use :lazy]]
    (let [events    (atom [])
          read-item (fn [x] (swap! events conj x) x)
          cell      (case kind
                      :managed (stream/managed-seq #(map read-item [1 2]) {} #(swap! events conj :cell-close))
                      :single-use (eduction (map read-item) (tf/single-use-input [1 2]))
                      :lazy (map read-item [1 2]))
          source    (stream/view (tf/tracked-reader events [(ds/->dataset {:tags [cell]})]) {})
          result    (sut/map-sequence {:sequence source} nil)
          tags      (get-in result [:current :tags])]
      (is (false? (:next result)))
      (is (= [1 2] (vec tags)))
      (is (= [1 2] (vec tags)))
      (is (= (cond-> [:open :read 1 2]
               (= kind :managed) (conj :cell-close)
               true (conj :close))
             @events)))))


(deftest nil-values-do-not-expand-mapper-lookahead
  (let [pulls (atom 0)
        input (map (fn [n] (swap! pulls inc) (when (= n 10000) :end)) (take 10001 (iterate inc 0)))
        state (sut/map-sequence {:sequence input} nil)]
    (is (nil? (:current state)))
    (is (:next state))
    (is (= 2 @pulls))))


(deftest first-row-needs-no-total
  (let [opened      (atom [])
        source      (stream/view #(map (fn [n] (swap! opened conj n) (ds/->dataset (if (= n 1) [] [{:n n} {:n n}])))
                                       (list 0 1 2 3 4))
                                 {})
        first-state (sut/map-sequence {:sequence source} nil)]
    (is (= [0] @opened))
    (is (= {:n 0} (:current first-state)))
    (is (:next first-state))
    (is (= [0 0 2 2 3 3 4 4]
           (loop [s     first-state
                  items []]
             (let [items (conj items (get-in s [:current :n]))]
               (if (:next s) (recur (sut/map-sequence {:sequence []} s) items) items)))))
    (is (= [0 1 2 3 4] @opened))))


(deftest empty-mapper-stops-before-following-effects
  (let [seen (atom 0)
        run  (:task-fn (collet/compile-task
                        (utils/eval-ctx)
                        {:name     :empty
                         :iterator {:next [:true? [:$mapper/has-next-item]]}
                         :actions  [{:name :row :type :mapper :params {:sequence []}}
                                    {:name :effect :type :custom :fn (fn [] (swap! seen inc))}]}))]
    (is (empty? (seq (run {:state {} :config {}}))))
    (is (zero? @seen))))


(def ^:private reader-schema
  {:version 1
   :fields  [{:key :id :name "external" :type :int32}
             {:key :label :name "label" :type :string}]})


(defn- reader-source [events batches]
  (stream/managed-view
   (fn []
     (swap! events conj :open)
     (with-meta batches
                (assoc (stream/declared-meta reader-schema)
                  :collet/close #(swap! events conj :close))))
   {}
   #(swap! events conj :dispose)))


(deftest mapper-uses-the-open-reader-and-exposes-only-the-current-row
  (stream/with-resources
   (let [events      (atom [])
         source      (reader-source events [(ds/->dataset []) (ds/->dataset {:external [3 1] :label [nil nil]})])
         first-state (sut/map-sequence {:sequence source} nil)
         last-state  (sut/map-sequence {:sequence []} first-state)]
     (is (= {:id 3 :label nil} (:current first-state)))
     (is (= {:id 1 :label nil} (:current last-state)))
     (is (= [true false] (mapv :next [first-state last-state])))
     (is (= [reader-schema reader-schema] (mapv stream/schema [first-state last-state])))
     (is (= #{:current :idx :next :collet.mapper/empty?} (set (keys first-state))))
     (is (= [:open :close] @events))
     (is (nil? (:collet/close (meta last-state)))))))


(deftest mapper-iteration-inherits-only-whole-row-schemas
  (doseq [no-rows? [true false]
          whole?   [true false]]
    (stream/with-resources
     (let [events (atom [])
           source (reader-source events (if no-rows? [] [(ds/->dataset {:external [1] :label [nil]})]))
           run    (:task-fn (collet/compile-task (utils/eval-ctx)
                                                 {:name     :iterate
                                                  :actions  [{:name      :item
                                                              :type      :mapper
                                                              :selectors {'data [:inputs :data]}
                                                              :params    {:sequence 'data}}]
                                                  :iterator {:next [:true? [:$mapper/has-next-item]]}
                                                  :return   (cond-> [:state :item :current] (not whole?) (conj :id))}))
           rows   (run {:state {} :config {} :inputs {:data source}})]
       (is (nil? (stream/schema rows)))
       (is (empty? @events))
       (is (= (cond no-rows? []
                    whole? [{:id 1 :label nil}]
                    :else [1])
              (vec rows)))
       (is (= (when whole? reader-schema) (stream/schema rows)))
       (is (= [:open :close] @events))))))


(deftest mapper-owns-only-its-reader
  (doseq [exit [:explicit :failure :interruption :scope]]
    (let [events (atom [])
          source (reader-source events [(ds/->dataset {:external [1 2 3 4]})])]
      (try
        (stream/with-resources
         (let [params {:sequence source}
               state  (sut/map-sequence params nil)]
           (is (= [:open] @events))
           (case exit
             :explicit (do (stream/close! state) (stream/close! state))
             :failure (with-redefs [collet.arrow/row-decoder
                                    (fn [_] (fn [_] (throw (ex-info "decode failed" {}))))]
                        (stream/close! state)
                        (is (thrown-with-msg? Exception #"decode failed" (sut/map-sequence params nil))))
             :interruption (try
                             (.interrupt (Thread/currentThread))
                             (is (thrown? InterruptedException (sut/map-sequence params state)))
                             (finally (Thread/interrupted)))
             :scope nil)
           (when-not (= :scope exit)
             (is (= :close (last @events)) (name exit)))))
        (is (= (if (= exit :failure) [:open :close :open :close] [:open :close]) @events))
        (is (= 1 (count source)))
        (finally (stream/close! source)))
      (is (= :dispose (last @events))))))


(deftest mapper-consumes-untagged-batches-once
  (let [opens   (atom 0)
        batches [(ds/->dataset {:id [1]}) (ds/->dataset {:id [2]})]
        source  (reify
                 clojure.lang.Sequential
                 clojure.lang.Seqable
                 (seq [_] (swap! opens inc) (seq batches)))
        params  {:sequence source}
        state   (sut/map-sequence params nil)]
    (is (= [1 2] (mapv #(get-in % [:current :id]) [state (sut/map-sequence params state)])))
    (is (= 1 @opens))))


(deftest mapper-keeps-typed-single-dataset-count-and-schema
  (let [batch (vary-meta (ds/->dataset {:external [2] :label [nil]}) merge (stream/declared-meta reader-schema))
        state (sut/map-sequence {:sequence batch} nil)]
    (is (= reader-schema (stream/schema state)))
    (is (= {:id 2 :label nil} (:current state)))
    (is (= 1 (:rows-count state)))
    (is (identical? batch (:dataset state)))))


(deftest mapper-keeps-reader-totals-without-counting-ahead
  (doseq [total [0 3]]
    (stream/with-resources
     (let [seen  (atom [])
           input (stream/view
                  (fn []
                    (with-meta
                      (map (fn [id] (swap! seen conj id) (ds/->dataset {:id [id]}))
                           (apply list (range total)))
                      {:rows-count total}))
                  {})
           state (sut/map-sequence {:sequence input} nil)]
       (is (= total (:rows-count state)))
       (is (= (if (zero? total) [] [0 1]) @seen))
       (is (= (zero? total) (:collet.mapper/empty? state)))
       (stream/close! state)))))


(deftest mapper-preserves-the-primary-error-when-closing-fails
  (stream/with-resources
   (let [primary (ex-info "decode" {})
         cleanup (ex-info "closing" {})
         source  (stream/view
                  #(with-meta [(ds/->dataset {:external [1 2]})]
                              (assoc (stream/declared-meta reader-schema) :collet/close (fn [] (throw cleanup))))
                  {})]
     (with-redefs [collet.arrow/row-decoder (fn [_] (fn [_] (throw primary)))]
       (let [error (try (sut/map-sequence {:sequence source} nil)
                        (catch Exception e e))]
         (is (identical? primary error))
         (is (= [cleanup] (vec (.getSuppressed ^Throwable primary)))))))))
