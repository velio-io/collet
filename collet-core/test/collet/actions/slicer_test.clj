(ns collet.actions.slicer-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [collet.actions.join :as join]
   [collet.actions.slicer :as sut]
   [collet.arrow :as collet.arrow]
   [collet.core :as collet]
   [collet.schema :as schema]
   [collet.store.datalevin :as datalevin]
   [collet.stream :as stream]
   [collet.test-fixtures :as tf]
   [collet.utils :as utils]
   [tech.v3.dataset :as ds])
  (:import
   [java.time LocalDate]
   [java.time.format DateTimeFormatter]))


(use-fixtures :once (tf/instrument! 'collet.actions.slicer))


(defn- run-durable-pipeline
  [pipeline config]
  (let [results   (atom {})
        run-ready (promise)
        ctx       (collet/context
                   {:store            (datalevin/store
                                       {:dir (str "tmp/" (random-uuid))})
                    :on-task-complete (fn [task]
                                        (let [run  @run-ready
                                              name (:task/name task)]
                                          (swap! results assoc name (get run name))))})
        pipeline  (collet/compile-pipeline pipeline)
        run       (collet/start ctx pipeline config)]
    (try
      (deliver run-ready run)
      (let [result @run]
        (when-not (= :done (:run/status result))
          (throw (ex-info "Durable test pipeline failed." {:run result})))
        @results)
      (finally
       (collet/close ctx)))))


(defn data->dataset-seq
  [file data-seq]
  (let [columns (collet.arrow/get-columns (first data-seq))]
    (with-open [writer (collet.arrow/make-writer file columns)]
      (doseq [data data-seq]
        (collet.arrow/write writer data)))
    (collet.arrow/read-dataset file columns)))


(deftest prep-dataset-test
  (testing "flattening a sequence over the nested collection (by :street value)"
    (let [result (sut/prep-dataset
                  {:sequence [{:id        1
                               :name      "John"
                               :addresses [{:street "Main St." :city "Springfield"}
                                           {:street "NorthG St." :city "Springfield"}]}
                              {:id 2 :name "Jane" :addresses [{:street "Elm St." :city "Springfield"}]}
                              {:id 3 :name "James" :addresses []}]
                   :apply    [[:flatten {:by {:street [:addresses [:$/cat :street]]}}]]})]
      (is (= 4 (ds/row-count result)))
      (is (= 4 (ds/column-count result)))
      (is (= [:id :name :addresses :street]
             (ds/column-names result)))
      (is (= ["Main St." "NorthG St." "Elm St." nil]
             (-> result (ds/column :street) vec))))

    (let [data-seq [[{:id 1 :name "John" :addresses ["Main St." "NorthG St."]}
                     {:id 2 :name "Jane" :addresses ["Elm St."]}]
                    [{:id 3 :name "James" :addresses []}
                     {:id 4 :name "Jacob" :addresses ["NorthG St." "Elm St."]}]]
          sequence (data->dataset-seq "tmp/slicer-flattening-arrow-test.arrow" data-seq)
          result   (sut/prep-dataset
                    {:sequence sequence
                     :apply    [[:flatten {:by {:street [:addresses]}}]]})]
      (is (utils/ds-seq? result))
      (is (= 3 (ds/row-count (first result))))
      (is (= 3 (ds/row-count (second result))))
      (is (= 4 (ds/column-count (first result))))
      (is (= [:id :name :addresses :street]
             (ds/column-names (first result))))
      (is (= ["Main St." "NorthG St." "Elm St."]
             (-> result first (ds/column :street) vec)))
      (is (= [nil "NorthG St." "Elm St."]
             (-> result second (ds/column :street) vec)))

      (io/delete-file "tmp/slicer-flattening-arrow-test.arrow")))

  (testing "folding a sequence by :street"
    (let [result (sut/prep-dataset
                  {:sequence [{:id 1 :name "John" :street "Main St."}
                              {:id 2 :name "Jane" :street "NorthG St."}
                              {:id 3 :name "James" :street "Elm St."}
                              {:id 4 :name "Jacob" :street "Elm St."}
                              {:id 5 :name "Jason" :street "Main St."}]
                   :apply    [[:fold
                               {:by      :street
                                :rollup  true
                                :columns {:id :distinct :name :distinct}}]]})]
      (is (= 3 (ds/row-count result)))
      (is (= #{{:street "Main St." :id [1 5] :name ["John" "Jason"]}
               {:street "NorthG St." :id 2 :name "Jane"}
               {:street "Elm St." :id [3 4] :name ["James" "Jacob"]}}
             (set (ds/rows result)))))

    (let [data-seq [[{:id 1 :name "John" :street "Main St."}
                     {:id 2 :name "Jane" :street "NorthG St."}
                     {:id 3 :name "James" :street "Elm St."}]
                    [{:id 4 :name "Jacob" :street "Elm St."}
                     {:id 5 :name "Jason" :street "Main St."}]]
          sequence (data->dataset-seq "tmp/slicer-folding-arrow-test.arrow" data-seq)
          result   (sut/prep-dataset
                    {:sequence sequence
                     :apply    [[:fold
                                 {:by      :street
                                  :columns {:id :distinct :name :distinct}
                                  :rollup  true}]]})]
      (is (= 3 (ds/row-count result)))
      (is (= #{{:street "Main St." :id [1 5] :name ["John" "Jason"]}
               {:street "NorthG St." :id 2 :name "Jane"}
               {:street "Elm St." :id [3 4] :name ["James" "Jacob"]}}
             (set (ds/rows result))))

      (io/delete-file "tmp/slicer-folding-arrow-test.arrow")))

  (testing "grouping a sequence by :city"
    (let [result (sut/prep-dataset
                  {:sequence [{:id 1 :name "John" :city "Springfield"}
                              {:id 3 :name "Jack" :city "Springfield"}
                              {:id 2 :name "Jane" :city "Lakeside"}
                              {:id 4 :name "Jill" :city "Lakeside"}
                              {:id 5 :name "Joe" :city "Lakeside"}
                              {:id 3 :name "Jack" :city "Springfield"}
                              {:id 5 :name "Joe" :city "Lakeside"}]
                   :apply    [[:group
                               {:by          :city
                                :join-groups false}]]})]
      (is (= ["Springfield" "Lakeside"] (keys result)))
      (is (every? ds/dataset? (vals result)))
      (is (= 3 (ds/row-count (get result "Springfield"))))
      (is (= 4 (ds/row-count (get result "Lakeside")))))

    (let [result (sut/prep-dataset
                  {:sequence [{:id 1 :name "John" :city "Springfield"}
                              {:id 3 :name "Jack" :city "Springfield"}
                              {:id 2 :name "Jane" :city "Lakeside"}
                              {:id 4 :name "Jill" :city "Lakeside"}
                              {:id 5 :name "Joe" :city "Lakeside"}
                              {:id 3 :name "Jack" :city "Springfield"}
                              {:id 5 :name "Joe" :city "Lakeside"}]
                   :apply    [[:group {:by :city}]]})]
      (is (ds/dataset? result))
      (is (= 7 (ds/row-count result)))
      (is (= [:id :name :city :_group_by_key] (ds/column-names result))))

    (let [data-seq [[{:id 1 :name "John" :city "Springfield"}
                     {:id 3 :name "Jack" :city "Springfield"}
                     {:id 2 :name "Jane" :city "Lakeside"}
                     {:id 4 :name "Jill" :city "Lakeside"}]
                    [{:id 5 :name "Joe" :city "Lakeside"}
                     {:id 3 :name "Jack" :city "Springfield"}
                     {:id 5 :name "Joe" :city "Lakeside"}]]
          sequence (data->dataset-seq "tmp/slicer-grouping-arrow-test.arrow" data-seq)
          result   (sut/prep-dataset
                    {:sequence sequence
                     :apply    [[:group
                                 {:by          :city
                                  :join-groups false}]]})
          joined   (sut/prep-dataset
                    {:sequence sequence
                     :apply    [[:group {:by :city}]]})]
      (is (= ["Springfield" "Lakeside"] (keys result)))
      (is (every? ds/dataset? (vals result)))
      (is (= 3 (ds/row-count (get result "Springfield"))))
      (is (= 4 (ds/row-count (get result "Lakeside"))))
      (is (ds/dataset? joined))
      (is (= 7 (ds/row-count joined)))
      (is (= [:id :name :city :_group_by_key] (ds/column-names joined)))

      (io/delete-file "tmp/slicer-grouping-arrow-test.arrow")))

  (testing "joining a sequence with another sequence"
    (let [result (sut/prep-dataset
                  {:sequence [{:id 1 :name "John"}
                              {:id 2 :name "Jane"}
                              {:id 3 :name "Jack"}]
                   :apply    [[:join
                               {:with   [{:user {:id 1} :city "Springfield"}
                                         {:user {:id 2} :city "Lakeside"}
                                         {:user {:id 3} :city "Springfield"}]
                                :source :id
                                :target [:user :id]}]]})]
      (is (= [:id :name :user :city]
             (ds/column-names result)))
      (is (= 3 (ds/row-count result))))

    (let [result (sut/prep-dataset
                  {:sequence [{:id 1 :name "John"}
                              {:id 2 :name "Jane"}]
                   :apply    [[:join
                               {:with   [{:user {:id 1} :city "Springfield"}
                                         {:user {:id 2} :city "Lakeside"}
                                         {:user {:id 3} :city "Springfield"}]
                                :source :id
                                :target [:user :id]}]]})]
      (is (= [:id :name :user :city]
             (ds/column-names result)))
      (is (= 2 (ds/row-count result))
          "joining works as a left join"))

    (let [data-seq [[{:id 1 :name "John"}
                     {:id 2 :name "Jane"}]
                    [{:id 3 :name "Jack"}
                     {:id 4 :name "Jill"}]]
          sequence (data->dataset-seq "tmp/slicer-joining-arrow-test.arrow" data-seq)
          result   (sut/prep-dataset
                    {:sequence sequence
                     :apply    [[:join
                                 {:with   [{:user {:id 1} :city "Springfield"}
                                           {:user {:id 2} :city "Lakeside"}
                                           {:user {:id 3} :city "Springfield"}]
                                  :source :id
                                  :target [:user :id]}]]})]
      (is (= [{:id 1 :name "John" :user {:id 1} :city "Springfield"}
              {:id 2 :name "Jane" :user {:id 2} :city "Lakeside"}
              {:id 3 :name "Jack" :user {:id 3} :city "Springfield"}
              {:id 4 :name "Jill"}]
             (mapcat ds/rows result)))
      (is (= [:id :name :user :city]
             (ds/column-names (first result))))
      (is (= 4 (reduce + (map ds/row-count result))))

      (io/delete-file "tmp/slicer-joining-arrow-test.arrow")))

  (testing "mapping over a sequence"
    (let [result (sut/prep-dataset
                  {:sequence [{:id 1 :name "John"}
                              {:id 2 :name "Jane"}
                              {:id 3 :name "Jack"}]
                   :apply    [[:map
                               {:with (fn [{:keys [id]}]
                                        {:id-squared (* id id)})}]]})]
      (is (= [:id :name :id-squared]
             (ds/column-names result)))
      (is (= 3 (ds/row-count result)))
      (is (= [1 4 9]
             (-> result (ds/column :id-squared) vec))))

    (let [data-seq [[{:id 1 :name "John"}
                     {:id 2 :name "Jane"}]
                    [{:id 3 :name "Jack"}
                     {:id 4 :name "Jill"}]]
          sequence (data->dataset-seq "tmp/slicer-mapping-arrow-test.arrow" data-seq)
          result   (sut/prep-dataset
                    {:sequence sequence
                     :apply    [[:map
                                 {:with (fn [{:keys [id]}]
                                          {:id-squared (* id id)})}]]})]
      (is (= 2 (ds/row-count (first result))))
      (is (= 2 (ds/row-count (second result))))
      (is (= [:id :name :id-squared]
             (ds/column-names (first result)))
          "first dataset")
      (is (= [:id :name :id-squared]
             (ds/column-names (second result))))
      (is (= [1 4]
             (-> result first (ds/column :id-squared) vec))
          "first dataset")
      (is (= [9 16]
             (-> result second (ds/column :id-squared) vec)))
      (io/delete-file "tmp/slicer-mapping-arrow-test.arrow")))

  (testing "filtering a sequence"
    (let [result (sut/prep-dataset
                  {:sequence [{:id 1 :name "John" :city "Springfield"}
                              {:id 2 :name "Jane" :city "Lakeside"}
                              {:id 3 :name "Jack" :city "Springfield"}
                              {:id 4 :name "Jill" :city "Lakeside"}
                              {:id 5 :name "Joe" :city "Lakeside"}]
                   :apply    [[:filter
                               {:by        :city
                                :predicate (fn [city]
                                             (= city "Lakeside"))}]]})]
      (is (= 3 (ds/row-count result)))
      (is (= [:id :name :city]
             (ds/column-names result)))
      (is (= ["Jane" "Jill" "Joe"]
             (-> result (ds/column :name) vec))))

    (let [data-seq [[{:id 1 :name "John" :city "Springfield"}
                     {:id 2 :name "Jane" :city "Lakeside"}
                     {:id 3 :name "Jack" :city "Springfield"}]
                    [{:id 4 :name "Jill" :city "Lakeside"}
                     {:id 5 :name "Joe" :city "Lakeside"}]]
          sequence (data->dataset-seq "tmp/slicer-filtering-arrow-test.arrow" data-seq)
          result   (sut/prep-dataset
                    {:sequence sequence
                     :apply    [[:filter
                                 {:by        :city
                                  :predicate (fn [city]
                                               (= city "Lakeside"))}]]})]
      (is (= 1 (ds/row-count (first result))))
      (is (= 2 (ds/row-count (second result))))
      (is (= [:id :name :city]
             (ds/column-names (first result)))
          "first dataset")
      (is (= [:id :name :city]
             (ds/column-names (second result))))
      (is (= ["Jane"]
             (-> result first (ds/column :name) vec)))
      (is (= ["Jill" "Joe"]
             (-> result second (ds/column :name) vec)))
      (io/delete-file "tmp/slicer-filtering-arrow-test.arrow")))

  (testing "ordering a sequence"
    (let [result (sut/prep-dataset
                  {:sequence [{:id 1 :name "John" :city "Springfield"}
                              {:id 2 :name "Jane" :city "Lakeside"}
                              {:id 3 :name "Jack" :city "Roanoke"}
                              {:id 4 :name "Jill" :city "Iberia"}
                              {:id 5 :name "Joe" :city "Istanbul"}
                              {:id 6 :name "Jim" :city "Athens"}
                              {:id 7 :name "Jill" :city "Florence"}]
                   :apply    [[:order {:by :city :comp compare}]]})]
      (is (= 7 (ds/row-count result)))
      (is (= [:id :name :city]
             (ds/column-names result)))
      (is (= ["Athens" "Florence" "Iberia" "Istanbul" "Lakeside" "Roanoke" "Springfield"]
             (-> result (ds/column :city) vec))))

    (let [data-seq [[{:id 1 :name "John" :city "Springfield"}
                     {:id 2 :name "Jane" :city "Lakeside"}
                     {:id 3 :name "Jack" :city "Roanoke"}
                     {:id 4 :name "Jill" :city "Iberia"}
                     {:id 5 :name "Joe" :city "Istanbul"}
                     {:id 6 :name "Jim" :city "Athens"}
                     {:id 7 :name "Jill" :city "Florence"}]
                    [{:id 8 :name "Jill" :city "Florence"}
                     {:id 9 :name "Jill" :city "Florence"}
                     {:id 10 :name "Jill" :city "Florence"}]]
          sequence (data->dataset-seq "tmp/slicer-ordering-arrow-test.arrow" data-seq)
          result   (sut/prep-dataset
                    {:sequence sequence
                     :apply    [[:order {:by :city :comp compare}]]})]
      (is (= 10 (ds/row-count result)))
      (is (= [:id :name :city]
             (ds/column-names result)))
      (is (= ["Athens" "Florence" "Florence" "Florence" "Florence"
              "Iberia" "Istanbul" "Lakeside" "Roanoke" "Springfield"]
             (-> result (ds/column :city) vec)))
      (io/delete-file "tmp/slicer-ordering-arrow-test.arrow")))

  (testing "select from sequence"
    (let [result (sut/prep-dataset
                  {:sequence [{:id 1 :name "John" :city "Springfield"}
                              {:id 2 :name "Jane" :city "Lakeside"}
                              {:id 3 :name "Jack" :city "Roanoke"}
                              {:id 4 :name "Jill" :city "Iberia"}
                              {:id 5 :name "Joe" :city "Istanbul"}
                              {:id 6 :name "Jim" :city "Athens"}
                              {:id 7 :name "Jill" :city "Florence"}]
                   :apply    [[:select
                               {:columns [:id :city]
                                :rows    [2 3 6]}]]})]
      (is (= 3 (ds/row-count result)))
      (is (= [:id :city]
             (ds/column-names result)))
      (is (= [{:id 3 :city "Roanoke"}
              {:id 4 :city "Iberia"}
              {:id 7 :city "Florence"}]
             (ds/rows result))))

    (let [data-seq [[{:id 1 :name "John" :city "Springfield"}
                     {:id 2 :name "Jane" :city "Lakeside"}
                     {:id 3 :name "Jack" :city "Roanoke"}
                     {:id 4 :name "Jill" :city "Iberia"}
                     {:id 5 :name "Joe" :city "Istanbul"}
                     {:id 6 :name "Jim" :city "Athens"}
                     {:id 7 :name "Jill" :city "Florence"}]
                    [{:id 8 :name "Jill" :city "Florence"}
                     {:id 9 :name "Jill" :city "Florence"}
                     {:id 10 :name "Jill" :city "Florence"}]]
          sequence (data->dataset-seq "tmp/slicer-selecting-arrow-test.arrow" data-seq)
          result   (sut/prep-dataset
                    {:sequence sequence
                     :apply    [[:select
                                 {:columns [:id :city]
                                  :rows    [1 2]}]]})]
      (is (= [2 0] (mapv ds/row-count result)))
      (is (= [:id :city]
             (ds/column-names (first result))))
      (is (= [{:id 2 :city "Lakeside"}
              {:id 3 :city "Roanoke"}]
             (->> (ds/rows (first result))
                  (map #(update % :city str))))
          "positions count across the whole input")
      (io/delete-file "tmp/slicer-selecting-arrow-test.arrow")))

  (testing "multiple transformations"
    (let [result    (sut/prep-dataset
                     {:sequence [{:id        1
                                  :name      "John"
                                  :addresses [{:street "Main St." :city "Springfield"}
                                              {:street "NorthG St." :city "Springfield"}]}
                                 {:id 2 :name "Jane" :addresses [{:street "Elm St." :city "Springfield"}]}
                                 {:id 3 :name "Joshua" :addresses [{:street "NorthG St." :city "Springfield"}]}]
                      :apply    [[:flatten {:by {:address [:addresses [:$/cat :street]]}}]
                                 [:join
                                  {:with   [{:user {:id 1} :phone 1234567}
                                            {:user {:id 2} :phone 7654321}
                                            {:user {:id 3} :phone 4561237}]
                                   :source :id
                                   :target [:user :id]}]
                                 [:group
                                  {:by          :address
                                   :join-groups false}]]})
          main-st   (get result "Main St.")
          northg-st (get result "NorthG St.")]
      (is (= ["Main St." "NorthG St." "Elm St."]
             (keys result)))
      (is (every? ds/dataset? (vals result)))
      (is (= [:id :name :addresses :address :user :phone]
             (ds/column-names main-st)))
      (is (= 1 (ds/row-count main-st)))
      (is (= 2 (ds/row-count northg-st))))

    (let [data-seq       [[{:id 1 :name "John" :addresses ["Main St." "NorthG St."]}
                           {:id 2 :name "Jane" :addresses ["Elm St."]}
                           {:id 3 :name "Joshua" :addresses ["NorthG St."]}]
                          [{:id 4 :name "Jack" :addresses ["Springfield St."]}
                           {:id 5 :name "Jill" :addresses ["Springfield St." "NorthG St."]}]]
          sequence       (data->dataset-seq "tmp/slicer-multi-arrow-test.arrow" data-seq)
          result         (sut/prep-dataset
                          {:sequence sequence
                           :apply    [[:flatten {:by {:street [:addresses]}}]
                                      [:join
                                       {:with   [{:user {:id 1} :phone 1234567}
                                                 {:user {:id 2} :phone 7654321}
                                                 {:user {:id 3} :phone 4561237}
                                                 {:user {:id 5} :phone 7654321}]
                                        :source :id
                                        :target [:user :id]}]
                                      [:group
                                       {:by          :street
                                        :join-groups false}]]})
          main-st        (get result "Main St.")
          northg-st      (get result "NorthG St.")
          elm-st         (get result "Elm St.")
          springfield-st (get result "Springfield St.")]
      (is (= ["Main St." "NorthG St." "Elm St." "Springfield St."]
             (keys result)))
      (is (every? ds/dataset? (vals result)))
      (is (= [:id :name :addresses :street :user :phone]
             (ds/column-names main-st)))
      (is (= 1 (ds/row-count main-st)))
      (is (= 3 (ds/row-count northg-st)))
      (is (= 1 (ds/row-count elm-st)))
      (is (= 2 (ds/row-count springfield-st)))

      (io/delete-file "tmp/slicer-multi-arrow-test.arrow"))))


(deftest slicer-data-seq-test
  (let [data-seq [[{:a 1 :b 2 :c "text"} {:a 3 :b 2 :c "text"} {:a 5 :b 6 :c "text"}]
                  [{:a 7 :b 8 :c "text"} {:a 9 :b 2 :c "text"} {:a 11 :b 2 :c "text"}]
                  [{:a 13 :b 6 :c "text"} {:a 15 :b 6 :c "text"} {:a 17 :b 2 :c "text"}
                   {:a 19 :b 2 :c "last item"}]]
        sequence (data->dataset-seq "tmp/slicer-arrow-test.arrow" data-seq)
        result   (sut/prep-dataset
                  {:sequence sequence
                   :apply    [[:fold {:by :b :columns {:a :distinct :c :distinct}}]
                              [:map
                               {:with (fn [{:keys [a]}]
                                        {:a-count (count a)})}]]})]
    (is (ds/dataset? result))
    (is (= 3 (ds/row-count result)))
    (is (= #{2 6 8} (-> result (ds/column :b) set)))
    (is (= #{6 3 1} (-> result (ds/column :a-count) set)))

    (io/delete-file "tmp/slicer-arrow-test.arrow")))


(def test-events-data
  [{:id        "9a624d46-8cca-43bf-a58a-f8f21a2f98d8"
    :type      "Concert"
    :score     100
    :name      "Alice Cooper at Grand Casino Hinckley Events & Convention Center"
    :life-span {:begin "2017-06-08" :end "2017-06-08"}
    :time      "20:00:00"
    :relations [{:type "support act" :type-id "492a850e-97eb-306a-a85e-4b6d98527796" :direction "backward" :artist {:id "bd6b6464-0cf5-48d9-8b7f-52d88d4e87f0" :name "Chris Hawkey" :sort-name "Chris Hawkey"}}
                {:type      "main performer"
                 :type-id   "936c7c95-3156-3889-a062-8a0cd57f8946"
                 :direction "backward"
                 :artist    {:id             "ee58c59f-8e7f-4430-b8ca-236c4d3745ae"
                             :name           "Alice Cooper"
                             :sort-name      "Cooper, Alice"
                             :disambiguation "the musician born Vincent Damon Furnier, changed his name legally to Alice Cooper in 1974"}}
                {:type "held at" :type-id "e2c6f697-07dc-38b1-be0b-83d740165532" :direction "backward" :place {:id "8cfeea3a-132e-47f0-aaf5-d7f908f02f86" :name "Grand Casino Hinckley Amphitheater"}}]}
   {:id        "a824bfa5-ed32-4b2a-82c4-8c9045d311b1"
    :type      "Concert"
    :score     100
    :name      "Lost In The Manor - Old Queen's Head, Angel, London"
    :life-span {:begin "2016-09-18" :end "2016-09-18"}
    :time      "18:30:00"
    :relations [{:type "held in" :type-id "542f8484-8bc7-3ce5-a022-747850b2b928" :direction "backward" :area {:id "f03d09b3-39dc-4083-afd6-159e3f0d462f" :name "London"}}]}
   {:id        "5e98db6f-6132-4190-881c-acdf2ea94b59"
    :type      "Concert"
    :score     100
    :name      "Queensrÿche at 日本青年館"
    :life-span {:begin "1984-08-03" :end "1984-08-03"}
    :relations [{:type "main performer" :type-id "936c7c95-3156-3889-a062-8a0cd57f8946" :direction "backward" :artist {:id "deeea939-7f89-4762-b09f-79269cd70d3b" :name "Queensrÿche" :sort-name "Queensrÿche"}}
                {:type "held at" :type-id "e2c6f697-07dc-38b1-be0b-83d740165532" :direction "backward" :place {:id "4f21f35e-6d44-493a-93a2-94f1ac712c14" :name "日本青年館"}}]}
   {:id             "a91fac23-3d87-4bdb-a89e-abcccea8c200"
    :type           "Concert"
    :score          100
    :name           "1971‐11‐12: Student Prince, Asbury Park, NJ, USA"
    :disambiguation "The Bruce Springsteen Band"
    :life-span      {:begin "1971-11-12" :end "1971-11-13"}
    :time           "21:30:00"
    :relations      [{:type      "main performer"
                      :type-id   "936c7c95-3156-3889-a062-8a0cd57f8946"
                      :direction "backward"
                      :artist    {:id "70248960-cb53-4ea4-943a-edb18f7d336f" :name "Bruce Springsteen" :sort-name "Springsteen, Bruce"}}
                     {:type      "main performer"
                      :type-id   "936c7c95-3156-3889-a062-8a0cd57f8946"
                      :direction "backward"
                      :artist    {:id "1607e961-c4a7-4602-ac22-d0d87833eee3" :name "The Bruce Springsteen Band" :sort-name "Bruce Springsteen Band, The"}}
                     {:type "held at" :type-id "e2c6f697-07dc-38b1-be0b-83d740165532" :direction "backward" :place {:id "7c0e5bb2-9a14-4732-a87e-796c1acba1c6" :name "Student Prince"}}]}
   {:id             "be5782a4-1bfe-4d03-8fd1-39e54b77bb80"
    :type           "Concert"
    :score          100
    :name           "1971‐11‐21: Student Prince, Asbury Park, NJ, USA"
    :disambiguation "The Bruce Springsteen Band"
    :life-span      {:begin "1971-11-21" :end "1971-11-22"}
    :time           "21:30:00"
    :relations      [{:type      "main performer"
                      :type-id   "936c7c95-3156-3889-a062-8a0cd57f8946"
                      :direction "backward"
                      :artist    {:id "70248960-cb53-4ea4-943a-edb18f7d336f" :name "Bruce Springsteen" :sort-name "Springsteen, Bruce"}}
                     {:type      "main performer"
                      :type-id   "936c7c95-3156-3889-a062-8a0cd57f8946"
                      :direction "backward"
                      :artist    {:id "1607e961-c4a7-4602-ac22-d0d87833eee3" :name "The Bruce Springsteen Band" :sort-name "Bruce Springsteen Band, The"}}
                     {:type "held at" :type-id "e2c6f697-07dc-38b1-be0b-83d740165532" :direction "backward" :place {:id "7c0e5bb2-9a14-4732-a87e-796c1acba1c6" :name "Student Prince"}}]}
   {:id             "69f7153a-2fff-425a-9b00-e02f14b54f2b"
    :type           "Concert"
    :score          100
    :name           "1971‐11‐23: New Plaza Theater, Linden, NJ, USA"
    :disambiguation "jam session"
    :life-span      {:begin "1971-11-23" :end "1971-11-23"}
    :relations      [{:type      "main performer"
                      :type-id   "936c7c95-3156-3889-a062-8a0cd57f8946"
                      :direction "backward"
                      :artist    {:id "23ab1c9b-5295-404d-9143-80e06b93341e" :name "Psychotic Blues Band" :sort-name "Band, Psychotic Blues" :disambiguation "New Jersey"}}
                     {:type      "main performer"
                      :type-id   "936c7c95-3156-3889-a062-8a0cd57f8946"
                      :direction "backward"
                      :artist    {:id "051f7534-cad4-4f7f-a5ef-7403b1fcee02" :name "Tumbleweed" :sort-name "Tumbleweed" :disambiguation "New Jersey"}}
                     {:type "main performer" :type-id "936c7c95-3156-3889-a062-8a0cd57f8946" :direction "backward" :artist {:id "5ba1e8d6-7c62-477e-bf01-10ef3048eb68" :name "Pat Karwin" :sort-name "Karwin, Pat"}}
                     {:type      "main performer"
                      :type-id   "936c7c95-3156-3889-a062-8a0cd57f8946"
                      :direction "backward"
                      :artist    {:id "4cda092b-95fb-45fc-ae29-5830c82bf036" :name "Taylors Mills Road" :sort-name "Road, Taylors Mills"}}
                     {:type      "main performer"
                      :type-id   "936c7c95-3156-3889-a062-8a0cd57f8946"
                      :direction "backward"
                      :artist    {:id "41a8f637-21f3-408c-a1d8-972bea1523e2" :name "The Rich Baron Band" :sort-name "Rich Baron Band, The"}}
                     {:type      "guest performer"
                      :type-id   "292df906-98a6-307e-86e8-df01a579a321"
                      :direction "backward"
                      :artist    {:id "70248960-cb53-4ea4-943a-edb18f7d336f" :name "Bruce Springsteen" :sort-name "Springsteen, Bruce"}}
                     {:type "held at" :type-id "e2c6f697-07dc-38b1-be0b-83d740165532" :direction "backward" :place {:id "cfe59d21-9ede-45ef-b6e4-21b6fa3e433b" :name "New Plaza Theater"}}]}
   {:id             "c7c94544-5693-4569-8927-53f03b7c1be3"
    :type           "Concert"
    :score          100
    :name           "1971‐11‐28: Student Prince, Asbury Park, NJ, USA"
    :disambiguation "The Bruce Springsteen Band"
    :life-span      {:begin "1971-11-28" :end "1971-11-29"}
    :time           "21:30:00"
    :relations      [{:type      "main performer"
                      :type-id   "936c7c95-3156-3889-a062-8a0cd57f8946"
                      :direction "backward"
                      :artist    {:id "70248960-cb53-4ea4-943a-edb18f7d336f" :name "Bruce Springsteen" :sort-name "Springsteen, Bruce"}}
                     {:type      "main performer"
                      :type-id   "936c7c95-3156-3889-a062-8a0cd57f8946"
                      :direction "backward"
                      :artist    {:id "1607e961-c4a7-4602-ac22-d0d87833eee3" :name "The Bruce Springsteen Band" :sort-name "Bruce Springsteen Band, The"}}
                     {:type "held at" :type-id "e2c6f697-07dc-38b1-be0b-83d740165532" :direction "backward" :place {:id "7c0e5bb2-9a14-4732-a87e-796c1acba1c6" :name "Student Prince"}}]}
   {:id        "807f3f14-f3b0-41ff-959a-82bfae11b3a9"
    :type      "Concert"
    :score     100
    :name      "Mats/Morgan at L'Austrasique"
    :life-span {:begin "2005-05-11" :end "2005-05-11"}
    :relations [{:type "support act" :type-id "492a850e-97eb-306a-a85e-4b6d98527796" :direction "backward" :artist {:id "bc4e41d2-da66-415b-a57f-8f76dbed1729" :name "Jacques Tellitocci" :sort-name "Tellitocci, Jacques"}}
                {:type "main performer" :type-id "936c7c95-3156-3889-a062-8a0cd57f8946" :direction "backward" :artist {:id "90b0a86c-b692-478b-8eff-457121c0b870" :name "Mats/Morgan Band" :sort-name "Mats/Morgan Band"}}
                {:type "held at" :type-id "e2c6f697-07dc-38b1-be0b-83d740165532" :direction "backward" :place {:id "5dc331d4-efdb-4968-b18b-4b824a56bb2c" :name "L'Austrasique"}}]}
   {:id             "10fbfb6e-a6e0-4390-9d70-35e3e14c2020"
    :type           "Concert"
    :score          100
    :name           "1972‐02‐05: The Back Door, Richmond, VA, USA"
    :disambiguation "The Bruce Springsteen Band"
    :life-span      {:begin "1972-02-05" :end "1972-02-05"}
    :relations      [{:type      "main performer"
                      :type-id   "936c7c95-3156-3889-a062-8a0cd57f8946"
                      :direction "backward"
                      :artist    {:id "70248960-cb53-4ea4-943a-edb18f7d336f" :name "Bruce Springsteen" :sort-name "Springsteen, Bruce"}}
                     {:type      "main performer"
                      :type-id   "936c7c95-3156-3889-a062-8a0cd57f8946"
                      :direction "backward"
                      :artist    {:id "1607e961-c4a7-4602-ac22-d0d87833eee3" :name "The Bruce Springsteen Band" :sort-name "Bruce Springsteen Band, The"}}
                     {:type "held at" :type-id "e2c6f697-07dc-38b1-be0b-83d740165532" :direction "backward" :place {:id "6232a780-e557-4aa3-b5a2-c76bf572433f" :name "The Back Door"}}]}
   {:id             "b1f81805-88ef-48e1-9f9d-19684e702b4a"
    :type           "Concert"
    :score          100
    :name           "A Head Full of Dreams Tour: La Plata"
    :disambiguation "night 1"
    :life-span      {:begin "2016-03-31" :end "2016-03-31"}
    :relations      [{:type "support act" :type-id "492a850e-97eb-306a-a85e-4b6d98527796" :direction "backward" :artist {:id "680466d6-f05b-44f6-858d-625d1b5087f6" :name "Lianne La Havas" :sort-name "La Havas, Lianne"}}
                     {:type "main performer" :type-id "936c7c95-3156-3889-a062-8a0cd57f8946" :direction "backward" :artist {:id "cc197bad-dc9c-440d-a5b5-d52ba2e14234" :name "Coldplay" :sort-name "Coldplay"}}
                     {:type "held at" :type-id "e2c6f697-07dc-38b1-be0b-83d740165532" :direction "backward" :place {:id "6cec7a8f-12ca-4754-b861-fd6293110506" :name "Estadio Ciudad de La Plata"}}]}])


(deftest slicer-pipeline-test
  (testing "expand events on artist"
    (let [pipeline-spec {:name  :city-events-with-artists
                         :tasks [{:name       :events-with-artists
                                  :keep-state false
                                  :actions    [{:type      :slicer
                                                :name      :city-events-list
                                                :selectors {'events [:config :area-events]}
                                                :params    {:sequence 'events
                                                            :apply    [[:flatten
                                                                        {:by {:artist [:relations
                                                                                       [:$/cat [:$/cond [:not-nil? :artist]]
                                                                                        :artist]]}}]]}}]}]}
          pipeline      (run-durable-pipeline pipeline-spec
                                              {:area-events test-events-data})]
      (let [events-with-artists (:events-with-artists pipeline)]
        (is (= (map :id test-events-data)
               (distinct (ds/column events-with-artists :id)))
            "all events are present")

        (is (some? (ds/column events-with-artists :artist))
            "dataset has artist column")

        (is (= 22 (ds/row-count events-with-artists))
            "all artists are present")))))


(deftest fold-columns-test
  (let [prs           [{:user-id 1 :title "PR 1" :date "2025-02-19"}
                       {:user-id 1 :title "PR 2" :date "2025-02-19"}
                       {:user-id 2 :title "PR 3" :date "2025-02-20"}
                       {:user-id 2 :title "PR 4" :date "2025-02-21"}
                       {:user-id 3 :title "PR 5" :date "2025-02-01"}
                       {:user-id 3 :title "PR 6" :date "2025-02-01"}
                       {:user-id 3 :title "PR 7" :date "2025-02-02"}]
        pipeline-spec {:name  :columns-test
                       :tasks [{:name       :prs-count-by-member
                                :keep-state true
                                :actions    [{:name   :prs-by-member
                                              :type   :slicer
                                              :params {:sequence prs
                                                       :apply    [[:fold
                                                                   {:by      :user-id
                                                                    :columns {:title     :distinct
                                                                              :date      :values
                                                                              :prs-count :row-count}}]]}}]}]}
        pipeline      (run-durable-pipeline pipeline-spec {})]
    (let [prs-by-member (:prs-count-by-member pipeline)]
      (is (= 3 (ds/row-count prs-by-member)))
      (is (= #{1 2 3}
             (-> prs-by-member (ds/column :user-id) set)))
      (is (= #{2 3}
             (-> prs-by-member (ds/column :prs-count) set)))
      (is (= [#{"PR 1" "PR 2"} #{"PR 3" "PR 4"} #{"PR 5" "PR 6" "PR 7"}]
             (map set (-> prs-by-member (ds/column :title)))))
      (is (= [["2025-02-19" "2025-02-19"]
              ["2025-02-20" "2025-02-21"]
              ["2025-02-01" "2025-02-01" "2025-02-02"]]
             (-> prs-by-member (ds/column :date)))))))


(deftest fold-multiple-columns-test
  (let
    [pulls [{:id 1 :user-id 1 :closed_at "2025-02-19"}
            {:id 2 :user-id 1 :closed_at "2025-01-19"}
            {:id 3 :user-id 2 :closed_at "2025-02-20"}
            {:id 4 :user-id 2 :closed_at "2025-02-21"}
            {:id 5 :user-id 3 :closed_at "2025-01-01"}
            {:id 6 :user-id 3 :closed_at "2025-02-01"}
            {:id 7 :user-id 3 :closed_at "2025-02-02"}]
     pipeline-spec
     {:name :multiple-columns-test
      :deps {:imports '[java.time.LocalDate java.time.format.DateTimeFormatter]}
      :tasks
      [{:name :monthly-prs-by-member
        :keep-state true
        :actions
        [{:name :prs-by-member
          :type :slicer
          :params
          {:sequence pulls
           :apply
           [[:map
             {:with
              '(fn
                [{:keys [^String closed_at]}]
                (let
                 [formatter (DateTimeFormatter/ofPattern "yyyy-MM-dd")
                  dt ^LocalDate (LocalDate/parse closed_at formatter)]
                 {:year-month (str (.getYear dt) "-" (.getMonthValue dt))}))}]
            [:fold
             {:by      [:user-id :year-month]
              :columns {:pulls-count [:count-distinct :id]}}]
            [:select {:columns [:user-id :pulls-count :year-month]}]]}}]}]}
     pipeline (run-durable-pipeline pipeline-spec {})]
    (is (= 5 (ds/row-count (:monthly-prs-by-member pipeline))))
    (is (= #{{:user-id 2 :pulls-count 2 :year-month "2025-2"}
             {:user-id 1 :pulls-count 1 :year-month "2025-1"}
             {:user-id 1 :pulls-count 1 :year-month "2025-2"}
             {:user-id 3 :pulls-count 1 :year-month "2025-1"}
             {:user-id 3 :pulls-count 2 :year-month "2025-2"}}
           (-> (:monthly-prs-by-member pipeline) (ds/rows) set)))))


(deftest mapped-columns-retain-only-untouched-types
  (let [schema (schema/normalize {:version 1 :fields [{:key :id :name "id" :type :int32} {:key :label :name "label" :type :string}]})
        data   (ds/->dataset {:id [1 2] :label [nil nil]} {:parser-fn {:id :int32 :label :string}})
        empty  (ds/select-rows data [])
        steps  [[:map {:with (fn [{:keys [id]}] {:total (* 3 id)})}]
                [:select {:columns [:total :label :id]}]]]
    (doseq [input [(with-meta [empty data] (assoc (stream/declared-meta schema) :ds-seq true))
                   (mapv #(vary-meta % assoc :collet.schema/schema schema) [empty data])
                   (vary-meta data assoc :collet.schema/schema schema)]]
      (let [result (sut/prep-dataset {:sequence input :apply steps})]
        (stream/with-cursor [cur result]
          (let [{:keys [columns batches]} (collet.arrow/batch-input cur)]
            (is (= [[:total :int64] [:label :string] [:id :int32]] (mapv (juxt :key :type) (:fields columns))))
            (is (= [3 6] (mapcat :total batches)))))))))


(deftest mapped-schema-lookahead-does-not-prefetch-a-chunk-of-batches
  (let [seen   (atom 0)
        input  (stream/view (fn []
                              (iteration (fn [id] (when (< id 420) id))
                                         :initk 0
                                         :kf inc
                                         :vf #(ds/->dataset {:id [%]})))
                            (stream/declared-meta {:version 1 :fields [{:key :id :name "id" :type :int64}]}))
        mapped (sut/do-map-with input {:with (fn [{:keys [id]}] (swap! seen inc) {:total (* 3 id)})})]
    (stream/with-cursor [cur mapped]
      (let [{:keys [batches]} (collet.arrow/batch-input cur)]
        ;; Two hundred sampled rows and at most one pending row.
        (is (<= @seen 201))
        (is (= (map #(* 3 %) (range 420)) (mapcat :total batches)))))
    (is (= 420 @seen))))


(defn- staged-join [left right & [options]]
  (sut/prep-dataset {:sequence left
                     :apply    [[:join (merge {:with right :source :id :target :id} options)]]}))


(deftest flatten-preserves-deferred-source-columns
  (stream/with-resources
   (doseq [xs [[] ["x" "y"]]]
     (let [batch (ds/->dataset {:id [1] :tags [(tf/single-use-input xs)]})
           rows  (vec (stream/rows (sut/do-flatten [batch] {:by {:tag [:tags]}})))]
       (is (= (if (seq xs) xs [nil]) (mapv :tag rows)))
       (dotimes [_ 2]
         (is (= (repeat (max 1 (count xs)) xs) (mapv #(vec (:tags %)) rows))))))))


(deftest join-replays-deferred-key-and-value-columns
  (stream/with-resources
   (let [events (atom [])
         side   (fn [x]
                  (stream/view (tf/tracked-reader events
                                                  [(ds/->dataset {:id   [(tf/single-use-input [1 2])]
                                                                  :tags [(tf/single-use-input [x])]})])
                               {}))
         joined (staged-join (side "left") (side "right"))]
     (dotimes [_ 2]
       (is (= [[[1 2] ["left"] ["right"]]]
              (mapv (juxt :id :tags :right.tags) (stream/rows joined)))))
     (is (= [:open :read :close :open :read :close] @events)))))


(defn- join-source [events side location metadata batches]
  (stream/managed-view
   (fn []
     (swap! events conj [side :open])
     (with-meta (if (= location :batch)
                  (assoc batches 0 (vary-meta (first batches) merge metadata))
                  batches)
                (cond-> {:collet/close #(swap! events conj [side :close])}
                  (= location :reader) (merge metadata))))
   (if (= location :handle) metadata {})
   #(swap! events conj [side :dispose])))


(def ^:private staged-events [[:left :open] [:left :close] [:right :open] [:right :close]])


(deftest join-discovers-both-schemas-and-replays-only-the-stage
  (let [left-meta  (stream/schema-meta {}
                                       {:version 1
                                        :fields  [{:key :id :name "label" :type :int32}
                                                  {:key :label :name "original" :type :string}]})
        right-meta (stream/declared-meta {:version 1
                                          :fields  [{:key :id :name "external" :type :int32 :nullable? false}
                                                    {:key :label :name "value" :type :string :nullable? false}]})
        expected   [{:key :id :name "label" :type :int32}
                    {:key :label :name "original" :type :string}
                    {:key :right.id :name "right.id" :type :int32 :nullable? true}
                    {:key :right.label :name "right.label" :type :string :nullable? true}]]
    (doseq [[l r] [[:handle :handle] [:reader :batch] [:batch :reader]]]
      (stream/with-resources
       (let [events (atom [])
             left   (join-source events
                                 :left
                                 l
                                 left-meta
                                 [(ds/->dataset {:id [] :label []})
                                  (ds/->dataset {:id [2 1] :label ["B" "A"]})])
             right  (join-source events
                                 :right
                                 r
                                 right-meta
                                 [(ds/->dataset {:external [1] :value ["a"]})
                                  (ds/->dataset {:external [1] :value ["b"]})])
             output (staged-join left right)]
         (is (= staged-events @events))
         (is (= expected (:fields (schema/complete (stream/schema output)))))
         (is (not (stream/physical? output)))
         (dotimes [_ 2]
           (let [[batch] (vec output)]
             (is (= expected (:fields (stream/schema batch))))
             (is (not (stream/physical? batch)))
             (is (= (mapv :key expected) (ds/column-names batch)))
             (is (= [[2 "B" nil nil] [1 "A" 1 "a"] [1 "A" 1 "b"]] (vec (ds/rowvecs batch))))))
         (stream/close! output)
         (is (thrown-with-msg? Exception #"closed" (seq output)))
         (is (= staged-events @events)))))))


(deftest joined-empty-readers-and-partial-fields
  (let [metadata (stream/schema-meta {} {:version 1 :fields [{:key :id :name "id" :type :int32}]})
        data     (ds/->dataset {:id [1]})]
    (doseq [empty-side [:left :right]]
      (stream/with-resources
       (let [events (atom [])
             source #(join-source events % :reader metadata (if (= empty-side %) [] [data]))
             result (staged-join (source :left) (source :right))]
         (is (= staged-events @events))
         (is (= [:id :right.id] (mapv :key (:fields (schema/complete (stream/schema result))))))
         (is (= (if (= empty-side :left) [] [[1 nil]]) (vec (mapcat ds/rowvecs result)))))))
    (stream/with-resources
     (let [result (staged-join (with-meta [data] metadata)
                               [data (ds/->dataset {:id [1] :extra ["late"]})])]
       (is (nil? (schema/complete (stream/schema result))))
       (is (= [{:key :id :name "id" :type :int32} {:key :right.id} {:key :extra}]
              (:fields (stream/schema result))))
       (is (= [[1 1 nil] [1 1 "late"]] (vec (mapcat ds/rowvecs result))))))))


(deftest joined-names-and-types-remain-unambiguous
  (stream/with-resources
   (let [typed  (fn [fields row]
                  (with-meta [(ds/->dataset [row])]
                             (stream/schema-meta {} {:version 1 :fields fields})))
         left   (typed [{:key :app/id :name "source" :type :int32}
                        {:key :right.app/id :name "existing" :type :string}]
                       {:app/id 1 :right.app/id "kept"})
         right  (typed [{:key :app/id :name "id" :type :int32}
                        {:key :other :name "source" :type :string}]
                       {:app/id 1 :other "new"})
         result (staged-join left right {:source :app/id :target :app/id})
         fields (:fields (schema/normalize (stream/schema result)))]
     (is (= [:app/id :right.app/id :right.right.app/id :other] (mapv :key fields)))
     (is (= ["source" "existing" "right.right.app/id" "right.source"] (mapv :name fields)))
     (is (= [[1 "kept" 1 "new"]] (vec (mapcat ds/rowvecs result)))))))


(deftest joined-hints-reserve-physical-names-before-writer-inference
  (stream/with-resources
   (let [typed (with-meta [(ds/->dataset {:id [1]})]
                          (stream/schema-meta {} {:version 1 :fields [{:key :id :name "external" :type :int32}]}))
         plain [(ds/->dataset {:external [1]})]]
     (doseq [[left right source target] [[typed plain :id :external] [plain typed :external :id]]]
       (let [result (staged-join left right {:source source :target target})]
         (is (nil? (schema/complete (stream/schema result))))
         (stream/with-cursor [cur result]
           (let [{:keys [columns batches]} (collet.arrow/batch-input cur)]
             (is (= ["external" "right.external"] (mapv :name (:fields columns))))
             (is (= [source target] (mapv :key (:fields columns))))
             (is (= [[1 1]] (vec (mapcat ds/rowvecs batches)))))))))))


(deftest join-keeps-mapped-hints-without-freezing-a-sample
  (stream/with-resources
   (let [fields [{:key :id :name "id" :type :int32} {:key :note :name "note" :type :string}]
         source (with-meta [(ds/->dataset {:id (range 201) :note (repeat 201 nil)})
                            (ds/->dataset {:id [201] :note [nil]})]
                           (stream/schema-meta {} {:version 1 :fields fields}))
         mapped (sut/do-map-with source {:with #(if (= 201 (:id %)) {:late "last"} {})})
         result (staged-join mapped [{:id 201}])]
     (is (nil? (schema/complete (stream/schema result))))
     (is (= (conj fields {:key :late} {:key :right.id}) (:fields (stream/schema result))))
     (is (= "last" (:late (last (stream/rows result))))))))


(deftest join-classifies-untagged-inputs-once
  (stream/with-resources
   (let [opens  (atom [])
         source (fn [side]
                  (let [read! #(do (swap! opens conj side)
                                   [(ds/->dataset [{:user {:id 1}}])])]
                    (reify
                     clojure.lang.Sequential
                     clojure.lang.Seqable
                     (seq [_] (seq (read!)))

                     Iterable
                     (iterator [_] (.iterator ^Iterable (read!))))))
         result (staged-join (source :left) (source :right) {:source [:user :id] :target [:user :id]})]
     (is (= [{:user {:id 1} :right.user {:id 1}}] (vec (stream/rows result))))
     (is (= {:left 1 :right 1} (frequencies @opens))))))


(deftest closing-join-revokes-pending-batches-before-deleting-storage
  (stream/with-resources
   (let [data    [(ds/->dataset {:id [1 2]})]
         result  (staged-join data data)
         connect @#'join/connection
         opened  (atom [])]
     (with-redefs [join/connection (fn [dir]
                                     (let [db (connect dir)]
                                       (swap! opened conj [dir db])
                                       db))]
       (let [a (stream/open-cursor result)
             b (stream/open-cursor result)]
         (is (.hasNext a))
         (is (.hasNext b))
         (is (= 2 (count @opened)))
         (stream/close! result)
         (is (every? (fn [[dir db]]
                       (and (.isClosed ^java.sql.Connection db)
                            (not (.exists ^java.io.File dir))))
                     @opened))
         (is (false? (.hasNext a)))
         (is (false? (.hasNext b)))
         (is (thrown-with-msg? Exception #"Join handle is closed" (stream/open-cursor result))))))))


(deftest joined-readers-close-independently-on-early-exit
  (stream/with-resources
   (let [data        [(ds/->dataset {:id [1 2 3]})]
         result      (staged-join data data)
         connections (atom [])
         connect     @#'join/connection
         closed?     #(.isClosed ^java.sql.Connection %)]
     (with-redefs [stream/row-limit 1
                   join/connection
                   (fn [dir]
                     (let [c (connect dir)]
                       (swap! connections conj c)
                       c))]
       (stream/with-cursor [sibling result]
         (is (= 1 (-> sibling seq first :id first)))
         (is (= 1 (reduce (fn [_ batch] (reduced (first (:id batch)))) nil result)))
         (is (= [false true] (mapv closed? @connections)))
         (is (= [2 3] (mapv :id (stream/rows sibling)))))
       (is (every? closed? @connections))
       (is (= [1 2 3] (mapv :id (stream/rows result))))))))


(deftest strict-dataset-join-keeps-logical-columns
  (let [columns {:version 1
                 :fields  [{:key :id :name "id" :type :string}
                           {:key :note :name "note" :type :string}]}
        data    (vary-meta (ds/->dataset {:id ["a"] :note [nil]}) stream/schema-meta columns)
        result  (staged-join data data {:strict {:source-hash :id :target-hash :id}})]
    (is (ds/dataset? result))
    (is (= [:id :note :right.id :right.note] (ds/column-names result)))
    (is (= (ds/column-names result) (map :key (:fields (stream/schema result)))))
    (is (= [["a" nil "a" nil]] (vec (ds/rowvecs result))))))


(deftest strict-join-releases-readers-before-failure-reaches-the-caller
  (let [a      {:id "A" :hash "1"}
        b      {:id "B" :hash "2"}
        strict {:source-hash :hash :target-hash :hash}]
    (doseq [[left right message] [[[a a] [a b] #"Duplicate identity"]
                                  [[a b] [a a] #"Duplicate identity"]
                                  [[a b] [a] #"different identities"]
                                  [[a b] [a (assoc b :hash "3")] #"Content hashes differ"]
                                  [[a b] [a (dissoc b :id)] #"missing"]
                                  [[a b] [a (assoc b :hash " ")] #"missing"]
                                  [[a (assoc b :id "")] [a b] #"missing"]]]
      (stream/with-resources
       (let [events (atom [])
             writes (atom 0)
             source #(join-source events %1 :reader {} (mapv (fn [row] (ds/->dataset [row])) %2))
             lhs    (source :left left)
             rhs    (source :right right)]
         (is (thrown-with-msg? Exception
                               message
                               (run! (fn [_] (swap! writes inc))
                                     (staged-join lhs rhs {:strict strict}))))
         (is (zero? @writes))
         (is (= (if (= "" (:id (last left))) (take 2 staged-events) staged-events) @events))
         (is (= 2 (count lhs)) "The borrowed source is still usable"))))))


(defn- partitioned [input n]
  (sut/prep-dataset {:sequence input :apply [[:partition {:size n :as :group}]]}))


(defn- group-ids [batch]
  (mapv :id (first (:group batch))))


(def partition-input-schema
  {:version 1
   :fields  [{:key :id :name "id" :type :int32}
             {:key :label :name "label" :type :string}]})


(defn- group-fields [output]
  (get-in (stream/schema output) [:fields 0 :element :fields]))


(deftest partition-replays-single-use-list-cells
  (doseq [lazy? [false true]]
    (stream/with-resources
     (let [opens  (atom 0)
           values (mapv str (range 401))
           it     (.iterator ^Iterable values)
           once   (eduction (map identity)
                            (reify
                             Iterable
                             (iterator [_] (swap! opens inc) it)))
           batch  (ds/->dataset {:tags [once]})
           groups (partitioned (if lazy? [batch] batch) 1)
           result (if lazy? (first groups) groups)]
       (is (= values (vec (:tags (first (first (:group result)))))))
       (is (= 1 @opens))))))


(deftest partition-retains-order-and-partial-batches
  (let [input  (with-meta [(ds/->dataset [{:id 1}])
                           (ds/->dataset [{:id 2} {:id 3} {:id 4}])]
                          {:ds-seq true})
        result (sut/prep-dataset {:sequence input :apply [[:partition {:size 3}]]})]
    (stream/with-cursor [cur result]
      (is (= :struct (get-in (stream/schema cur) [:fields 0 :element :type])))
      (is (= [[1 2 3] [4]] (mapv #(mapv :id (first (:items %))) cur))))
    (is (nil? (stream/schema result)))
    (is (nil? (:rows-count (meta result))))
    (is (zero? (ds/row-count (sut/prep-dataset {:sequence [] :apply [[:partition {:size 1}]]}))))
    (let [single (partitioned (ds/->dataset {:id [1 2 3]}) 2)]
      (is (ds/dataset? single))
      (is (= [[1 2] [3]] (mapv #(mapv :id %) (:group single)))))))


(deftest partition-discovers-fields-on-one-traversal
  (doseq [location [:handle :reader :batch]]
    (testing (name location)
      (stream/with-resources
       (let [events (atom [])
             typed  #(stream/schema-meta % partition-input-schema)
             batch  (fn [id]
                      (let [b (ds/->dataset {:id [id] :label [nil]})]
                        (cond-> b (= location :batch) (vary-meta typed))))
             source (stream/managed-view
                     (fn []
                       (swap! events conj :open)
                       (with-meta (mapv batch [1 2 3])
                                  (cond-> {:collet/close #(swap! events conj :close)}
                                    (= location :reader) typed)))
                     (cond-> {:rows-count 3} (= location :handle) typed))
             result (partitioned source 2)]
         (is (empty? @events))
         (is (= 2 (:rows-count (meta result))))
         (is (= (when (= location :handle) (:fields partition-input-schema)) (group-fields result)))
         (stream/with-cursor [cur result]
           (is (= (:fields partition-input-schema) (group-fields cur)))
           (is (= :group (get-in (stream/schema cur) [:fields 0 :key])))
           (is (= [[1 2] [3]]
                  (mapv (fn [b]
                          (is (= (:fields partition-input-schema) (group-fields b)))
                          (group-ids b))
                        cur))))
         (is (= [:open :close] @events)))))))


(deftest partition-uses-the-current-schema-on-each-replay
  (let [columns (volatile! partition-input-schema)
        source  (stream/view #(with-meta [(ds/->dataset {:id [1]})] {::schema/schema columns}) {})]
    (stream/with-resources
     (let [output (partitioned source 1)]
       (doseq [kind [:int32 :int64]]
         (vreset! columns (assoc-in partition-input-schema [:fields 0 :type] kind))
         (is (= kind (:type (first (group-fields (first output)))))))))))


(deftest partition-empty-readers-keep-their-types
  (doseq [location [:reader :batch]]
    (stream/with-resources
     (let [source (stream/managed-view
                   (fn []
                     (if (= location :reader)
                       (with-meta [] (stream/schema-meta {} partition-input-schema))
                       [(vary-meta (ds/->dataset {:id [] :label []}) stream/schema-meta partition-input-schema)]))
                   {:rows-count 0})
           result (partitioned source 1)]
       (is (zero? (or (:rows-count (meta result)) -1)))
       (stream/with-cursor [cur result]
         (is (= (:fields partition-input-schema) (group-fields cur)))
         (is (nil? (seq cur))))))))


(deftest partition-owns-its-cursor-and-borrows-its-source
  (stream/with-resources
   (let [events (atom [])
         source (stream/managed-view
                 (fn []
                   (swap! events conj :open)
                   (with-meta [(ds/->dataset {:id [1 2 3]})]
                              {:collet/close #(swap! events conj :close)}))
                 (stream/schema-meta {} partition-input-schema)
                 #(swap! events conj :dispose))
         result (partitioned source 1)]
     (is (= [1] (reduce (fn [_ b] (reduced (group-ids b))) nil result)))
     (is (= [:open :close] @events))
     (is (thrown-with-msg? Exception #"stop" (reduce (fn [_ _] (throw (ex-info "stop" {}))) nil result)))
     (is (= [:open :close :open :close] @events))
     (is (= [1] (group-ids (first result))))
     (stream/close! result)
     (is (= [:open :close :open :close :open :close] @events))
     (is (= 1 (count source)))
     (stream/close! source)
     (is (= :dispose (last @events))))))


(deftest partition-replays-bounded-inference-without-reopening
  (let [seen   (atom 0)
        opens  (atom 0)
        source (stream/view
                (fn []
                  (when (> (swap! opens inc) 1) (throw (ex-info "second open" {})))
                  (iteration (fn [n] (when (< n 420) n))
                             :initk 0
                             :kf inc
                             :vf (fn [n] (swap! seen inc) (ds/->dataset {:id [n]}))))
                {})]
    (stream/with-resources
     (let [result (partitioned source 13)]
       (is (zero? @opens))
       (is (= (range 420)
              (try
                (stream/with-cursor [cur result]
                  (is (= [:int64] (mapv :type (group-fields cur))))
                  (is (<= 200 @seen 201))
                  (into [] (mapcat group-ids) cur))
                (catch clojure.lang.ExceptionInfo e (ex-message e)))))
       (is (= [1 420] [@opens @seen]))))))


(deftest partition-pulls-only-the-batches-needed-for-a-typed-group
  (doseq [loc [:reader :batch]]
    (stream/with-resources
     (let [seen   (atom [])
           source (stream/managed-view
                   (fn []
                     (let [batches (iteration (fn [n] (when (< n 5) n))
                                              :initk 0
                                              :kf inc
                                              :vf (fn [n]
                                                    (swap! seen conj n)
                                                    (cond-> (ds/->dataset {:id [n]})
                                                      (= loc :batch) (vary-meta stream/schema-meta partition-input-schema))))]
                       (if (= loc :reader)
                         (with-meta (reify
                                     Iterable
                                     (iterator [_] (clojure.lang.RT/iter batches)))
                                    (stream/schema-meta {} partition-input-schema))
                         batches)))
                   {})
           result (partitioned source 2)]
       (stream/with-cursor [cur result]
         (is (= (:fields partition-input-schema) (group-fields cur)))
         (is (= (if (= loc :reader) [] [0]) @seen))
         (is (= [0 1] (group-ids (.next ^java.util.Iterator cur))))
         (is (= [0 1] @seen)))))))


(deftest partition-replays-the-row-that-exceeded-the-sample-budget
  (with-redefs [stream/byte-target 48]
    (stream/with-resources
     (let [input  (with-meta [(ds/->dataset {:id (range 7)})] {:ds-seq true})
           result (partitioned input 3)]
       (is (= [[0 1 2] [3 4 5] [6]] (mapv group-ids result)))))))


(deftest partition-restores-physical-keys-once
  (let [shape {:version 1 :fields [{:key :id :name "external" :type :int32}]}]
    (doseq [loc [:reader :batch :logical]]
      (stream/with-resources
       (let [batch  (ds/->dataset {:external [7]})
             source (stream/managed-view
                     (fn []
                       (case loc
                         :logical (with-meta [(ds/->dataset {:id [42] :external [7]})] (stream/schema-meta {} shape))
                         :reader (with-meta [batch] (stream/declared-meta shape))
                         :batch [(vary-meta batch merge (stream/declared-meta shape))]))
                     {})
             result (partitioned source 1)]
         (is (= [(if (= loc :logical) {:id 42 :external 7} {:id 7})]
                (first (:group (first result))))))))))


(deftest partition-resolves-mapped-fields-without-losing-null-columns
  (let [calls (atom 0)
        input (vary-meta (ds/->dataset {:id [1 2] :label [nil nil]}) stream/schema-meta partition-input-schema)]
    (stream/with-resources
     (let [mapped (sut/do-map-with [input] {:with (fn [{:keys [id]}] (swap! calls inc) {:total (* 3 id)})})
           result (partitioned mapped 2)]
       (is (zero? @calls))
       (stream/with-cursor [cur result]
         (is (= {:id :int32 :label :string :total :int64} (into {} (map (juxt :key :type)) (group-fields cur))))
         (is (= [3 6] (mapv :total (first (:group (first (seq cur))))))))
       (is (= 2 @calls))))))


(deftest partition-preserves-mapped-fields-in-a-single-dataset
  (let [input  (vary-meta (ds/->dataset {:id [1 2] :label [nil nil]}) stream/schema-meta partition-input-schema)
        mapped (sut/do-map-with input {:with (fn [{:keys [id]}] {:total (* 3 id)})})
        output (partitioned mapped 2)]
    (is (ds/dataset? output))
    (is (= {:id :int32 :label :string :total :int64} (into {} (map (juxt :key :type)) (group-fields output))))
    (is (= [3 6] (mapv :total (first (:group output)))))))


(deftest batch-mapper-keeps-logical-input-and-argument-order
  (let [columns  {:version 1 :fields [{:key :item/id :name "item_id" :type :int64}]}
        data     [(ds/->dataset {:item/id [1 2]})]
        physical (with-meta [(ds/->dataset {:item_id [1 2]})] (stream/declared-meta columns))]
    (doseq [source [data physical]
            args   [nil [] [4 3]]]
      (stream/with-resources
       (let [mapper (fn
                      ([row] {:total (:item/id row)})
                      ([row a b] {:total (+ (* a (:item/id row)) b)}))
             result (sut/do-map-with source {:with mapper :args args})]
         (dotimes [_ 2]
           (is (= (if (seq args) [7 11] [1 2]) (mapv :total (stream/rows result))))))))))


(deftest lazy-slicer-views-borrow-their-input
  (doseq [op [[:select {:columns [:id]}]
              [:map {:with (fn [{:keys [id]}] {:value id})}]
              [:filter {:by :id :predicate pos?}]
              [:flatten {:by {:value [:items]}}]]]
    (testing (name (first op))
      (let [events (atom [])
            batch  (ds/->dataset {:id [1] :items [[1 2]]})
            source (stream/managed-view
                    (fn []
                      (swap! events conj :open)
                      (with-meta [batch batch] {:collet/close #(swap! events conj :reader)}))
                    {}
                    #(swap! events conj :dispose))
            child  (sut/prep-dataset {:sequence source :apply [op]})]
        (try
          (is (empty? @events))
          (is (= :done (reduce (fn [_ _] (reduced :done)) nil child)))
          (is (= [:open :reader] @events))
          (is (thrown-with-msg? Exception #"stop" (reduce (fn [_ _] (throw (ex-info "stop" {}))) nil child)))
          (is (= [:open :reader :open :reader] @events))
          (stream/close! child)
          (is (not-any? #{:dispose} @events))
          (is (= 2 (try (count source) (catch Exception _ :closed))))
          (finally (stream/close! child) (stream/close! source)))
        (is (= [:open :reader :open :reader :open :reader :dispose] @events))))))


(def ^:private eager-columns
  {:version 1
   :fields  [{:key :id :name "external" :type :int32}
             {:key :label :name "label" :type :string}]})


(defn- eager-input [location events batches]
  (let [metadata (stream/declared-meta eager-columns)]
    (stream/managed-view
     (fn []
       (swap! events conj :open)
       (with-meta (if (= location :batch) (mapv #(vary-meta % merge metadata) batches) batches)
                  (cond-> {:collet/close #(swap! events conj :close)}
                    (= location :reader) (merge metadata))))
     (if (= location :handle) metadata {})
     #(swap! events conj :dispose))))


(deftest eager-slicer-consumes-one-logical-traversal
  (doseq [location         [:handle :reader :batch]
          [operation args] [[:order {:by :id :comp compare}]
                            [:group {:by :id :join-groups false}]
                            [:group {:by :id :group-col :bucket}]
                            [:fold {:by :id :columns {:n :row-count :label :first-value}}]]]
    (testing (str location " " operation " " args)
      (stream/with-resources
       (let [events (atom [])
             batch  #(ds/->dataset {:external % :label (repeat (count %) nil)})
             source (eager-input location events [(batch []) (batch [2 1]) (batch [2])])
             result (sut/prep-dataset {:sequence source :apply [[operation args]]})]
         (is (= [:open :close] @events))
         (if (false? (:join-groups args))
           (do
             (is (= [2 1] (keys result)))
             (is (= [2 2] (vec (:id (get result 2)))))
             (is (every? #(= eager-columns (stream/schema %)) (vals result))))
           (do
             (is (ds/dataset? result))
             (is (not (stream/physical? result)))
             (is (not (contains? result :external)))
             (case operation
               :order (do (is (= [1 2 2] (vec (:id result))))
                          (is (= eager-columns (stream/schema result))))
               :group (do (is (= [2 2 1] (vec (:id result)) (vec (:bucket result))))
                          (is (= [:id :label :bucket] (mapv :key (:fields (stream/schema result))))))
               :fold (do (is (= {1 1 2 2} (zipmap (:id result) (:n result))))
                         (is (= :int32 (get-in (schema/index (stream/schema result)) [:id :type])))
                         (is (= :string (get-in (schema/index (stream/schema result)) [:label :type])))))))
         (is (= 3 (count source))))))))


(deftest physical-fold-decodes-before-grouping-and-aggregation
  (let [columns {:version 1
                 :fields  [{:key :day :name "epoch" :type :local-date}
                           {:key :paid :name "flag" :type :boolean}
                           {:key :amount :name "amount" :type :int32}]}
        batches (with-meta [(ds/->dataset {:epoch [1 1] :flag [0 1] :amount [2 3]})
                            (ds/->dataset {:epoch [1] :flag [1] :amount [4]})]
                           (stream/declared-meta columns))
        result  (sut/prep-dataset {:sequence batches
                                   :apply    [[:fold
                                               {:by      :day
                                                :columns {:flags  [:values :paid]
                                                          :first  [:first-value :paid]
                                                          :unique [:count-distinct :amount]
                                                          :total  [:sum :amount]}}]]})
        fields  (schema/index (schema/normalize (stream/schema result)))]
    (is (= [{:day (LocalDate/ofEpochDay 1) :flags [false true true] :first false :unique 3 :total 9.0}]
           (vec (ds/rows result))))
    (is (= [:local-date :list :boolean :int64 :float64]
           (mapv #(:type (fields %)) [:day :flags :first :unique :total])))
    (is (= :boolean (get-in fields [:flags :element :type])))))


(deftest eager-slicer-empty-reader-keeps-the-result-shape
  (doseq [batches   [[] [(ds/->dataset [])]]
          [op args] [[:order {:by :id :comp compare}]
                     [:group {:by :id :join-groups false}]
                     [:group {:by :id}]
                     [:fold {:by :id :columns {:n :row-count}}]]]
    (stream/with-resources
     (let [events (atom [])
           input  (stream/view #(do (swap! events conj :open)
                                    (with-meta batches (stream/schema-meta {:collet/close (fn [] (swap! events conj :close))} eager-columns)))
                               {})
           result (sut/prep-dataset {:sequence input :apply [[op args]]})]
       (is (= [:open :close] @events))
       (if (false? (:join-groups args))
         (is (and (instance? ham_fisted.LinkedHashMap result) (empty? result)))
         (do (is (ds/dataset? result))
             (is (zero? (ds/row-count result)))
             (is (= (case op
                      :order [:id :label]
                      :group [:id :label :_group_by_key]
                      :fold [:id :n])
                    (vec (ds/column-names result))))
             (is (= :int32 (get-in (schema/index (stream/schema result)) [:id :type])))))))))


(deftest slicer-skips-columnless-empty-batches
  (let [source (with-meta [(ds/->dataset []) (ds/->dataset {:id [2 1] :label [nil nil]})]
                          (stream/schema-meta {} eager-columns))]
    (stream/with-resources
     (let [filtered (sut/do-filter source {:by :id :predicate odd?})]
       (is (= [1] (mapv :id (stream/rows filtered))))
       (is (= [:id :label] (ds/column-names (first filtered)))))
     (is (= [1 2] (vec (:id (sut/do-order-by source {:by :id :comp compare})))))
     (is (= #{1 2} (set (:id (sut/do-fold-by source {:by :id})))))
     (is (= [2 1] (keys (sut/do-group-by source {:by :id :join-groups false})))))))


(deftest eager-slicer-closes-the-current-reader-on-operation-failure
  (doseq [op [[:group {:by :id}] [:order {:by :id :comp compare}] [:fold {:by :id}]]]
    (stream/with-resources
     (let [events  (atom [])
           columns (assoc-in eager-columns [:fields 0 :type] :local-date)
           source  (stream/managed-view
                    (fn []
                      (swap! events conj :open)
                      (with-meta (vec (repeat 4 (ds/->dataset {:external ["invalid date"]})))
                                 {:collet/close #(swap! events conj :close)}))
                    (stream/declared-meta columns))]
       (is (thrown? ClassCastException (sut/prep-dataset {:sequence source :apply [op]})))
       (is (= [:open :close] @events) (name (first op)))
       (is (= 4 (count source)))))))


(deftest lazy-slicer-decodes-physical-rows-without-leaking-physical-columns
  (doseq [location [:reader :batch]
          op       [[:filter {:by :id :predicate odd?}] [:flatten {:by {:item [:items]}}]]]
    (stream/with-resources
     (let [columns (update eager-columns :fields conj {:key :items :name "values" :type :list :element {:type :string}})
           m       (stream/declared-meta columns)
           events  (atom [])
           data    (ds/->dataset {:external [1 2] :label [nil nil] :values [["a" "b"] ["c"]]})
           input   (stream/view (fn []
                                  (swap! events conj :open)
                                  (if (= location :batch)
                                    [(vary-meta data merge m)]
                                    (with-meta [data] m)))
                                {:rows-count 2})
           child   (sut/prep-dataset {:sequence input :apply [op]})]
       (is (empty? @events))
       (is (nil? (:rows-count (meta child))))
       (let [[batch] (vec child)]
         (is (= [:open] @events))
         (is (not (stream/physical? batch)))
         (is (not (contains? batch :external)))
         (is (not (contains? batch :values)))
         (if (= :filter (first op))
           (do (is (= [1] (vec (:id batch))))
               (is (= columns (stream/schema batch))))
           (do (is (= ["a" "b" "c"] (vec (:item batch))))
               (is (= [1 1 2] (vec (:id batch))))
               (is (nil? (stream/schema batch))))))))))


(deftest slicer-never-decodes-logical-cells-again
  (let [input (with-meta [(ds/->dataset {:id [2 1] :label [nil nil]})]
                         (stream/schema-meta {:ds-seq true} eager-columns))]
    (stream/with-resources
     (with-redefs [collet.arrow/row-decoder   (fn [_] (throw (ex-info "already logical" {})))
                   collet.arrow/batch-decoder (fn [_] (throw (ex-info "already logical" {})))]
       (doseq [op [[:order {:by :id :comp compare}]
                   [:group {:by :id :join-groups false}]
                   [:fold {:by :id}]
                   [:filter {:by :id :predicate odd?}]]]
         (let [result (sut/prep-dataset {:sequence input :apply [op]})]
           (is (seq result))))))))


(deftest row-positions-ignore-batch-boundaries
  (let [ids      [1 2 3 4 5 6]
        layouts  [[6] [3 2 1] [1 1 1 1 1 1] [0 4 0 2]]
        split    (fn [sizes]
                   (first (reduce (fn [[out ids] n] [(conj out (ds/->dataset {:id (vec (take n ids))})) (drop n ids)])
                                  [[] ids]
                                  sizes)))
        read-ids (fn [result]
                   (vec (mapcat :id (if (ds/dataset? result) [result] result))))]
    (doseq [args   [{:rows [0]} {:rows [2]} {:rows [1 3 5]} {:rows [4 0 4]} {:rows []} {:rows [5 3 1] :drop-rows [0]}
                    {:drop-rows [0]} {:drop-rows [5 1 1]} {:drop-rows [9]} {:rows [0 2 4] :drop-rows [1]}]
            layout layouts]
      (testing [args layout]
        (let [events   (atom [])
              result   (sut/do-select (stream/view (tf/tracked-reader events (split layout)) {}) args)
              expected (read-ids (sut/do-select (ds/->dataset {:id ids}) args))]
          (is (= expected (read-ids result)))
          (is (= expected (read-ids result)) "each traversal counts from the start")
          (is (= (count (filter #{:open} @events)) (count (filter #{:close} @events)))))))
    (doseq [layout layouts
            args   [{:rows [2 6]} {:rows [6 2]} {:rows [-1]} {:drop-rows [-1]}]]
      (testing [args layout]
        (is (thrown-with-msg? Exception
                              #"out of range|negative"
                              (read-ids (sut/do-select (stream/view #(split layout) {}) args))))))))
