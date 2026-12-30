(ns collet.schema
  "Logical field descriptions and the versioned schema grammar shared by Collet's readers and writers."
  (:require
   [malli.core :as m]
   [malli.transform :as mt]
   [tech.v3.dataset.utils :as ds.utils])
  (:import
   [clojure.lang BigInt MapEntry]
   [java.math BigDecimal BigInteger]
   [java.time Duration Instant LocalDate LocalDateTime LocalTime]
   [java.util Date UUID]))


(def schema-version 1)


(def scalar-types
  #{:boolean
    :uint8 :int8 :uint16 :int16 :uint32 :int32 :uint64 :int64
    :float32 :float64
    :epoch-days :local-date :local-time :local-date-time :local-date-time-nanos
    :time-nanoseconds :time-microseconds :time-milliseconds :time-seconds
    :duration :binary :string :uuid :text :encoded-text
    :instant :epoch-milliseconds :epoch-microseconds :epoch-nanoseconds})


(def ^:private decimal-max-precision
  ;; Arrow Decimal128/256 physical encodings cap precision at 38/76 digits.
  {128 38
   256 76})


(def ^:private map-key-descriptor
  {:type :string :nullable? false})


(def ^:private map-value-descriptor
  {:type :string :nullable? true})


(defn- class-name
  [value]
  (when (some? value)
    (.getName (class value))))


(defn- arrow-error!
  [type message data]
  (throw
   (ex-info message
            (assoc data :collet.error/type type))))


(defn invalid!
  [reason message]
  (arrow-error! :collet.error/arrow-invalid-schema
                message
                {:reason reason}))


(defn unsupported-date!
  [path value]
  (arrow-error!
   :collet.error/arrow-legacy-date
   (format "Legacy java.util.Date is not supported at %s." (pr-str path))
   {:path         path
    :reason       :legacy-java-util-date
    :actual-class (class-name value)
    :remediation  "Use Instant, LocalDate, LocalDateTime, or LocalTime."}))


(defn required!
  [path reason value]
  (arrow-error!
   :collet.error/arrow-schema-required
   (format "An explicit :arrow-columns schema is required at %s." (pr-str path))
   {:path         path
    :reason       reason
    :actual-class (or (class-name value) "nil")}))


(def ^:private schema-error-messages
  {:invalid-descriptor           "Arrow descriptor must be a keyword or map."
   :duplicate-field-name         "Arrow field names must be unique."
   :duplicate-field-key          "Arrow field keys must be unique."
   :invalid-map-key              "Arrow Map keys must be non-null UTF-8 strings."
   :invalid-map-value            "Arrow Map values must be nullable UTF-8 strings."
   :invalid-struct               "Arrow Struct requires an ordered :fields vector."
   :missing-list-element         "Arrow List requires :element."
   :invalid-fixed-size           "Arrow fixed-size list requires a positive :size."
   :invalid-fixed-size-element   "Arrow fixed-size lists currently require Float32 elements."
   :invalid-decimal-width        "Arrow decimal :bit-width must be 128 or 256."
   :invalid-decimal-scale        "Arrow decimal scale must be between zero and its precision."
   :invalid-decimal-logical-type "Arrow decimal logical type must be :big-integer when present."
   :invalid-big-integer-scale    "Logical BigInteger decimals require scale zero."
   :invalid-timezone             "Arrow timezone must be a string."
   :invalid-field-key            "Arrow field :key must be a keyword or string."
   :invalid-field-name           "Arrow field :name must be a string."
   :invalid-schema               "Arrow schema must be a map."
   :invalid-fields               "Arrow schema requires an ordered :fields vector."})


(defn- schema-error-message
  [reason value]
  (case reason
    :invalid-decimal-precision
    (format "Arrow decimal precision must be between 1 and %s."
            (get decimal-max-precision (:bit-width value)))

    :unsupported-type
    (format "Unsupported Arrow type %s." (pr-str (:type value)))

    :unsupported-schema-version
    (format "Unsupported Arrow schema version %s." (pr-str (:version value)))

    (get schema-error-messages reason)))


