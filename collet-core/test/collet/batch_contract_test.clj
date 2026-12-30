(ns collet.batch-contract-test
  (:require [clojure.test :refer [deftest is testing]]
            [collet.actions.mapper :as mapper]
            [collet.actions.slicer :as slicer]
            [collet.actions.stats :as stats]
            [collet.arrow :as arrow]
            [collet.core :as collet]
            [collet.runtime :as runtime]
            [collet.schema :as schema]
            [collet.stream :as stream]
            [collet.test-fixtures :as tf]
            [tech.v3.dataset :as ds])
  (:import [java.io File]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))


(defn- with-directory [f]
  (let [dir (Files/createTempDirectory "batch-contract-" (make-array FileAttribute 0))]
    (try (f (str dir))
         (finally (stream/delete-tree! dir)))))


(defn- dataset-result [reader]
  (let [columns (stream/schema reader)
        decode  (or (arrow/input-decoder columns (stream/physical? reader)) identity)]
    (is (not-any? #(or (:collet.schema/strict-lists (meta %))
                       (:collet.arrow/strict? (meta %)))
                  (tree-seq coll? seq columns)))
    {:fields (mapv (juxt :key :name :type) (:fields columns))
     :rows   (mapv #(decode (into {} %)) (stream/rows reader))}))


(defn- standalone [data]
  (let [out (collet/handle-task-result :contract data {:use-arrow true :keep-result true})]
    (if (runtime/arrow-task-result? out)
      (try (stream/with-resources (dataset-result (collet/arrow->dataset out)))
           (finally (stream/delete-file! (.-file ^collet.runtime.ArrowTaskResult out))))
      {:value out})))


(defn- scratch [path data & [options]]
  (let [task (merge {:name :contract :keep-state true} options)
        out  (runtime/scratch-output! path {} task data)]
    (try (let [reader (runtime/read-scratch-output out)]
           (if (= "dataset-batches" (:representation out))
             (dataset-result reader)
             {:value reader}))
         (finally (runtime/close-scratch-output! out)))))


(defn shape-input
  "Construct a fresh input in the scheduled task as well as in direct calls."
  [kind]
  (let [columns {:version 1 :fields [{:key :id :name "external" :type :int32}]}
        batch   (with-meta (ds/->dataset {:external [7]}) (stream/declared-meta columns))
        logical #(with-meta % (stream/schema-meta {} columns))]
    (case kind
      :scalar false
      :nil nil
      :empty []
      :all-empty [[] []]
      :typed-empty (with-meta [] (stream/schema-meta {:ds-seq true} columns))
      :vector [[] batch]
      :eduction [(eduction identity []) batch]
      :shapeless [(ds/->dataset []) batch]
      :records [[] (logical [{:id 7}])]
      :gap [[{:id 1}] nil [{:id 2}]]
      :bad-record [[{:id 1} nil {:id 2}]]
      :bad-typed [(logical [{:id 1} nil {:id 2}])]
      (conj (vec (repeat kind nil)) batch))))


(deftest actions-preserve-logical-rows-after-empty-prefixes
  (doseq [n    [2 199 200 201]
          wrap [identity #(stream/view (fn [] (tf/single-use-input %)) {})]]
    (is (= {:id 7} (:current (mapper/map-sequence {:sequence (wrap (shape-input n))} nil)))))
  (doseq [kind [0 1 :vector :eduction :shapeless]
          wrap [identity tf/single-use-input]]
    (testing (str kind)
      (let [source #(wrap (shape-input kind))]
        (is (= {:id 7} (:current (mapper/map-sequence {:sequence (source)} nil))))
        (is (= {:total 7.0} (stats/calc-stats {:sequence (source) :metrics {:total [:sum :id]}})))
        (is (= [7] (vec (:id (slicer/prep-dataset {:sequence (source) :apply [[:order {:by :id :comp compare}]]})))))))))


(deftest classification-failure-releases-standalone-reader
  (let [events  (atom [])
        primary (ex-info "nested reader" {})
        cleanup (ex-info "cleanup" {})
        inner   (eduction (map (fn [_] (throw primary))) [1])
        input   (stream/managed-seq #(do (swap! events conj :open) [inner]) {} #(do (swap! events conj :close) (throw cleanup)))]
    (try
      (let [error (try (standalone input) (catch Throwable t t))]
        (is (identical? primary error))
        (is (= [:open :close] @events))
        (is (= [cleanup] (vec (.getSuppressed ^Throwable primary)))))
      (finally (try (stream/close! input) (catch Throwable _))))))


(defn- scheduled [ctx kind]
  (let [pipeline (collet/compile-pipeline
                  {:name  :batch-contract
                   :tasks [{:name       :load
                            :keep-state true
                            :actions    [{:name   :read
                                          :type   :custom
                                          :fn     'collet.batch-contract-test/shape-input
                                          :params [kind]}]}]})
        run      (collet/start ctx pipeline {})
        {:run/keys [status error]} @run]
    (if (= :done status)
      (let [value (:load run)]
        (if (:ds-seq (meta value))
          (try (dataset-result value)
               (finally (stream/close! value)))
          {:value value}))
      {:error (:code error) :message (:message error)})))


(deftest result-shape-is-independent-of-batch-boundaries
  (with-directory
   (fn [path]
     (let [ctx   (collet/context {:data-dir path})
           typed {:fields [[:id "external" :int32]] :rows [{:id 7}]}]
       (try
         (doseq [kind [:scalar :nil :empty :all-empty :typed-empty 0 199 200 201
                       :vector :eduction :shapeless :records :gap :bad-record :bad-typed]
                 sink [:standalone :scratch :scheduled]]
           (testing (str sink " " kind)
             (stream/with-resources
              (let [actual (try (case sink
                                  :standalone (standalone (shape-input kind))
                                  :scratch (scratch path (shape-input kind))
                                  :scheduled (scheduled ctx kind))
                                (catch clojure.lang.ExceptionInfo e
                                  {:error   (:collet.error/type (ex-data e))
                                   :reason  (:reason (ex-data e))
                                   :message (ex-message e)}))]
                (case kind
                  (:bad-record :bad-typed)
                  ;; Scheduled errors expose a sanitized code.
                  (if (= :scheduled sink)
                    (is (= :collet.error/arrow-schema-required (:error actual)) (str (:message actual)))
                    (is (= :non-record-result (:reason actual)) (str (:message actual))))
                  (is (= (case kind
                           :scalar {:value false}
                           :nil {:value nil}
                           :empty {:value []}
                           :all-empty {:value [[] []]}
                           :typed-empty (assoc typed :rows [])
                           :gap {:fields [[:id "id" :int64]] :rows [{:id 1} {:id 2}]}
                           typed)
                         actual)))))))
         (finally (collet/close ctx)))))))


(deftest classification-preserves-one-shot-input-and-scalar-prefixes
  (doseq [xs [[nil false nil] [[] []] [[1 2]] [[{:a 1}] [{:a 2}]]]]
    (is (identical? xs (stream/writer-input xs))))
  (let [xs (stream/writer-input [(tf/single-use-input [1 2]) [3]])]
    (is (vector? xs))
    (is (= [[1 2] [3]] (mapv vec xs))))
  (with-directory
   (fn [path]
     (doseq [sink [standalone (partial scratch path)]]
       (doseq [values [[nil false nil] [nil [] nil []] [false true] [nil nil] [[] [1 2]]]]
         (is (= {:value values} (sink (eduction identity (tf/single-use-input values))))))
       (let [events  (atom [])
             records (eduction identity (tf/single-use-input [{:id 1} {:id 2}]))
             source  (stream/managed-seq
                      #(concat (repeat 4097 nil) [(eduction identity []) records nil [{:id 3}]])
                      {}
                      #(swap! events conj :close))]
         (try
           (is (= [{:id 1} {:id 2} {:id 3}] (:rows (sink source))))
           (is (= [:close] @events))
           (finally (stream/close! source))))
       (let [typed (peek (shape-input :vector))]
         (is (= {:fields [[:id "external" :int32]] :rows [{:id 7}]} (sink typed))))
       (let [columns {:version 1 :fields [{:key :id :name "external" :type :int32}]}
             rows    (with-meta (conj (vec (repeat 201 {:id 1})) nil) (stream/schema-meta {} columns))]
         (doseq [batch [rows [nil {:id 1}]]]
           (is (= :non-record-result
                  (try (sink [batch]) nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))))))))


(deftest absent-batches-are-distinct-from-nil-records
  (with-directory
   (fn [path]
     (doseq [sink [standalone (partial scratch path)]]
       (doseq [batches [[] [nil nil] [[] nil []]]]
         (let [events (atom [])
               source (stream/view (tf/tracked-reader events batches) {})]
           (is (= {:value []} (sink source)))
           (is (= 1 (count (filter #{:open} @events))))
           (is (= 1 (count (filter #{:close} @events))))))
       (is (= :non-record-result
              (try (sink (with-meta [[nil]] {:ds-seq true}))
                   nil
                   (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))))))


(deftest discovery-is-shared-with-iterator-and-direct-inference
  (let [batch (peek (shape-input :vector))
        input (arrow/infer-batches {:batches [[] batch]})]
    (is (= (stream/schema batch) (:columns input)))
    (is (:physical? input))
    (is (identical? batch (first (:batches input))))
    (with-directory
     (fn [path]
       (doseq [kind [:gap :records :vector :all-empty 201]]
         (let [items  (shape-input kind)
               pulls  (atom 0)
               source (with-meta (iteration (fn [i] (when (< i (count items)) (swap! pulls inc) i))
                                            :initk 0
                                            :kf inc
                                            :vf items)
                                 {:iteration true})]
           (is (= (scratch path items) (scratch path source)) kind)
           (is (= (count items) @pulls))))))))


(deftest discovery-replays-plain-iterables-without-reopening
  (let [batch (peek (shape-input :vector))]
    (doseq [rows [[] [{:id 1} {:id 2}]]]
      (let [opens (atom 0)
            items (reify
                   Iterable
                   (iterator [_]
                     (swap! opens inc)
                     (.iterator ^Iterable rows)))
            input (arrow/infer-batches {:batches (if (seq rows) [items] [items batch])})]
        (is (= 1 @opens))
        (if (seq rows)
          (is (= rows (vec (apply concat (:batches input)))))
          (is (= (stream/schema batch) (:columns input))))))))


(deftest discovery-and-sampling-share-one-traversal
  ;; Every pair of layout, declaration, list length and budget occurs once
  ;; for each spelling. Uneven cuts straddle both row thresholds.
  (doseq [[layout where n budget] [[:one :handle 199 1]
                                   [:one :reader 200 1024]
                                   [:one :batch 201 stream/byte-target]
                                   [:singletons :handle 200 stream/byte-target]
                                   [:singletons :reader 201 1]
                                   [:singletons :batch 199 1024]
                                   [:uneven :handle 201 1024]
                                   [:uneven :reader 199 stream/byte-target]
                                   [:uneven :batch 200 1]]
          physical                ["id" "external"]]
    (testing (str [layout where n budget physical])
      (let [columns  {:version 1
                      :fields  [{:key :id :name physical :type :int32}
                                {:key :tags :name "tags" :type :list :element {:type :string}}
                                {:key :other :name "other" :type :list :element {:type :string}}]}
            declared (stream/schema-meta {} columns)
            events   (atom [])
            pulled   (atom 0)
            values   (mapv str (range n))
            cell     #(eduction (map (fn [x] (swap! pulled inc) x)) (tf/single-use-input values))
            rows     (assoc (mapv #(hash-map :id %) (range 4098)) 0 {:id 0 :tags (cell) :other (cell)})
            batches  (case layout
                       :one [rows]
                       :singletons (mapv vector rows)
                       :uneven (mapv (fn [[a b]] (subvec rows a b))
                                     (partition 2 1 [0 199 200 201 4095 4096 4097 4098])))
            open     (tf/tracked-reader events
                                        (cond-> batches
                                          (= where :batch) (update 0 with-meta declared)))
            source   (stream/view #(cond-> (open) (= where :reader) (vary-meta merge declared))
                                  (when (= where :handle) declared))]
        (stream/with-cursor [cur source]
          (let [input  (arrow/batch-input cur)
                sample (with-redefs [stream/byte-target budget]
                         (stream/sample-batches (:batches input)))]
            (is (= columns (:columns input)))
            (is (<= 1 (count (:records sample)) 200))
            (when (= 1 budget) (is (= 2 @pulled)))
            (let [replayed (into [] cat (:batches sample))]
              (is (= 4098 (count replayed)))
              (is (true? (= (range 4098) (map :id replayed))))
              (is (= [true true] (mapv #(= values (vec (get (first replayed) %))) [:tags :other])))
              (is (= (* 2 n) @pulled)))))
        (is (= {:open 1 :read (count batches) :close 1} (frequencies @events)))
        (is (= [:open :close] [(first @events) (peek @events)]))))))


(defn- partition-rows [data size]
  (slicer/prep-dataset {:sequence data :apply [[:partition {:size size :as :group}]]}))


(deftest partitioned-lists-can-be-inspected-mapped-and-written
  (let [expected (mapv str (range 401))]
    (doseq [mode [:eager :streamed]
            kind [:lazy :managed :single-use]]
      (testing (str mode " " kind)
        (stream/with-resources
         (let [tags    (case kind
                         :lazy (map str (range 401))
                         :managed (stream/managed-seq #(map str (range 401)) {} nil)
                         :single-use (tf/single-use-input expected))
               batch   (ds/->dataset [{:id 1 :tags tags}])
               grouped (partition-rows (if (= mode :eager) batch [batch]) 100)
               inspect (fn [row] (vec (get-in row [:group 0 :tags])))
               reads   (atom [])
               mapped  (slicer/do-map-with grouped
                                           {:with (fn [row]
                                                    (swap! reads conj (inspect row) (inspect row))
                                                    {:measured (count (inspect row))})})
               output  (standalone (if (ds/dataset? mapped) [mapped] mapped))
               written (first (:rows output))]
           (is (= 1 (count (:rows output))))
           (is (= [401 401] (mapv count @reads)))
           (is (= 401 (:measured written)))
           (is (= 401 (count (inspect written))))
           (is (= [true true true] (mapv #(= expected %) (conj @reads (inspect written))))
               "Both inspections and the decoded output must retain all values in order")))))))


(deftest inference-sees-only-bounded-immutable-evidence
  (with-directory
   (fn [path]
     (doseq [sink [standalone (partial scratch path)]
             kind [:lazy :managed :single-use]]
       (let [seen      (atom 0)
             closed    (atom 0)
             read-item (fn [i] (swap! seen inc) (str i))
             tags      (case kind
                         :lazy (map read-item (range 401))
                         :managed (stream/managed-seq #(map read-item (range 401)) {} #(swap! closed inc))
                         :single-use (eduction (map read-item) (tf/single-use-input (range 401))))
             infer     schema/infer
             evidence  (atom nil)
             result    (with-redefs [schema/infer (fn [rows]
                                                    (let [xs (:tags (first rows))]
                                                      (reset! evidence [(vector? xs) (when (vector? xs) (count xs)) @seen]))
                                                    (infer rows))]
                         (sink [{:tags tags}]))]
         (is (= [true 200 (if (= kind :single-use) 200 224)] @evidence) kind)
         (is (= (mapv str (range 401)) (:tags (first (:rows result)))))
         (is (= 401 @seen))
         (is (= (if (= kind :managed) 1 0) @closed)))))))


(defn- eager-result [op data]
  (case op
    :order (slicer/do-order-by data {:by :id :comp compare})
    :concat (slicer/concat-dataset-seq data)
    :fold (slicer/do-fold-by data {:by :id :columns {:tags :first-value}})
    :group (slicer/do-group-by data {:by :id})))


(deftest aggregates-leave-unused-cells-unopened
  (doseq [mapped? [false true]
          op      [:stats :fold]]
    (stream/with-resources
     (let [reads   (volatile! 0)
           cell    (map #(do (vswap! reads inc) (str %)) (range 401))
           columns (schema/infer [{:id 1 :tags ["a"]}])
           source  (stream/view #(vector (ds/->dataset {:id [1] :tags [cell]})) (stream/schema-meta {} columns))
           data    (if mapped? (slicer/do-map-with source {:with (fn [_] {:unused nil})}) source)]
       (case op
         :stats (is (= {:total 1.0} (stats/calc-stats {:sequence data :metrics {:total [:sum :id]}})))
         :fold (is (= [1] (vec (:n (slicer/do-fold-by data {:by :id :columns {:n :row-count}}))))))
       (is (zero? @reads) [mapped? op])))))


(deftest reusable-cells-outlive-their-source
  (doseq [op        [:order :concat :fold :group :partition :mapper :rows]
          kind      [:lazy :once]
          declared? [true false]]
    (testing (str [op kind declared?])
      (stream/with-resources
       (let [events      (atom [])
             xs          (mapv str (range 401))
             seen        (volatile! 0)
             read-item   (fn [x]
                           (when (= :close (peek @events)) (throw (ex-info "Reader expired" {})))
                           (vswap! seen inc)
                           x)
             cell        (case kind
                           :lazy (map read-item xs)
                           :once (eduction (map read-item) (tf/single-use-input xs)))
             rows        [{:id 1 :tags cell}]
             declaration (when declared? (stream/schema-meta {} (schema/infer [{:id 1 :tags ["a"]}])))
             input       (if (= op :rows)
                           (stream/managed-seq (tf/tracked-reader events rows) declaration nil)
                           (stream/view (tf/tracked-reader events [(ds/->dataset rows)]) declaration))
             result      (case op
                           :partition (stream/with-cursor [cur (partition-rows input 1)]
                                        (get-in (first (stream/rows cur)) [:group 0 :tags]))
                           (:rows :mapper) (get-in (mapper/map-sequence {:sequence input} nil) [:current :tags])
                           (first (:tags (eager-result op input))))]
         (is (= [:open :read :close] @events))
         (is (= 401 @seen))
         (dotimes [_ 2] (is (= xs (vec result))))
         (is (= 401 @seen)))))))


(deftest partition-detaches-only-the-requested-group
  (let [expected (mapv str (range 401))
        columns  (schema/infer [{:tags ["x"]}])]
    (doseq [declared? [true false]]
      (let [counts (atom [0 0])
            closes (atom 0)
            cell   (fn [i] (eduction (map #(do (swap! counts update i inc) %)) (tf/single-use-input expected)))
            source (stream/view #(with-meta [(ds/->dataset {:tags [(cell 0) (cell 1)]})]
                                            {:collet/close (fn [] (swap! closes inc))})
                                (when declared? (stream/schema-meta {} columns)))]
        (stream/with-resources
         (let [grouped (partition-rows source 1)
               row     (stream/with-cursor [cur grouped] (first (stream/rows cur)))
               tags    (get-in row [:group 0 :tags])]
           (is (= [401 (if declared? 0 200)] @counts))
           (is (vector? tags))
           (is (= expected (vec tags)))
           (is (= expected (vec tags)))))
        (is (= 1 @closes))))))


(deftest partition-keeps-stable-values-and-detaches-late-cells
  (let [stable    ["x"]
        lazy-tags (map str (range 401))
        closes    (atom 0)
        tags      (stream/managed-seq #(map str (range 401)) {} #(swap! closes inc))
        expected  (mapv str (range 401))]
    (try
      (let [batch   (ds/->dataset {:tags (into (vec (repeat 199 stable))
                                               [lazy-tags (tf/single-use-input expected) tags])})
            grouped (partition-rows batch 202)
            group   (:group (first (ds/rows grouped)))]
        (is (identical? stable (:tags (first group))))
        (is (identical? lazy-tags (:tags (nth group 199))))
        (is (= 1 @closes))
        (doseq [i [200 201]]
          (let [xs (:tags (nth group i))]
            (is (vector? xs))
            (is (= expected (vec xs)))
            (is (= expected (vec xs))))))
      (finally (stream/close! tags)))))


(deftest discovery-releases-managed-cells-without-a-task
  (doseq [kind [:describe :eager :streamed]
          bad? [false true]]
    (let [closes (atom 0)
          reads  (atom 0)
          tags   (stream/managed-seq
                  #(map (fn [n] (swap! reads inc) (if (and bad? (= n 1)) 42 (str n))) (range 401))
                  {}
                  #(swap! closes inc))
          batch  (ds/->dataset {:tags [tags]})]
      (try
        (let [out (try
                    (case kind
                      :describe (arrow/infer-schema! batch)
                      :eager (partition-rows batch 1)
                      :streamed (stream/with-resources (first (stream/rows (partition-rows [batch] 1)))))
                    :ok
                    (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))]
          (is (= (if bad? :mixed-or-nested-list :ok) out) kind)
          (is (= 1 @closes) [kind bad?])
          (is (if (or bad? (= kind :describe)) (<= 200 @reads 224) (= 401 @reads))))
        (finally (stream/close! tags))))))


(deftest writers-measure-each-sampled-string-once
  (with-directory
   (fn [path]
     (doseq [sink    [standalone (partial scratch path)]
             mapped? [false true]
             n       [4 201]]
       (testing (str sink " mapped " mapped? " length " n)
         (let [values    (mapv #(str "é東京" %) (range n))
               lists     {:a values :b values}
               cells     (update-vals lists tf/single-use-input)
               input     (if mapped?
                           (slicer/do-map-with [(ds/->dataset {:id [1]})] {:with (constantly cells)})
                           [(assoc cells :id 1)])
               ;; Parquet independently measures the decoded physical rows.
               originals (java.util.IdentityHashMap.)
               _ (doseq [x values] (.put originals x true))
               measure   stream/estimated-bytes
               visits    (atom 0)
               result    (with-redefs [stream/estimated-bytes
                                       (fn [x]
                                         (when (.containsKey originals x) (swap! visits inc))
                                         (measure x))]
                           (sink input))]
           (is (= [(assoc lists :id 1)] (:rows result)))
           (is (= (* 2 (min 200 n)) @visits))))))))


(deftest two-sampled-columns-share-the-exact-byte-budget
  ;; The initial row reserves 56 bytes. The first list consumes 38
  ;; (8 + 3 × 10). At 114 bytes, two 11-byte items fit the second
  ;; sample up to and including the item crossing the remaining budget.
  (doseq [[budget lengths] [[1 [1 1]] [113 [3 1]] [114 [3 2]] [125 [3 3]]]]
    (let [row   {:a ["é" "é" "é"] :b ["東" "京" "駅"]}
          input (update-vals row tf/single-use-input)
          {:keys [records batches]} (with-redefs [stream/byte-target budget]
                                      (stream/sample-batches [[input]]))]
      (is (= lengths (mapv #(count (get (first records) %)) [:a :b])))
      (is (= row (update-vals (ffirst batches) vec)))
      (is (= row (update-vals (ffirst batches) vec))))))


(deftest equal-prefixes-keep-their-own-tails
  (with-directory
   (fn [path]
     (let [prefix (vec (repeat 200 "same"))
           row    {:a (conj prefix "a") :b (conj prefix "b")}]
       (doseq [sink   [standalone (partial scratch path)]
               budget [1 stream/byte-target]]
         (let [input  [(update-vals row tf/single-use-input)]
               output (with-redefs [stream/byte-target budget] (sink input))]
           (is (= [row] (:rows output)))))))))


(deftest pending-mapped-list-keeps-its-tail
  (with-directory
   (fn [path]
     (let [columns  (schema/infer [{:tags ["x"]}])
           expected (mapv str (range 401))]
       (doseq [sink [standalone (partial scratch path)]]
         (let [source (with-meta [(ds/->dataset {:tags [["first"]]}) (ds/->dataset {:tags [["last"]]})]
                                 (stream/schema-meta {} columns))
               mapped (slicer/do-map-with source
                                          {:with #(if (= ["last"] (:tags %))
                                                    {:tags (tf/single-use-input expected)}
                                                    {})})
               output (with-redefs [stream/byte-target 64] (sink mapped))]
           (is (= expected (:tags (last (:rows output)))))))))))


(deftest buffered-rows-never-return-truncated-cells
  (let [expected (mapv str (range 401))
        rows     (stream/buffered-rows! (fn [_] (is false "Unexpected flush"))
                                        {:first-limit 200 :sample? (constantly true)}
                                        (fn [append init]
                                          (append init {:tags (tf/single-use-input expected)})))]
    (is (= expected (vec (:tags (first rows)))))))


(defn- changed-lists [kind]
  (let [declared? (not= kind :new)
        columns   (schema/infer [(cond-> {:id 1} declared? (assoc :tags ["old"]))])
        batch     (fn [ids tags]
                    (ds/->dataset (cond-> {:id ids} declared? (assoc :tags (repeat (count ids) tags)))))
        source    (with-meta [(batch (range 200) ["old"]) (batch [200] [42])]
                             (stream/schema-meta {} columns))
        values    (tf/single-use-input ["ok" 42])]
    (slicer/do-map-with source
                        {:with (fn [{:keys [id]}]
                                 (cond
                                   (= kind :untouched) {:n 1}
                                   (= id 200) {:tags values}
                                   (= kind :late) {}
                                   :else {:tags ["ok"]}))})))


(defn- transform-groups [source size op]
  (let [groups (partition-rows source size)]
    (case op
      :select (slicer/do-select groups {:columns [:group]})
      :partition (partition-rows groups 2)
      :map (slicer/do-map-with groups {:with (fn [_] {:n 1})}))))


(deftest field-rules-survive-composed-transforms
  (with-directory
   (fn [path]
     (doseq [kind [:new :replaced :late :untouched]
             size [100 128]
             op   [:select :partition :map]
             sink [:standalone :scratch]]
       (testing (str [sink kind size op])
         (stream/with-resources
          (let [observed (try
                           (let [data  (transform-groups (changed-lists kind) size op)
                                 rows  (:rows (if (= sink :scratch) (scratch path data) (standalone data)))
                                 group (last rows)
                                 inner (if (= op :partition) (last (:group group)) group)]
                             (:tags (last (:group inner))))
                           (catch clojure.lang.ExceptionInfo e
                             (select-keys (ex-data e) [:reason :path])))]
            (is (= (if (= kind :untouched) ["42"] {:reason :mixed-values :path [:tags 1]})
                   observed))))))
     (testing "Explicit output columns allow conversion"
       (stream/with-resources
        (let [columns (schema/infer [{:tags ["x"]}])
              result  (scratch path (changed-lists :new) {:arrow-columns columns})]
          (is (= ["ok" "42"] (:tags (last (:rows result)))))))))))


(defn- late-replacement [tags calls]
  (let [columns (schema/infer [{:id 1 :tags ["t"] :display ["s"]}])
        batch   (fn [ids] (ds/->dataset {:id ids :tags (repeat (count ids) [42]) :display (repeat (count ids) [7])}))
        source  (with-meta [(batch (range 200)) (batch [200]) (batch [201])] (stream/schema-meta {} columns))]
    (slicer/do-map-with source
                        {:with (fn [{:keys [id]}]
                                 (swap! calls inc)
                                 (if (= id 200) {:tags tags} {}))})))


(deftest eager-operations-respect-mapped-batch-boundaries
  (doseq [op   [:concat :order :group :fold]
          bad? [false true]]
    (testing (str [op bad?])
      (stream/with-resources
       (let [calls  (atom 0)
             data   (late-replacement (tf/single-use-input ["ok" (if bad? 42 "yes")]) calls)
             result (try
                      (let [rows (:rows (standalone (eager-result op data)))]
                        (mapv :tags (sort-by :id rows)))
                      (catch clojure.lang.ExceptionInfo e (select-keys (ex-data e) [:reason :path])))]
         (is (if bad? (<= 201 @calls 202) (= 202 @calls)))
         (if bad?
           (is (= {:reason :mixed-values :path [:tags 1]} result))
           (is (= [["42"] ["ok" "yes"] ["42"]] (vec (take-last 3 result)))))))))
  (doseq [op [:concat :order :group]]
    (stream/with-resources
     (let [columns (schema/infer [{:id 1}])
           data    (with-meta [(ds/->dataset {:id [1]}) (ds/->dataset {:id [2]})] (stream/schema-meta {} columns))
           mapped  (slicer/do-map-with data {:with #(if (= 2 (:id %)) {:added 7} {})})
           rows    (:rows (standalone (eager-result op mapped)))]
       (is (= [nil 7] (mapv :added (sort-by :id rows))) (name op))))))


(deftest late-validation-leaves-values-alone
  (doseq [tags [["ok"] (tf/single-use-input ["ok"])]]
    (let [calls (atom 0)]
      (stream/with-cursor [cur (late-replacement tags calls)]
        (let [input (arrow/batch-input cur)
              cell  (first (:tags (second (:batches input))))]
          (is (true? (identical? tags cell)))
          (is (= ["ok"] (vec cell)))))))
  (testing "A declared list never takes validation instructions from its value"
    (let [columns (schema/infer [{:tags ["x"]}])
          tags    (with-meta [42] {:collet.arrow/strict? true})
          source  (with-meta [{:tags tags}] (stream/schema-meta {} columns))]
      (is (= [{:tags ["42"]}] (:rows (standalone source)))))))


(deftest late-validation-is-local-to-the-replaced-field-and-batch
  (with-directory
   (fn [path]
     (doseq [sink     [standalone (partial scratch path)]
             grouped? [false true]
             bad?     [false true]]
       (testing (str [grouped? bad?])
         (stream/with-resources
          (let [calls  (atom 0)
                closes (atom 0)
                reads  (atom 0)
                tags   (stream/managed-seq #(map (fn [x] (swap! reads inc) x) ["x" (if bad? 42 "y")]) {} #(swap! closes inc))
                data   (late-replacement tags calls)
                result (try (let [rows (:rows (sink (if grouped? (transform-groups data 128 :map) data)))]
                              (if grouped? (into [] (mapcat :group) rows) rows))
                            (catch clojure.lang.ExceptionInfo e (select-keys (ex-data e) [:reason :path])))]
            (is (= 1 @closes))
            (is (= 2 @reads))
            (if bad?
              (is (= {:reason :mixed-values :path [:tags 1]} result))
              (do
                (is (= 202 @calls))
                (is (= [["42"] ["x" "y"] ["42"]] (mapv :tags (take-last 3 result))))
                (is (every? #(= ["7"] (:display %)) result)))))))))))


(deftest partition-validates-late-values-before-losing-batch-boundaries
  (let [calls (atom 0)
        tags  (tf/single-use-input ["ok" 42])]
    (is (= {:reason :mixed-values :path [:tags 1]}
           (try (stream/with-cursor [cur (partition-rows (late-replacement tags calls) 128)]
                  (run! identity (stream/rows cur)))
                (catch clojure.lang.ExceptionInfo e (select-keys (ex-data e) [:reason :path])))))))


(deftest nested-rules-stay-private-at-handoff
  (with-directory
   (fn [path]
     (stream/with-resources
      (let [data     (fn [] (partition-rows [(ds/->dataset {:tags [["x"]] :name ["a"]})] 1))
            expected {:version 1
                      :fields  [{:key     :group
                                 :name    "group"
                                 :type    :list
                                 :element {:type :struct :fields (:fields (schema/infer [{:tags ["x"] :name "a"}]))}}]}
            result   (collet/handle-task-result :contract (data) {:use-arrow true :keep-result true})]
        (try
          (is (= expected (.-columns ^collet.runtime.ArrowTaskResult result)))
          (is (= (schema/normalize expected) (schema/normalize (stream/schema (collet/arrow->dataset result)))))
          (finally (stream/delete-file! (.-file ^collet.runtime.ArrowTaskResult result))))
        (let [out (runtime/scratch-output! path {} {:name :contract :keep-state true} (data))]
          (try
            (is (= (schema/normalize expected) (get-in out [:artifact :artifact/schema])))
            (is (= (schema/normalize expected) (stream/schema (runtime/read-scratch-output out))))
            (finally (runtime/close-scratch-output! out)))))))))


(deftest joined-group-keeps-its-child-rules-after-rename
  (stream/with-resources
   (let [batch  (ds/->dataset {:tags (conj (vec (repeat 200 ["ok"])) ["ok" 42])})
         groups (slicer/do-map-with (partition-rows [batch] 201) {:with (fn [_] {:id 1})})
         left   (with-meta [(ds/->dataset [{:id 1 :group "left"}])]
                           (stream/schema-meta {} (schema/infer [{:id 1 :group "left"}])))
         joined (slicer/do-join left {:with groups :source :id :target :id})]
     (is (some #(and (= :right.group (:key %)) (:nullable? %)) (:fields (stream/schema joined))))
     (is (= {:reason :mixed-values :path [:tags 1]}
            (try (standalone joined)
                 (catch clojure.lang.ExceptionInfo e (select-keys (ex-data e) [:reason :path]))))))))


(defn retained-lists [n]
  (ds/->dataset {:id [1] :tags [(tf/single-use-input (mapv str (range n)))]}))


(deftest retained-dataset-replays-after-publication
  (with-directory
   (fn [path]
     (let [ctx (collet/context {:data-dir path})]
       (try
         (doseq [n [2 401]]
           (let [pipeline (collet/compile-pipeline
                           {:name  :lookup-test
                            :tasks [{:name       :load
                                     :keep-state true
                                     :actions    [{:name   :item
                                                   :type   :custom
                                                   :fn     'collet.batch-contract-test/retained-lists
                                                   :params [n]}]}]})
                 run      (collet/start ctx pipeline {})]
             (is (= :done (:run/status @run)))
             (dotimes [_ 2]
               (let [value (:load run)]
                 (is (ds/dataset? value))
                 (is (= (mapv str (range n)) (vec (first (:tags value)))))))))
         (finally (collet/close ctx)))))))


(defn retained-group []
  (partition-rows (ds/->dataset {:tags [["x"]]}) 1))


(defn iterator-groups [scenario]
  (case scenario
    :late (late-replacement (tf/single-use-input ["ok" 42]) (atom 0))
    :nested (transform-groups (changed-lists :new) 128 :map)
    :valid (transform-groups [(ds/->dataset {:tags [(tf/single-use-input (mapv str (range 401)))]})] 128 :map)))


(deftest scheduled-iterator-retains-replay-and-validation
  (with-directory
   (fn [path]
     (let [ctx (collet/context {:data-dir path})]
       (try
         (doseq [scenario [:valid :nested :late]]
           (let [pipeline (collet/compile-pipeline
                           {:name  :group-iterator
                            :tasks [{:name       :load
                                     :keep-state true
                                     :setup      [{:name   :groups
                                                   :type   :custom
                                                   :fn     'collet.batch-contract-test/iterator-groups
                                                   :params [scenario]}]
                                     :actions    [{:name      :item
                                                   :type      :mapper
                                                   :selectors {'rows [:state :groups]}
                                                   :params    {:sequence 'rows}}]
                                     :iterator   {:next [:true? [:$mapper/has-next-item]]}
                                     :return     [:state :item :current]}]})
                 run      (collet/start ctx pipeline {})
                 {:run/keys [status error]} @run]
             (if (not= scenario :valid)
               (do (is (= :failed status))
                   (is (= :collet.error/arrow-schema-required (:code error)))
                   (is (re-find #"\[:tags 1\]" (str (:message error)))))
               (do
                 (is (= :done status) (str error))
                 (when (= :done status)
                   (let [value (:load run)]
                     (try
                       (is (= 1 (:version (stream/schema value))))
                       (dotimes [_ 2]
                         (is (= [{:n 1 :group [{:tags (mapv str (range 401))}]}]
                                (:rows (dataset-result value)))))
                       (finally (stream/close! value)))))))))
         (finally (collet/close ctx)))))))


(deftest retained-dataset-has-only-the-public-schema
  (with-directory
   (fn [path]
     (let [ctx (collet/context {:data-dir path})]
       (try
         (let [pipeline (collet/compile-pipeline
                         {:name  :group-contract
                          :tasks [{:name       :load
                                   :keep-state true
                                   :actions    [{:name   :group
                                                 :type   :custom
                                                 :fn     'collet.batch-contract-test/retained-group
                                                 :params []}]}]})
               run      (collet/start ctx pipeline {})]
           (is (= :done (:run/status @run)))
           (let [value (:load run)]
             (is (ds/dataset? value))
             (is (= (:fields (schema/infer [{:tags ["x"]}]))
                    (get-in (stream/schema value) [:fields 0 :element :fields])))
             (is (= ["x"] (get-in (first (:group value)) [0 :tags])))))
         (finally (collet/close ctx)))))))


(deftest direct-writers-release-managed-cells-without-a-task
  (with-directory
   (fn [path]
     (doseq [sink  [:standalone :scratch :iterator]
             index [1 301]]
       (let [closes (atom 0)
             tags   (stream/managed-seq
                     #(map (fn [i] (if (= i index) 42 (str i))) (range 401))
                     {}
                     #(swap! closes inc))
             rows   [{:tags tags}]]
         (try
           (testing (str [sink index])
             (is (thrown? clojure.lang.ExceptionInfo
                          (case sink
                            :standalone (standalone rows)
                            :scratch (scratch path rows)
                            :iterator (scratch path
                                               (with-meta (iteration #(when (zero? %) %) :initk 0 :kf inc :vf rows)
                                                          {:iteration true})))))
             (is (= 1 @closes)))
           (finally (stream/close! tags))))))))


(deftest abandoning-a-sample-closes-its-managed-tail
  (let [closes (atom 0)
        tags   (stream/managed-seq #(range 401) {} #(swap! closes inc))
        fail   (ex-info "consumer failed" {})]
    (try
      (is (identical? fail
                      (try (stream/with-cursor [cur [[{:tags tags}]]]
                             (arrow/infer-batches {:batches cur})
                             (is (zero? @closes))
                             (throw fail))
                           (catch Exception e e))))
      (is (= 1 @closes))
      (finally (stream/close! tags)))))


(deftest failing-list-cells-release-once-before-return
  (with-directory
   (fn [path]
     (doseq [sink                 [:standalone :scratch]
             inside?              [true false]
             [index reason field] [[1 :mixed-or-nested-list [:tags]]
                                   [301 :mixed-values [:tags 301]]]
             fail-close?          [false true]]
       (testing (str [sink inside? index fail-close?])
         (let [events        (atom [])
               failure       (ex-info "Cell close failed" {})
               make-cell     #(stream/managed-seq
                               (fn []
                                 (swap! events conj :open)
                                 (map (fn [i] (if (= i index) 42 (str i))) (range 401)))
                               {}
                               (fn []
                                 (swap! events conj :close)
                                 (when fail-close? (throw failure))))
               external      (when-not inside? (make-cell))
               parent-events (atom [])
               ;; Force construction in the task scope, outside reader setup.
               batches       [[{:tags (delay (or external (make-cell)))}] [{:id :next}]]
               parent        (stream/view (tf/tracked-reader parent-events batches) {})
               spills        (atom [])
               open          arrow/open-spill!]
           (try
             (stream/with-cursor [cur parent]
               (let [error (try
                             (with-redefs [arrow/open-spill! (fn [& args]
                                                               (let [spill (apply open args)]
                                                                 (swap! spills conj (:file spill))
                                                                 spill))]
                               (stream/with-resources
                                (let [data (update-in (first cur) [0 :tags] force)]
                                  (if (= sink :scratch) (scratch path data) (standalone data)))))
                             nil
                             (catch Exception e e))]
                 (is (= {:reason reason :path field} (select-keys (ex-data error) [:reason :path])))
                 (is (= [:open :close] @events))
                 (is (= (if fail-close? [true] [])
                        (mapv #(identical? failure %)
                              (some-> ^Throwable error
                                      .getSuppressed))))
                 (when (= index 301) (is (= 1 (count @spills))))
                 (is (not-any? #(.exists ^File %) @spills))
                 (is (= [{:id :next}] (first cur)))))
             (is (= [:open :read :read :close] @parent-events))
             (finally
              ;; Clean up the known leak only after recording the contract.
              (when external
                (try (stream/close! external)
                     (catch Exception e (when-not (identical? failure e) (throw e)))))))))))))
