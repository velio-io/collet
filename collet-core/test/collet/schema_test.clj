(ns collet.schema-test
  (:require [clojure.test :refer [deftest is testing]]
            [collet.actions.mapper :as mapper]
            [collet.actions.slicer :as slicer]
            [collet.arrow :as arrow]
            [collet.schema :as schema]
            [collet.stream :as stream]
            [tech.v3.dataset :as ds]))


(def columns {:version 1 :fields [{:key :id :name "id" :type :int64} {:key :label :name "label" :type :string}]})


(deftest field-transformations-require-no-reader
  (let [open (fn [& _] (throw (AssertionError. "opened a reader during schema transformation")))]
    (with-redefs [stream/open-cursor        open
                  stream/open-scoped-cursor open]
      (is (= (schema/partition-schema :group (schema/infer [{:tags ["x"]}]))
             (->> (schema/infer [{:id 1 :tags ["x"]}])
                  schema/inferred
                  (#(schema/project % [:tags] #{}))
                  (schema/partition-schema :group)
                  schema/public))))))


(defn- typed [schema id]
  (vary-meta (ds/->dataset {:id [id] :label [nil]}) assoc :collet.schema/schema schema))


(deftest one-schema-representation
  (is (= :invalid-schema
         (try (schema/normalize [[:id "id" :int64]]) (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))
  (let [columns (schema/infer [{:id 1}])
        m       (stream/declared-meta columns)]
    (is (= columns (:collet.schema/schema m)))
    (is (= :physical (:collet.stream/encoding m)))
    (is (not (contains? m :arrow-columns)))
    (doseq [k [:collet.arrow/external-schema :collet.arrow/field-hints :collet.mapper/schema :arrow-columns]]
      (is (nil? (stream/schema (with-meta [] {k columns})))))))


(deftest logical-rows-are-not-decoded-again
  (let [shape    {:version 1 :fields [{:key :id :name "external" :type :int64}]}
        logical  (with-meta [(ds/->dataset {:id [42] :external [7]})]
                            (stream/schema-meta {:ds-seq true} shape))
        physical (with-meta [(ds/->dataset {:external [42]})]
                            (assoc (stream/declared-meta shape) :ds-seq true))
        extract  (fn [source]
                   (stream/with-resources
                    (let [result (slicer/do-map-with source {:with #(select-keys % [:id :external])})]
                      (first (stream/rows result)))))]
    (is (= :logical (:collet.stream/encoding (meta logical))))
    (is (= {:id 42 :external 7} (extract logical)))
    (is (= 42 (:id (extract physical))))
    (is (= {:id 42 :external 7} (:current (mapper/map-sequence {:sequence logical} nil))))
    (is (= {:id 42} (:current (mapper/map-sequence {:sequence physical} nil))))))


(deftest projections-follow-the-current-schema
  (let [a       (schema/normalize columns)
        b       (schema/normalize {:version 1 :fields [{:key :label :name "title" :type :string} {:key :id :name "other" :type :int32}]})
        batches (mapv typed [a a b a] (range 4))
        output  (slicer/do-select batches {:columns [:id]})]
    (dotimes [_ 2]
      (let [schemas (mapv #(-> % meta :collet.schema/schema) output)]
        (is (= [[["id" :int64]] [["id" :int64]] [["other" :int32]] [["id" :int64]]]
               (mapv #(mapv (juxt :name :type) (:fields %)) schemas)))
        (is (identical? (first schemas) (second schemas)))))))


(deftest mapped-columns-can-change-between-batches
  (let [a       (schema/normalize columns)
        batches (mapv #(typed a %) (range 3))
        calls   (atom [])
        f       (fn [{:keys [id]}] (swap! calls conj id) (if (zero? id) {} {:total (* 3 id)}))
        output  (slicer/do-map-with batches {:with f})]
    (stream/with-cursor [cur output]
      (let [{:keys [columns batches]} (arrow/batch-input cur)]
        (is (= [[:id :int64] [:label :string] [:total :int64]] (mapv (juxt :key :type) (:fields columns))))
        (is (= [nil 3 6] (mapv :total (stream/rows batches))))))
    (is (= [0 1 2] @calls))))


(deftest declared-map-prepares-once
  (let [batch     (ds/->dataset {:id (range 10) :label (repeat 10 nil)})
        input     (with-meta [batch batch] (assoc (stream/declared-meta (schema/normalize columns)) :ds-seq true))
        calls     (atom 0)
        prepare   arrow/batch-decoder
        transform (fn [r] {:found (contains? r :label) :total (* 3 (:id r))})]
    (with-redefs [arrow/batch-decoder (fn [s] (swap! calls inc) (prepare s))]
      (let [result (slicer/do-map-with input {:with transform})]
        (is (= (vec (repeat 20 true)) (mapv :found (stream/rows result))))
        (is (= 1 @calls))))))


(deftest empty-mapper-retains-discovered-schema
  (let [schema      (schema/normalize columns)
        empty-batch (ds/select-rows (typed schema 1) [])
        state       (mapper/map-sequence {:sequence (with-meta [empty-batch] {:ds-seq true})} nil)]
    (is (:collet.mapper/empty? state))
    (is (= schema (:collet.schema/schema (meta state))))))


(deftest canonical-metadata-and-deferred-schema
  (let [description (schema/normalize columns)
        opened      (atom 0)
        source      (stream/view #(do (swap! opened inc) []) (stream/declared-meta description))
        deferred    (volatile! nil)
        rows        (with-meta [] {::schema/schema deferred})]
    (is (= description (stream/schema source)))
    (is (nil? (stream/schema rows)))
    (vreset! deferred description)
    (is (identical? description (stream/schema rows)))
    (stream/with-resources
     (let [projected (slicer/do-select source {:columns [:label]})]
       (is (stream/physical? projected))
       (is (= [:label] (mapv :key (:fields (stream/schema projected)))))
       (is (zero? @opened))))))


(deftest map-index-is-local-to-the-traversal
  (let [a       (schema/normalize columns)
        b       (schema/normalize {:version 1 :fields [{:key :id :name "other" :type :int32} {:key :label :name "label" :type :string}]})
        batches (mapv typed [a a b a] (range 4))
        output  (slicer/do-map-with batches {:with (fn [{:keys [id]}] (if (odd? id) {:label id} {}))})
        build   schema/index
        calls   (atom [])]
    (with-redefs [schema/index (fn [s] (swap! calls conj s) (build s))]
      (dotimes [_ 2]
        (let [result (mapv stream/schema output)]
          (is (= [[:int64 :string] [:int64 nil] [:int32 :string] [:int64 nil]]
                 (mapv #(mapv :type (:fields %)) result)))
          (is (every? #(nil? (schema/complete %)) result))))
      (is (= [a b a a b a] @calls)))))


(deftest prepared-row-decoding
  (let [uid      #uuid "12345678-1234-1234-1234-123456789abc"
        fields   [{:key :customer/id :name "external_id" :type :int64}
                  {:key "label" :name "tag" :type :string}
                  {:key :uid :name "uid" :type :uuid}
                  {:key     :events
                   :name    "events"
                   :type    :list
                   :element {:type :struct :fields [{:key :name :name "name" :type :string}]}}]
        input    {:external_id 42 :tag "hello" :uid (str uid) :events [{:name "a"} nil] :other true}
        expected {:customer/id 42 "label" "hello" :uid uid :events [{:name "a"} nil] :other true}
        columns  {:version 1 :fields fields}
        decode   (arrow/row-decoder (schema/normalize columns))]
    (is (= expected (decode input) ((arrow/row-decoder columns) input) (arrow/prep-record input columns)))
    (is (= expected (decode expected)))
    (is (= {:customer/id nil "label" nil :uid nil :events nil} (decode {})))
    (is (= (assoc expected :customer/id 1) (decode (assoc input :customer/id 1))))
    (testing "conversion never revalidates the prepared fields"
      (with-redefs [schema/normalize-descriptor (fn [_] (throw (ex-info "Repeated validation" {})))]
        (is (= expected (decode input)))))))


(deftest canonical-schema-validation
  (let [rows [{:id 1 :value "a"} {:id 2 :value "b"}]]
    (is (= (schema/infer rows) (arrow/infer-schema! rows)))
    (is (= (schema/normalize columns) (schema/normalize (schema/normalize columns))))
    (is (= :duplicate-field-name
           (try (schema/normalize {:version 1 :fields [{:key :one :name "x" :type :int64} {:key :two :name "x" :type :int64}]})
                (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))))


(deftest physical-aliases-are-read-from-the-original-row
  (let [shape  (schema/normalize {:version 1
                                  :fields  [{:key :b :name "a" :type :int64}
                                            {:key :a :name "b" :type :int64}]})
        decode (arrow/row-decoder shape)]
    (is (= {:b 1 :a 2 :other true} (decode {:a 1 :b 2 :other true})))
    (is (= {:b 1 :a nil} (decode {:a 1})))
    (is (= {:b 1 :a 2} (first (ds/rows ((arrow/batch-decoder shape) (ds/->dataset {:b [2] :a [1]}))))))))


(deftest physical-slicer-aliases-survive-select-drop-and-map
  (let [shape (schema/normalize {:version 1
                                 :fields  [{:key :item/id :name "item_id" :type :int64}
                                           {:key :label :name "txt" :type :string}]})
        m     (stream/declared-meta shape)
        batch (ds/->dataset {:item_id [7 9] :txt [nil nil]})
        typed (vary-meta batch merge m)]
    (doseq [source [(with-meta [batch] m) (stream/view #(with-meta [batch] m) {})
                    [typed] typed]]
      (stream/with-resources
       (let [consume (fn [x] (if (ds/dataset? x) x (first x)))
             calls   (atom 0)
             mapped  (consume (slicer/do-map-with source
                                                  {:with (fn [row]
                                                           (swap! calls inc)
                                                           {:got (:item/id row)})}))]
         (is (= 2 @calls))
         (is (= [7 9] (vec (:got mapped)) (vec (:item/id mapped))))
         (is (not (contains? mapped :item_id)))
         (is (= (:fields shape) (take 2 (:fields (stream/schema mapped)))))
         (is (not (stream/physical? mapped)))
         (doseq [opts [{:columns [:item/id]} {:drop-cols [:label]}]]
           (let [result (consume (slicer/do-select source opts))]
             (is (= [:item/id] (vec (keys result))))
             (is (= [7 9] (vec (:item/id result))))
             (is (= (take 1 (:fields shape)) (:fields (stream/schema result)))))))))))