(defn- schema-rule
  ([reason predicate]
   (schema-rule reason nil nil predicate))
  ([reason path predicate]
   (schema-rule reason path nil predicate))
  ([reason path error-message predicate]
   (let [message    (or error-message
                        (get schema-error-messages reason)
                        #(schema-error-message reason %))
         properties (cond-> {::reason  reason
                             ::message message}
                      path (assoc :error/path path)
                      (string? message) (assoc :error/message message)
                      (fn? message) (assoc :error/fn
                                      (fn [{:keys [value]} _]
                                        (message value))))]
     [:fn properties predicate])))


(defn- field-values-unique?
  [field-key fields]
  (or (not (vector? fields))
      (= (count fields) (count (set (map field-key fields))))))


(defn- decode-descriptor-input
  [descriptor]
  (if (keyword? descriptor)
    {:type descriptor}
    descriptor))


(defn- decode-zoned-descriptor
  [descriptor]
  (assoc descriptor :timezone (or (:timezone descriptor) "UTC")))


(defn- decode-map-descriptor
  [descriptor]
  (assoc descriptor
    :key-type (or (:key-type descriptor) map-key-descriptor)
    :value-type (or (:value-type descriptor) map-value-descriptor)))


(defn- decimal-bit-width?
  [{:keys [bit-width]}]
  (contains? decimal-max-precision bit-width))


(defn- decimal-precision?
  [{:keys [bit-width precision]}]
  (if-let [max-precision (get decimal-max-precision bit-width)]
    (and (integer? precision)
         (pos? precision)
         (<= precision max-precision))
    true))


(defn- decimal-scale?
  [{:keys [precision scale] :as descriptor}]
  (if (and (decimal-bit-width? descriptor)
           (decimal-precision? descriptor))
    (and (integer? scale)
         (<= 0 scale precision))
    true))


(defn- decimal-logical-type?
  [{:keys [logical-type] :as descriptor}]
  (if (and (decimal-bit-width? descriptor)
           (decimal-precision? descriptor)
           (decimal-scale? descriptor))
    (or (nil? logical-type)
        (= logical-type :big-integer))
    true))


(defn- decimal-big-integer-scale?
  [{:keys [logical-type scale] :as descriptor}]
  (if (and (decimal-bit-width? descriptor)
           (decimal-precision? descriptor)
           (decimal-scale? descriptor)
           (decimal-logical-type? descriptor))
    (or (not= logical-type :big-integer)
        (= scale 0))
    true))


(def ^:private nullable-entry
  [:nullable? {:optional true}
   [:boolean
    {:default      true
     :decode/arrow boolean}]])


(defn- descriptor-map
  ([type entries]
   (descriptor-map type nil entries))
  ([type properties entries]
   (into (cond-> [:map]
           properties (conj properties))
         (concat [[:type [:= type]]
                  nullable-entry]
                 entries))))


(defn- zoned-descriptor-schema
  [type]
  [:and
   (descriptor-map type
                   {:decode/arrow {:enter decode-zoned-descriptor}}
                   [[:timezone {:optional true} :any]])
   (schema-rule :invalid-timezone
                [:timezone]
                #(string? (:timezone %)))])


(def ^:private scalar-descriptor-schema
  [:and
   [:map
    [:type {:optional true} :any]
    nullable-entry]
   (schema-rule :unsupported-type
                [:type]
                #(contains? scalar-types (:type %)))])


(def ^:private struct-descriptor-schema
  [:and
   (descriptor-map :struct
                   [[:fields {:optional true}
                     [:vector [:ref ::field]]]])
   (schema-rule :invalid-struct
                [:fields]
                #(vector? (:fields %)))
   (schema-rule :duplicate-field-name
                [:fields]
                #(field-values-unique? :name (:fields %)))
   (schema-rule :duplicate-field-key
                [:fields]
                #(field-values-unique? :key (:fields %)))])


(def ^:private map-descriptor-schema
  [:and
   (descriptor-map :map
                   {:decode/arrow {:enter decode-map-descriptor}}
                   [[:key-type {:optional true} [:ref ::descriptor]]
                    [:value-type {:optional true} [:ref ::descriptor]]])
   (schema-rule :invalid-map-key
                [:key-type]
                #(= map-key-descriptor
                    (select-keys (:key-type %) [:type :nullable?])))
   (schema-rule :invalid-map-value
                [:value-type]
                #(= map-value-descriptor
                    (select-keys (:value-type %) [:type :nullable?])))])


(def ^:private list-descriptor-schema
  [:and
   (descriptor-map :list
                   [[:element {:optional true} [:ref ::descriptor]]])
   (schema-rule :missing-list-element
                [:element]
                #(contains? % :element))])


(def ^:private fixed-size-list-descriptor-schema
  [:and
   (descriptor-map :fixed-size-list
                   [[:size {:optional true} :any]
                    [:element {:optional true} [:ref ::descriptor]]])
   (schema-rule :invalid-fixed-size
                [:size]
                #(and (integer? (:size %))
                      (pos? (:size %))))
   (schema-rule :invalid-fixed-size
                [:size]
                (format "Arrow fixed-size list :size must not exceed %s."
                        Integer/MAX_VALUE)
                #(or (not (and (integer? (:size %))
                               (pos? (:size %))))
                     (<= (:size %) Integer/MAX_VALUE)))
   (schema-rule :invalid-fixed-size-element
                [:element]
                #(= :float32 (get-in % [:element :type])))])


(def ^:private decimal-descriptor-schema
  [:and
   (descriptor-map :decimal
                   [[:bit-width {:optional true} :any]
                    [:precision {:optional true} :any]
                    [:scale {:optional true} :any]
                    [:logical-type {:optional true} :any]])
   (schema-rule :invalid-decimal-width [:bit-width] decimal-bit-width?)
   (schema-rule :invalid-decimal-precision [:precision] decimal-precision?)
   (schema-rule :invalid-decimal-scale [:scale] decimal-scale?)
   (schema-rule :invalid-decimal-logical-type [:logical-type] decimal-logical-type?)
   (schema-rule :invalid-big-integer-scale [:scale] decimal-big-integer-scale?)])


(def ^:private arrow-schema-registry
  {::descriptor-input
   [:and
    (schema-rule :invalid-descriptor #(or (keyword? %) (map? %)))
    [:or
     [:keyword {:decode/arrow decode-descriptor-input}]
     :map]]

   ::descriptor
   [:and
    [:ref ::descriptor-input]
    (into [:multi {:dispatch :type}]
          [[:struct struct-descriptor-schema]
           [:map map-descriptor-schema]
           [:list list-descriptor-schema]
           [:fixed-size-list fixed-size-list-descriptor-schema]
           [:decimal decimal-descriptor-schema]
           [:instant (zoned-descriptor-schema :instant)]
           [:epoch-milliseconds (zoned-descriptor-schema :epoch-milliseconds)]
           [:epoch-microseconds (zoned-descriptor-schema :epoch-microseconds)]
           [:epoch-nanoseconds (zoned-descriptor-schema :epoch-nanoseconds)]
           [::m/default scalar-descriptor-schema]])]

   ::field
   [:and
    [:ref ::descriptor]
    [:map
     [:key {:optional true} :any]
     [:name {:optional true} :any]]
    (schema-rule :invalid-field-key
                 [:key]
                 #(or (keyword? (:key %)) (string? (:key %))))
    (schema-rule :invalid-field-name
                 [:name]
                 #(string? (:name %)))]

   ::schema
   [:and
    (schema-rule :invalid-schema map?)
    (schema-rule :unsupported-schema-version
                 [:version]
                 #(= schema-version (:version %)))
    (schema-rule :invalid-fields
                 [:fields]
                 #(vector? (:fields %)))
    [:map
     [:version {:optional true}
      [:any
       {:default      schema-version
        :decode/arrow #(or % schema-version)}]]
     [:fields {:optional true}
      [:vector [:ref ::field]]]]
    (schema-rule :duplicate-field-name
                 [:fields]
                 #(field-values-unique? :name (:fields %)))
    (schema-rule :duplicate-field-key
                 [:fields]
                 #(field-values-unique? :key (:fields %)))]})


(defn- schema-reference
  [reference]
  [:schema {:registry arrow-schema-registry}
   [:ref reference]])


(def ^:private descriptor-schema
  (m/schema (schema-reference ::descriptor)))


(def ^:private field-schema
  (m/schema (schema-reference ::field)))


(def ^:private arrow-schema
  (m/schema (schema-reference ::schema)))


(def ^:private arrow-transformer
  (mt/transformer
   {:name :arrow}
   (mt/default-value-transformer {::mt/add-optional-keys true})))


(def ^:private decode-descriptor
  (m/decoder descriptor-schema arrow-transformer))


(def ^:private decode-field
  (m/decoder field-schema arrow-transformer))


(def ^:private decode-schema
  (m/decoder arrow-schema arrow-transformer))


(def ^:private explain-descriptor
  (m/explainer descriptor-schema))


(def ^:private explain-field
  (m/explainer field-schema))


(def ^:private explain-schema
  (m/explainer arrow-schema))


(defn- resolve-validation-property
  [property value]
  (if (fn? property)
    (property value)
    property))


(defn- explanation-schema-error
  [explanation]
  (some (fn [error]
          (let [properties (m/properties (:schema error))
                reason     (resolve-validation-property (::reason properties) (:value error))]
            (when reason
              {:reason  reason
               :message (resolve-validation-property (::message properties) (:value error))})))
        (:errors explanation)))


(defn- schema-error-from-explanation!
  [explanation]
  (if-let [{:keys [reason message]} (explanation-schema-error explanation)]
    (invalid! reason message)
    (invalid! :invalid-schema
              (schema-error-message :invalid-schema nil))))


(defn- normalize-with
  [decoder explainer value]
  (let [value (decoder value)]
    (if-let [explanation (explainer value)]
      (schema-error-from-explanation! explanation)
      value)))


(defn normalize-descriptor
  "Normalize a scalar or nested descriptor into the versioned Arrow schema form."
  [descriptor]
  (normalize-with decode-descriptor explain-descriptor descriptor))


(defn normalize-field
  "Normalize a named field descriptor. Struct fields use the same shape."
  [field]
  (normalize-with decode-field explain-field field))


(defn normalize
  "Validate a schema map and return its canonical, versioned EDN representation."
  [columns]
  (select-keys (normalize-with decode-schema explain-schema columns)
               [:version :fields]))


(def sample-limit 200)


(defn- scalar-inference
  [path value]
  (cond
    (instance? Date value)
    (unsupported-date! path value)

    (instance? Boolean value)
    {:type :boolean}

    (instance? Byte value)
    {:type :int8}

    (instance? Short value)
    {:type :int16}

    (instance? Integer value)
    {:type :int32}

    (instance? Long value)
    {:type :int64}

    (instance? Float value)
    {:type :float32}

    (instance? Double value)
    {:type :float64}

    (or (instance? BigInteger value)
        (instance? BigInt value)
        (instance? BigDecimal value))
    (required! path :decimal-or-big-integer value)

    (string? value)
    {:type :string}

    (instance? UUID value)
    {:type :uuid}

    (instance? LocalDate value)
    {:type :local-date}

    (instance? LocalTime value)
    {:type :local-time}

    (instance? LocalDateTime value)
    {:type :local-date-time}

    (instance? Instant value)
    {:type :instant :timezone "UTC"}

    (instance? Duration value)
    {:type :duration}

    (map? value)
    (required! path :struct-or-map value)

    (and (sequential? value) (not (string? value)))
    (let [item-path (conj path :item)
          items     (if (and (vector? value) (<= (count value) sample-limit))
                      value
                      (take sample-limit value))
          element   (reduce (fn [seen item]
                              (if (nil? item)
                                seen
                                (let [descriptor (scalar-inference item-path item)]
                                  (if (or (nil? seen) (= seen descriptor)) descriptor ::mixed))))
                            nil
                            items)]
      (when-not element
        (required! path :empty-or-all-null-list value))
      (when-not (contains? scalar-types (:type element))
        (required! path :mixed-or-nested-list value))
      {:type    :list
       :element (assoc element :nullable? true)})

    :else
    (required! path :unsupported-value value)))


(defn- infer-field
  [records key]
  (let [values      (keep #(when (contains? % key) (get % key)) records)
        descriptors (mapv #(scalar-inference [key] %) (remove nil? values))]
    (when (empty? descriptors)
      (required! [key] :all-null nil))
    (when (> (count (distinct descriptors)) 1)
      (required! [key] :mixed-values (first (remove nil? values))))
    (merge (first descriptors)
           {:key       key
            :name      (ds.utils/column-safe-name key)
            :nullable? true})))


(defn- ordered-field-keys
  "Distinct record keys in first-seen order."
  [records]
  (into [] (comp (mapcat keys) (distinct)) records))


(defn infer
  "Infer a logical schema from an already bounded sample of records."
  [records]
  (when (seq records)
    (when-not (every? map? records)
      (required! [] :non-record-result (first records)))
    (normalize {:version schema-version
                :fields  (mapv #(infer-field records %) (ordered-field-keys records))})))


(defn index
  "Index ordered field descriptions by their logical keys."
  [schema]
  (into {} (map (juxt :key identity)) (:fields schema)))


(defn per-schema
  "Reuse the most recent immutable description within a single traversal.
  Rebuild on change without retaining any batch or earlier schemas."
  [prepare]
  (let [previous (volatile! nil)]
    (fn [columns]
      (let [entry @previous]
        (if (and entry (identical? (key entry) columns))
          (val entry)
          (let [result (prepare columns)]
            (vreset! previous (MapEntry/create columns result))
            result))))))


(defn project
  "Project a description before validation, so unsupported fields can be dropped."
  [schema columns dropped]
  (let [ordered (if columns 
                  (keep (index schema) columns)
                  (:fields schema))]
    (->> ordered
         (filterv #(not (contains? dropped (:key %))))
         (assoc schema :fields))))


(defn reconcile
  "TMD merges row-map output into its input. Preserve the types of unchanged
  columns by identity, including all-null columns absent from sparse rows.
  A replaced column keeps its reserved name while the writer infers its type."
  [by-key input output]
  {::mapped? true
   :version  schema-version
   :fields   (mapv (fn [entry]
                     (let [k     (key entry)
                           field (by-key k)]
                       (cond
                         (and field (identical? (get input k) (val entry))) field
                         (:name field) {:key k :name (:name field)}
                         :else {:key k})))
                   output)})


(defn complete
  "Return only schemas that require no further inference."
  [schema]
  (when-not (::mapped? schema) schema))


(defn- string-field? [{:keys [type element]}]
  (or (= type :string) (and (= type :list) (= :string (:type element)))))


(defn- inferred-field [field]
  (if (string-field? field) (assoc field ::rule :inferred) field))


(defn inferred
  "Only inferred strings disallow the codec's normal string conversion."
  [columns]
  (if (some #(and (string-field? %) (not (::rule %))) (:fields columns))
    (update columns :fields #(mapv inferred-field %))
    columns))


(defn- public-field [field]
  (let [field (dissoc field ::rule)]
    (case (:type field)
      :struct (update field :fields #(mapv public-field %))
      (:list :fixed-size-list) (update field :element public-field)
      field)))


(defn public
  "Remove traversal rules once at the handoff boundary, including nested fields."
  [columns]
  (if (some #(or (::rule %) (#{:struct :list :fixed-size-list} (:type %))) (:fields columns))
    (update columns :fields #(mapv public-field %))
    columns))


(defn partition-schema [as {:keys [fields]}]
  {:version schema-version
   :fields  [{:key     as
              :name    (name as)
              :type    :list
              :element (if (seq fields) 
                         {:type :struct :fields fields}
                         {:type :map})}]})


(defn resolve-fields
  "Freeze a mapped schema using a bounded record sample. Preserve known
  descriptors verbatim and any physical name reserved for an inferred field."
  [fields records]
  {:version schema-version
   :fields  (mapv (fn [{:keys [key type name] :as field}]
                    (if type
                      field
                      (cond-> (inferred-field (infer-field records key))
                        name (assoc :name name))))
                  fields)})


(defn batch-columns
  "Return a batch-specific description only when a previously declared
  string field is replaced after freezing. Other batches keep their rules."
  [columns index hints]
  (let [changed (reduce (fn [keys {:keys [key type]}]
                          (let [field (index key)]
                            (if (or type (::rule field) (not (string-field? field)))
                              keys
                              (conj keys key))))
                        #{}
                        (:fields hints))]
    (when (seq changed)
      (assoc columns
        :fields (mapv #(if (changed (:key %)) (assoc % ::rule :replacement) %)
                      (:fields columns))))))


(defn replacement? [field]
  (= :replacement (::rule field)))


(defn apply-replacements
  "Apply only the local rule. Keep the writer's normalized types, names,
  nullability and prepared nested descriptors."
  [prepared columns]
  (let [fields (index columns)]
    (mapv (fn [field]
            (if (replacement? (fields (:key field)))
              (assoc field ::rule :replacement)
              field))
          prepared)))


(defn check-string! [field idx value]
  (when (and (some? value) (not (string? value)))
    (required! (cond-> [(:key field)] idx (conj idx)) :mixed-values value))
  value)
