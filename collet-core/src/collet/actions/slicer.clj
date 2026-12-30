(ns collet.actions.slicer
  (:require
   [collet.action :as action]
   [collet.actions.join :as join]
   [collet.arrow :as collet.arrow]
   [collet.conditions :as collet.conds]
   [collet.schema :as schema]
   [collet.select :as collet.select]
   [collet.stream :as stream]
   [collet.utils :as utils]
   [ham-fisted.api :as hamf]
   [tech.v3.dataset :as ds]
   [tech.v3.dataset.column :as ds.col]
   [tech.v3.dataset.join :as ds.join]
   [tech.v3.dataset.reductions :as ds.reduce]
   [tech.v3.dataset.utils :as ds.utils]
   [tech.v3.datatype :as dtype]
   [tech.v3.datatype.bitmap :as dtype.bitmap]
   [tech.v3.datatype.protocols :as dtype.proto])
  (:import [clojure.lang RT]))


(defn- empty-dataset [keys]
  (reduce #(assoc %1 %2 []) (ds/->dataset []) keys))


(defn- logical-meta [m columns]
  (stream/schema-meta (dissoc m :collet/close :rows-count ::stream/encoding) columns))


(defn- logical-batch [columns decode batch]
  (cond
    (and columns (zero? (ds/column-count batch))) (empty-dataset (map :key (:fields columns)))
    decode (decode batch)
    :else batch))


(defn- with-logical-batches [input needed consume]
  (stream/with-cursor [cursor input]
    (let [{:keys [columns physical? batches]} (stream/discover-batches cursor)
          ;; Project before sampling or detaching. A count must not open
          ;; unrelated list cells, even when a mapper added the column.
          columns  (if (and columns needed) (schema/project columns needed #{}) columns)
          decode   (when (and columns physical?) (collet.arrow/batch-decoder columns))
          prepare  (fn [batch]
                     (let [logical (logical-batch columns decode batch)]
                       (if (and needed
                                (not decode)
                                (not (.containsAll ^java.util.Set needed (.keySet ^java.util.Map logical))))
                         (ds/select-columns logical (filterv needed (ds/column-names logical)))
                         logical)))
          resolved (collet.arrow/eager-input {:columns columns :batches (map prepare batches)})]
      (consume (map stream/detach-batch (:batches resolved)) (:columns resolved)))))


(defn concat-dataset-seq
  "Combine logical batches, optionally projecting to a set of needed keys."
  ([dataset-seq]
   (concat-dataset-seq dataset-seq nil))
  ([dataset-seq needed]
   (with-logical-batches
    dataset-seq
    needed
    (fn [batches columns]
      (vary-meta (or (apply utils/parallel-concat (seq batches))
                     (empty-dataset (map :key (:fields columns))))
                 logical-meta
                 columns)))))


(defn- in-memory-join
  [dataset {:keys [with cat? source target]}]
  (let [join-ds        (utils/make-dataset with {:cat? cat?})
        source-key     (if (or (keyword? source) (string? source))
                         source
                         :_collet_join_source)
        left-ds        (if (= source-key :_collet_join_source)
                         (ds/row-map dataset
                                     #(hash-map source-key (collet.select/select source %)))
                         dataset)
        target-key     (if (or (keyword? target) (string? target))
                         target
                         :_collet_join_target)
        right-ds       (if (= target-key :_collet_join_target)
                         (ds/row-map join-ds
                                     #(hash-map target-key (collet.select/select target %)))
                         join-ds)
        helper-columns (cond-> []
                         (= source-key :_collet_join_source)
                         (conj source-key)
                         (= target-key :_collet_join_target)
                         (conj target-key))
        joined-ds      (ds.join/left-join
                        [source-key target-key]
                        left-ds
                        right-ds)]
    (apply dissoc joined-ds helper-columns)))


(defn- strict-dataset-join [dataset options]
  (let [batches (join/join dataset options)
        columns (stream/schema batches)]
    (try
      (vary-meta (or (apply ds/concat-copying (seq batches))
                     (reduce #(assoc %1 (:key %2) []) (ds/->dataset []) (:fields columns)))
                 stream/schema-meta
                 columns)
      (finally (stream/close! batches)))))


(defn do-join [dataset {:keys [with strict] :as options}]
  (let [dataset (stream/writer-input dataset)
        with    (stream/writer-input with)
        options (assoc options :with with)]
    (cond
      (or (utils/ds-seq? dataset) (utils/ds-seq? with)) (join/join dataset options)
      strict (strict-dataset-join dataset options)
      :else (in-memory-join dataset options))))


(defn prep-column
  [{:keys [rollup rollup-except column-name target-columns]} column]
  (let [column-name (or column-name (ds.col/column-name column))
        length      (dtype/ecount column)
        missing     (ds.col/missing column)
        column'     (if (and (pos? length) (seq missing))
                      (let [not-missing (-> (range length)
                                            (dtype.bitmap/->bitmap)
                                            (dtype.proto/set-and-not missing))]
                        (ds.col/select column not-missing))
                      ;; return the original column if there are no missing values
                      column)
        unique      (ds.col/unique column')
        take-one?   (or (contains? target-columns column-name)
                        (and (= (count unique) 1)
                             (or (= rollup :all)
                                 (and (set? rollup)
                                      (if rollup-except
                                        (not (contains? rollup column-name))
                                        (contains? rollup column-name))))))
       ]
    (if take-one? (first unique) (vec column'))))


(defn vector-reducer
  "Create a reducer that adds all values into a vector."
  [column-name]
  (ds.reduce/reducer
   column-name
   (fn [] [])
   (fn [acc val] (conj acc val))
   (fn [acc1 acc2] (into acc1 acc2))
   identity))


(defn ->agg-columns
  ([columns]
   (->agg-columns columns {}))

  ([columns options]
   (into {}
         (map (fn [[k v]]
                (let [[rf-func rf-col] (if (sequential? v) v [v k])
                      reducer          (case rf-func
                                         :values (vector-reducer rf-col)
                                         :distinct (ds.reduce/distinct
                                                    rf-col
                                                    #(prep-column (assoc options :column-name rf-col) %))
                                         :count-distinct (ds.reduce/count-distinct rf-col)
                                         :first-value (ds.reduce/first-value rf-col)
                                         :row-count (ds.reduce/row-count)
                                         :mean (ds.reduce/mean rf-col)
                                         :sum (ds.reduce/sum rf-col))]
                  [k reducer])))
         columns)))


(defn- output-schema [columns dataset field-for]
  (when columns
    (let [index  (schema/index columns)
          fields (mapv (fn [k]
                         (let [field (field-for index k)]
                           (cond
                             (nil? (:type field)) {:key k}
                             (= k (:key field)) field
                             :else (assoc field
                                     :key k
                                     :name (ds.utils/column-safe-name k)))))
                       (ds/column-names dataset))]
      (cond-> {:version schema/schema-version :fields fields}
        (not-every? :type fields) (assoc ::schema/mapped? true)))))


(defn- fold-field [reducers targets rollup index k]
  (let [op               (get reducers k)
        [reducer source] (if (sequential? op) op [op k])
        field            (index source)]
    (case reducer
      (:count-distinct :row-count) {:type :int64}
      (:sum :mean) {:type :float64}
      :first-value field
      (:values :distinct)
      (cond
        (and (= reducer :distinct) (targets source)) field
        ;; Rollup may turn a singleton list into a scalar.
        (and (= reducer :distinct) (not= rollup :none)) nil
        (:type field) {:type :list :element (dissoc field :key :name)}))))


(defn do-fold-by
  "Fold dataset by the provided columns"
  [dataset {:keys [by rollup rollup-except columns]}]
  (let [rollup       (cond (true? rollup) :all
                           (sequential? rollup) (set rollup)
                           :else :none)
        targets      (if (sequential? by) (set by) #{by})
        reducers     (merge (zipmap targets (repeat :distinct)) columns)
        needed       (reduce-kv (fn [ks k op]
                                  (let [[kind source] (if (sequential? op) op [op k])]
                                    (if (= kind :row-count) ks (conj ks source))))
                                targets
                                columns)
        aggregations (->agg-columns reducers {:rollup rollup :rollup-except rollup-except :target-columns targets})]
    (with-logical-batches
     dataset
     needed
     (fn [batches description]
       (let [result (ds.reduce/group-by-column-agg by aggregations batches)
             ;; TMD returns a missing-column marker when no rows reached a reducer.
             result (if (ds/dataset? result) result (empty-dataset (keys aggregations)))]
         (vary-meta result logical-meta (output-schema description result (partial fold-field reducers targets rollup))))))))


(defn- flatten-batch [dataset f-key f-path]
  (ds/row-mapcat
   dataset
   (fn [row]
     ;; row-mapcat also copies the original columns into every output row.
     (let [stable  (stream/detach-row row)
           updates (if (identical? stable row) {} stable)
           value   (collet.select/select f-path stable)]
       (if (sequential? value)
         (if-let [items (seq value)]
           (map #(assoc updates f-key %) items)
           [(assoc updates f-key nil)])
         [(assoc updates f-key (not-empty value))])))))


(defn- transform-batches [dataset describe prepare]
  (if (utils/ds-seq? dataset)
    (stream/derive-batches dataset describe prepare)
    ((prepare (meta dataset)) dataset)))


(defn- input-meta [reader batch]
  (if (stream/metadata-schema reader) reader (meta batch)))


(defn- transform-logical [dataset describe transform]
  (transform-batches
   dataset
   describe
   (fn [reader]
     (let [decoder     (schema/per-schema collet.arrow/batch-decoder)
           apply-batch (transform)]
       (fn [batch]
         (let [m       (input-meta reader batch)
               columns (stream/metadata-schema m)
               decode  (when (and columns (= :physical (::stream/encoding m))) (decoder columns))]
           (apply-batch (logical-batch columns decode batch) columns (some? decode))))))))


(defn- transform-rows [dataset transform preserve?]
  (transform-logical
   dataset
   #(logical-meta % (when preserve? (stream/metadata-schema %)))
   (fn []
     (fn [batch columns _]
       (vary-meta (transform batch) logical-meta (when preserve? columns))))))


(defn do-flatten [dataset {:keys [by]}]
  (let [[f-key f-path] (first by)]
    (transform-rows dataset #(flatten-batch % f-key f-path) false)))


(defn grouper
  [dataset by]
  (if (sequential? by)
    (ds/group-by dataset #(collet.select/select by %))
    (ds/group-by-column dataset by)))


(defn do-group-by
  [dataset
   {:keys [by join-groups group-col]
    :or   {join-groups true group-col :_group_by_key}}]
  (with-logical-batches
   dataset
   nil
   (fn [batches columns]
     (let [groups (or (apply hamf/merge-with ds/concat-inplace (map #(grouper % by) batches))
                      (hamf/linked-hashmap))]
       (if join-groups
         (let [rows   (map (fn [[k d]] (assoc d group-col k)) groups)
               result (or (apply utils/parallel-concat rows)
                          (empty-dataset (conj (mapv :key (:fields columns)) group-col)))
               shape  (output-schema columns result (fn [index k] (index (if (= group-col k) by k))))]
           (vary-meta result logical-meta shape))
         (if columns
           (hamf/update-vals groups #(vary-meta % logical-meta columns))
           groups))))))


(defn filterer
  [dataset by predicate]
  (if (sequential? by)
    (ds/filter dataset (collet.conds/compile-conditions by))
    (ds/filter-column dataset by predicate)))


(defn do-filter [dataset {:keys [by predicate]}]
  (transform-rows dataset #(filterer % by predicate) true))


(defn do-order-by [dataset {:keys [by comp]}]
  (let [data (if (or (utils/ds-seq? dataset) (stream/physical? dataset) (zero? (ds/column-count dataset)))
               (concat-dataset-seq dataset)
               (stream/detach-batch dataset))]
    (cond
      (zero? (ds/row-count data)) data
      (sequential? by) (ds/sort-by data #(collet.select/select by %) comp)
      :else (ds/sort-by-column data by comp))))


(defn- select-columns [batch columns drop-cols decode]
  (if decode
    ;; The decoder was prepared for the projection alone.
    (decode batch)
    (let [selected (if (and columns (zero? (ds/row-count batch)) (::schema/mapped? (stream/schema batch)))
                     (filterv #(contains? batch %) columns)
                     columns)]
      (cond-> batch
        (some? selected) (ds/select-columns selected)
        (some? drop-cols) (ds/drop-columns drop-cols)))))


(defn- row-window
  "Translate ascending positions in the whole input to positions in the
  next batch. Each traversal needs its own window."
  [positions]
  (let [offset    (volatile! 0)
        remaining (volatile! (seq positions))]
    {:take!     (fn [n]
                  (let [start (long @offset)
                        end   (+ start (long n))]
                    (vreset! offset end)
                    (loop [xs    @remaining
                           local (transient [])]
                      (if (and xs (< (long (first xs)) end))
                        (recur (next xs) (conj! local (- (long (first xs)) start)))
                        (do (vreset! remaining xs)
                            (persistent! local))))))
     :complete! (fn []
                  (when-let [xs @remaining]
                    (throw (ex-info "Selected row is out of range."
                                    {:row (first xs) :row-count @offset}))))}))


(defn- select-window [batch keep-window drop-window]
  (let [n       (ds/row-count batch)
        kept    (when keep-window ((:take! keep-window) n))
        ;; Dropped positions refer to the selected rows, as for a single dataset.
        dropped (when drop-window ((:take! drop-window) (if kept (count kept) n)))]
    (cond-> batch
      (and kept (not= n (count kept))) (ds/select-rows kept)
      (seq dropped) (ds/drop-rows dropped))))


(defn- batch-selector
  "Prepare row selection for one traversal of a batched input or one dataset."
  [batched? rows drop-rows]
  (if-not batched?
    (fn [batch]
      (cond-> batch
        (some? rows) (ds/select-rows rows)
        (some? drop-rows) (ds/drop-rows drop-rows)))
    (let [keep-window (when rows (row-window rows))
          drop-window (when drop-rows (row-window drop-rows))]
      (cond-> (if (or rows drop-rows) #(select-window % keep-window drop-window) identity)
        rows (with-meta {::stream/finish (:complete! keep-window)})))))


(defn- select-batches [dataset {:keys [columns rows drop-cols drop-rows]}]
  (let [batched? (utils/ds-seq? dataset)
        dropped  (set drop-cols)
        project  #(if (or columns drop-cols) (schema/project % columns dropped) %)
        aliases? (fn [m]
                   (and (= :physical (::stream/encoding m))
                        (collet.arrow/aliased? (stream/metadata-schema m))))
        describe (fn [m shape encoding]
                   (cond-> (dissoc m :collet/close)
                     (or rows drop-rows) (dissoc :rows-count)
                     shape (assoc ::stream/encoding (or encoding :logical))
                     shape (stream/schema-meta shape)))]
    (transform-batches
     dataset
     #(describe %
                (some-> (stream/metadata-schema %)
                        project)
                (when-not (aliases? %) (::stream/encoding %)))
     (fn [reader]
       (let [projection  (schema/per-schema project)
             decoder     (schema/per-schema collet.arrow/batch-decoder)
             select-rows (batch-selector batched? rows drop-rows)]
         (with-meta
           (fn [batch]
             (let [m      (input-meta reader batch)
                   shape  (some-> (stream/metadata-schema m)
                                  projection)
                   decode (when (aliases? m) (decoder shape))
                   result (select-rows (select-columns batch columns drop-cols decode))]
               (with-meta result (describe (meta result) shape (when-not decode (::stream/encoding m))))))
           (meta select-rows)))))))


(defn- release-empty [batch]
  ;; An empty selection still references all the columns of its source.
  (if (zero? (ds/row-count batch))
    (with-meta (empty-dataset (ds/column-names batch))
               (select-keys (meta batch) [::schema/schema ::stream/encoding]))
    batch))


(defn- select-unordered [dataset {:keys [rows drop-rows] :as args}]
  ;; Only batches with a selected row are held, so the request bounds them.
  (let [positions (vec (sort (distinct rows)))
        rank      (zipmap positions (range))
        selected  (select-batches dataset (-> args (assoc :rows positions) (dissoc :drop-rows)))
        combined  (concat-dataset-seq (stream/derive-batches selected identity (constantly release-empty)))]
    (cond-> (ds/select-rows combined (mapv rank rows))
      drop-rows (ds/drop-rows drop-rows))))


(defn do-select
  "Project columns and select rows. Row positions count across the whole
  input, so batch boundaries never change the result."
  [dataset {:keys [rows drop-rows] :as args}]
  (if (utils/ds-seq? dataset)
    (let [args (cond-> args drop-rows (assoc :drop-rows (vec (sort (distinct drop-rows)))))]
      (when-let [row (some #(when (neg? %) %) (concat rows drop-rows))]
        (throw (ex-info "Row positions must not be negative." {:row row})))
      (if (or (empty? rows) (apply < rows))
        (select-batches dataset args)
        (select-unordered dataset args)))
    (select-batches dataset args)))


(defn- map-batch [f index batch columns physical?]
  (let [result (if physical?
                 (ds/row-map batch f {:nil-missing? true})
                 (ds/row-map batch f))]
    (if columns
      (let [shape (schema/reconcile (index columns) batch result)]
        (with-meta result (stream/schema-meta (dissoc (meta result) ::stream/encoding :collet/close) shape)))
      result)))


(defn do-map-with
  [dataset {:keys [with args as-dataset?] :or {as-dataset? false}}]
  (let [f (if args #(apply with % args) with)]
    (if (or (ds/dataset? dataset) (utils/ds-seq? dataset))
      (transform-logical dataset stream/without-schema #(partial map-batch f (schema/per-schema schema/index)))
      (cond-> (map f dataset)
        as-dataset? (ds/->dataset)))))


(defn- detach-fields [samples fields row]
  (reduce (fn [row {:keys [key] :as field}]
            (let [xs       (get row key)
                  detached (if (schema/replacement? field)
                             (stream/detach-replacement samples field xs)
                             (stream/detach-list samples xs))]
              (if (identical? xs detached) row (assoc row key detached))))
          row
          fields))


(defn- group-fields [columns]
  (seq (filter #(or (#{:list :fixed-size-list} (:type %)) (schema/replacement? %))
               (:fields columns))))


(defn- partition-groups [size as input]
  (let [samples    (stream/list-samples)
        {:keys [columns physical? batches]} (collet.arrow/infer-batches input samples)
        decode     (collet.arrow/input-decoder columns physical?)
        fields     (when-not decode (group-fields columns))
        batch-rows (fn [batch]
                     (let [fields (if-let [late (stream/replacement-schema batch)]
                                    (group-fields late)
                                    fields)
                           rows   (ds/rows batch)]
                       (if fields
                         (eduction (map (partial detach-fields samples fields)) rows)
                         rows)))
        rows       (stream/rows batches batch-rows)]
    [(schema/partition-schema as columns)
     (partitionv-all size (cond->> rows decode (map decode)))]))


(defn- partition-reader [data size as]
  ;; The child scope owns the parent cursor. Inference and grouping share
  ;; one lazy row sequence so the sampled prefix is replayed exactly once.
  (let [cursor         (stream/open-scoped-cursor data)
        [shape groups] (partition-groups size as (stream/discover-batches cursor))
        batch          (fn [group]
                         (vary-meta (ds/->dataset {as [group]}) stream/schema-meta shape))]
    ;; The parent cursor is already registered in the reader scope.
    ;; A second close hook on the iterable would pin the head of groups.
    (with-meta (reify
                Iterable
                (iterator [_] (RT/iter (map batch groups))))
               (stream/schema-meta {} shape))))


(defn- do-partition [data {:keys [size as] :or {as :items}}]
  (when-not (pos-int? size)
    (throw (ex-info "Partition size must be positive." {:path [:size]})))
  (if (utils/ds-seq? data)
    (let [columns (schema/complete (stream/schema data))
          n       (:rows-count (meta data))]
      (stream/managed-view
       #(partition-reader data size as)
       (cond-> {}
         columns (stream/schema-meta (schema/partition-schema as columns))
         n (assoc :rows-count (quot (+' n (dec size)) size)))))
    (stream/with-resources
     (let [[shape groups] (partition-groups size
                                            as
                                            {:columns   (stream/schema data)
                                             :physical? (stream/physical? data)
                                             :batches   [data]})]
       (vary-meta (ds/->dataset {as (vec groups)}) stream/schema-meta shape)))))


(def slicer-params-spec
  [:schema
   {:registry
    {::simple-value   [:or :keyword :string :int]
     ::simple-or-path [:or ::simple-value collet.select/select-path]
     ::flatten        [:tuple [:= :flatten]
                       [:map
                        [:by [:map-of ::simple-value collet.select/select-path]]]]
     ::partition      [:tuple [:= :partition]
                       [:map [:size pos-int?] [:as {:optional true} :keyword]]]
     ::group          [:tuple [:= :group]
                       [:map
                        [:by ::simple-or-path]
                        [:join-groups {:optional true} :boolean]
                        [:group-col {:optional true} ::simple-value]]]
     ::join           [:tuple [:= :join]
                       [:map
                        [:with [:or utils/dataset? [:fn sequential?]]]
                        [:source ::simple-or-path]
                        [:target ::simple-or-path]
                        [:strict {:optional true} [:map [:source-hash ::simple-or-path] [:target-hash ::simple-or-path]]]
                        [:cat? {:optional true} :boolean]]]
     ::fold           [:tuple [:= :fold]
                       [:map
                        [:by [:or ::simple-value [:sequential ::simple-value]]]
                        [:columns {:optional true}
                         [:map-of ::simple-value
                          [:or
                           [:enum :values :distinct :count-distinct :first-value :row-count :mean :sum]
                           [:tuple [:enum :values :distinct :count-distinct :first-value :row-count :mean :sum] ::simple-value]]]]
                        [:rollup {:optional true} [:or :boolean [:sequential ::simple-value]]]
                        [:rollup-except {:optional true} :boolean]]]
     ::filter         [:tuple [:= :filter]
                       [:map
                        [:by [:or ::simple-value collet.conds/condition?]]
                        [:predicate [:or fn? set?]]]]
     ::order          [:tuple [:= :order]
                       [:map
                        [:by ::simple-or-path]
                        [:comp fn?]]]
     ::select         [:tuple [:= :select]
                       [:map
                        [:columns {:optional true} [:sequential ::simple-value]]
                        [:drop-cols {:optional true} [:sequential ::simple-value]]
                        [:rows {:optional true} [:sequential :int]]
                        [:drop-rows {:optional true} [:sequential :int]]]]
     ::map            [:tuple [:= :map]
                       [:map
                        [:with [:or fn? list?]]
                        [:as-dataset? {:optional true} :boolean]]]}}
   [:map
    [:sequence [:or utils/dataset? [:fn sequential?]]]
    [:cat? {:optional true} :boolean]
    [:apply {:optional true}
     [:+ [:or ::flatten ::partition ::group ::join ::fold ::filter ::order ::select ::map]]]]])


(defn prep-dataset
  "Creates a dataset from the provided sequence.
   Can modify the dataset shape by applying flatten-by, group-by and join-with options."
  {:malli/schema [:=> [:cat slicer-params-spec]
                  [:or utils/linked-hash-map? utils/dataset? [:fn sequential?]]]}
  [{:keys [apply cat? parse] data :sequence}]
  (let [dataset (utils/make-dataset (stream/writer-input data) {:cat? cat? :parse parse})]
    (reduce
     (fn [d [op args]]
       (case op
         :flatten (do-flatten d args)
         :partition (do-partition d args)
         :group (do-group-by d args)
         :join (do-join d args)
         :fold (do-fold-by d args)
         :filter (do-filter d args)
         :order (do-order-by d args)
         :select (do-select d args)
         :map (do-map-with d args)
         d))
     dataset
     apply)))


(action/defaction slicer
  "Filter, select, group, join, order, or transform rows"
  {::action/type      :slicer
   ::action/catalogue {:tags [:filter :aggregate :sum :daily :totals :group :transform :select :sort]
                       :params-schema
                       [:schema
                        {:registry
                         {:column  [:or :keyword :string :int]
                          :path    [:or :keyword :string :int [:vector :any]]
                          :reducer [:enum :values :distinct :count-distinct :first-value :row-count :mean :sum]}}
                        [:map
                         [:sequence :any]
                         [:cat? {:optional true} :boolean]
                         [:parse {:optional true} :map]
                         [:apply
                          {:optional true}
                          [:sequential
                           [:or
                            [:tuple [:= :flatten] [:map [:by [:map-of :column [:vector :any]]]]]
                            [:tuple [:= :partition] [:map [:size [:int {:min 1}]] [:as {:optional true} :keyword]]]
                            [:tuple
                             [:= :group]
                             [:map
                              [:by :path]
                              [:join-groups {:optional true} :boolean]
                              [:group-col {:optional true} :column]]]
                            [:tuple
                             [:= :join]
                             [:map
                              [:with :any]
                              [:source :path]
                              [:target :path]
                              [:strict {:optional true} [:map [:source-hash :path] [:target-hash :path]]]
                              [:cat? {:optional true} :boolean]]]
                            [:tuple
                             [:= :fold]
                             [:map
                              [:by [:or :column [:sequential :column]]]
                              [:columns
                               {:optional true}
                               [:map-of :column [:or :reducer [:tuple :reducer :column]]]]
                              [:rollup {:optional true} [:or :boolean [:sequential :column]]]
                              [:rollup-except {:optional true} :boolean]]]
                            [:tuple [:= :filter] [:map [:by :any] [:predicate :any]]]
                            [:tuple [:= :order] [:map [:by :path] [:comp :any]]]
                            [:tuple
                             [:= :select]
                             [:map
                              [:columns {:optional true} [:sequential :column]]
                              [:drop-cols {:optional true} [:sequential :column]]
                              [:rows {:optional true} [:sequential :int]]
                              [:drop-rows {:optional true} [:sequential :int]]]]
                            [:tuple [:= :map] [:map [:with :any] [:as-dataset? {:optional true} :boolean]]]]]]]]
                       :effects "depends on supplied functions"
                       :notes
                       "Partition and join return dataset batches for batch inputs. Use :strict {:source-hash ... :target-hash ...} to validate both full inputs before consuming joined rows."
                       :example
                       {:name :slice :params {:sequence [{:paid true}] :apply [[:select {:columns [:paid]}]]}}
                       :output-representation "Dataset or dataset batches; use slicer/mapper for row processing."
                       :input-representation "Rows, a dataset, or dataset batches; callbacks receive rows."}}
  [params]
  (prep-dataset params))
