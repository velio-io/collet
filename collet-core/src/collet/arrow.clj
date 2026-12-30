(ns collet.arrow
  (:require
   [clojure.core.protocols :as clj-proto]
   [collet.schema :as schema]
   [collet.stream :as stream]
   [tech.v3.dataset :as ds]
   [tech.v3.datatype :as dtype]
   [tech.v3.datatype.casting :as casting]
   [tech.v3.libs.arrow :as arrow])
  (:import
   [clojure.lang BigInt ExceptionInfo]
   [java.io Closeable File FileOutputStream]
   [java.lang.ref Reference]
   [java.math BigDecimal BigInteger RoundingMode]
   [java.nio ByteBuffer]
   [java.nio.channels FileChannel SeekableByteChannel]
   [java.nio.charset StandardCharsets]
   [java.nio.file OpenOption Path Paths StandardOpenOption]
   [java.time Duration Instant LocalDate LocalDateTime LocalTime ZoneOffset]
   [java.util Date LinkedHashMap UUID]
   [org.apache.arrow.memory RootAllocator]
   [org.apache.arrow.vector
    BigIntVector BitVector DateDayVector Decimal256Vector DecimalVector DurationVector FieldVector FixedSizeBinaryVector Float4Vector
    Float8Vector IntVector SmallIntVector TimeMicroVector TimeMilliVector TimeNanoVector TimeSecVector
    TimeStampMicroVector TimeStampNanoVector TimeStampVector TinyIntVector UInt1Vector UInt2Vector UInt4Vector
    UInt8Vector VarBinaryVector VarCharVector VectorSchemaRoot]
   [org.apache.arrow.vector.complex FixedSizeListVector ListVector MapVector StructVector]
   [org.apache.arrow.vector.holders NullableDurationHolder]
   [org.apache.arrow.vector.ipc ArrowFileReader ArrowFileWriter ArrowReader]
   [org.apache.arrow.vector.types DateUnit FloatingPointPrecision TimeUnit Types]
   [org.apache.arrow.vector.types.pojo
    ArrowType ArrowType$Binary ArrowType$Bool ArrowType$Date ArrowType$Decimal ArrowType$Duration ArrowType$FixedSizeBinary ArrowType$FixedSizeList ArrowType$FloatingPoint
    ArrowType$Int ArrowType$List ArrowType$Map ArrowType$Struct ArrowType$Time ArrowType$Timestamp ArrowType$Utf8 Field FieldType
    Schema]))


(def varchar-types
  #{:string :uuid :text :encoded-text})


(casting/alias-datatype! :duration :int64)


(extend-protocol clj-proto/Datafiable
 ArrowType$Duration
 (datafy [_]
   {:datatype :duration}))


(defn- class-name
  [value]
  (when (some? value)
    (.getName (class value))))


(defn- arrow-error!
  [type message data]
  (throw
   (ex-info message
            (assoc data :collet.error/type type))))


(defn- value-error!
  [path descriptor reason value]
  (arrow-error!
   :collet.error/arrow-invalid-value
   (str "Invalid Arrow value at " (pr-str path) ".")
   {:path         path
    :expected     (case (:type descriptor)
                    :decimal (str "decimal"
                                  (:bit-width descriptor)
                                  "("
                                  (:precision descriptor)
                                  ","
                                  (:scale descriptor)
                                  ")")
                    :fixed-size-list (str "fixed-size-list[" (:size descriptor) "]")
                    (name (:type descriptor)))
    :reason       reason
    :actual-class (or (class-name value) "nil")}))


(defn infer-schema!
  "Infer from a bounded sample. Consumers that also need to read single-use
  values must use infer-batches to keep the corresponding replay."
  [data]
  (stream/with-resources
   (schema/infer (:records (stream/sample-batches [data])))))


(defn get-columns
  "Best-effort schema inference for JDBC fallback."
  [data]
  (try
    (infer-schema! data)
    (catch Exception _
      nil)))


(defn get-batch-size
  [batch]
  (if (ds/dataset? batch)
    (ds/row-count batch)
    (count batch)))


(defn- mapped-fields [batches n]
  ;; Preserve encounter order, even for sparse rows. A key-only hint means
  ;; the mapper replaced this column in at least one sampled batch.
  (let [fields (LinkedHashMap.)]
    (loop [batches batches
           n       n]
      (when (pos? n)
        (let [batch (first batches)]
          (doseq [{:keys [key type] :as field} (:fields (stream/schema batch))]
            (if type (.putIfAbsent fields key field) (.put fields key field)))
          (recur (rest batches) (- n (get-batch-size batch))))))
    (.values fields)))


(defn- resolve-mapped [{:keys [columns batches] :as input} tails resolve-fields]
  (let [{:keys [records batches]} (stream/sample-batches (filter #(pos? (get-batch-size %)) batches) tails)
        hints                     (if (seq records) (mapped-fields batches (count records)) (:fields columns))
        resolved                  (resolve-fields hints records)
        fields                    (schema/index resolved)
        resolve-batch             (fn [batch]
                                    (doseq [k (if (ds/dataset? batch) (ds/column-names batch) (keys (first batch)))]
                                      (when-not (fields k) (schema/required! [k] :unexpected-field nil)))
                                    (if-let [description (schema/batch-columns resolved fields (stream/schema batch))]
                                      (vary-meta batch stream/schema-meta description)
                                      batch))]
    (assoc input
      :columns resolved
      :batches (map resolve-batch batches))))


(defn eager-input
  "Merge mapped field hints before combining batches. Leave unknown types
  for the writer so a later projection may still remove unsupported fields."
  [{:keys [columns] :as input}]
  (if (::schema/mapped? columns)
    (let [merged (resolve-mapped input nil (fn [fields _] {:version schema/schema-version :fields (vec fields)}))]
      (cond-> merged
        (not-every? :type (get-in merged [:columns :fields])) (assoc-in [:columns ::schema/mapped?] true)))
    input))


(defn infer-batches
  "Resolve missing columns and return the batches that replay the sample.
  The caller owns the cursor for both discovery and consumption."
  ([input]
   (infer-batches input nil))
  ([input tails]
   (let [{:keys [columns batches] :as input}
         (if (contains? input :columns) input (stream/discover-batches (:batches input)))]
     (cond
       (schema/complete columns) input
       (::schema/mapped? columns) (resolve-mapped input tails schema/resolve-fields)
       :else
       (let [{:keys [records batches]} (stream/sample-batches batches tails)
             inferred (schema/infer records)]
         (assoc input
           :columns (schema/inferred inferred)
           :inferred? true
           :batches batches))))))


(defn batch-input
  "Describe an open cursor. Resolve mapped fields unless the caller
  specifies a projection. Untyped input can opt into infer-batches."
  ([cursor]
   (batch-input cursor nil))
  ([cursor output-columns]
   (batch-input cursor output-columns cursor))
  ([cursor output-columns batches]
   (batch-input cursor output-columns batches nil))
  ([cursor output-columns batches tails]
   (let [{:keys [columns] :as input} (stream/discover-batches cursor batches)]
     (cond
       (not (::schema/mapped? columns)) input
       output-columns (assoc input :columns nil)
       :else (resolve-mapped input tails schema/resolve-fields)))))


(defn- field-type
  [nullable? arrow-type metadata]
  (FieldType. (boolean nullable?) ^ArrowType arrow-type nil metadata))


(defn- scalar-arrow-type
  [{:keys [type timezone]}]
  (case type
    :boolean (ArrowType$Bool.)
    :uint8 (ArrowType$Int. 8 false)
    :int8 (ArrowType$Int. 8 true)
    :uint16 (ArrowType$Int. 16 false)
    :int16 (ArrowType$Int. 16 true)
    :uint32 (ArrowType$Int. 32 false)
    :int32 (ArrowType$Int. 32 true)
    :uint64 (ArrowType$Int. 64 false)
    :int64 (ArrowType$Int. 64 true)
    :float32 (ArrowType$FloatingPoint. FloatingPointPrecision/SINGLE)
    :float64 (ArrowType$FloatingPoint. FloatingPointPrecision/DOUBLE)
    :epoch-days (ArrowType$Date. DateUnit/DAY)
    :local-date (ArrowType$Date. DateUnit/DAY)
    :local-time (ArrowType$Time. TimeUnit/MICROSECOND (int 64))
    :local-date-time (ArrowType$Timestamp. TimeUnit/MICROSECOND nil)
    :local-date-time-nanos (ArrowType$Timestamp. TimeUnit/NANOSECOND nil)
    :time-nanoseconds (ArrowType$Time. TimeUnit/NANOSECOND (int 64))
    :time-microseconds (ArrowType$Time. TimeUnit/MICROSECOND (int 64))
    :time-milliseconds (ArrowType$Time. TimeUnit/MILLISECOND (int 32))
    :time-seconds (ArrowType$Time. TimeUnit/SECOND (int 32))
    :duration (ArrowType$Duration. TimeUnit/MICROSECOND)
    :binary ArrowType$Binary/INSTANCE
    :string (ArrowType$Utf8.)
    :uuid (ArrowType$Utf8.)
    :text (ArrowType$Utf8.)
    :encoded-text (ArrowType$Utf8.)
    :instant (ArrowType$Timestamp. TimeUnit/MICROSECOND timezone)
    :epoch-milliseconds (ArrowType$Timestamp. TimeUnit/MILLISECOND timezone)
    :epoch-microseconds (ArrowType$Timestamp. TimeUnit/MICROSECOND timezone)
    :epoch-nanoseconds (ArrowType$Timestamp. TimeUnit/NANOSECOND timezone)))


(defn- decimal-metadata
  [descriptor]
  (when (= :big-integer (:logical-type descriptor))
    {"collet.logical-type" "big-integer"}))


(defn descriptor->field
  ([descriptor]
   (descriptor->field descriptor "item"))
  ([descriptor fallback-name]
   (let [{:keys [type nullable? name] :as descriptor} (schema/normalize-descriptor descriptor)
         field-name (or name fallback-name)]
     (case type
       :struct
       (Field. field-name
               (field-type nullable? ArrowType$Struct/INSTANCE nil)
               (mapv descriptor->field (:fields descriptor)))

       :map
       (Field. field-name
               (field-type nullable? (ArrowType$Map. false) nil)
               [(Field. "entries"
                        (FieldType/notNullable ArrowType$Struct/INSTANCE)
                        [(Field. "key"
                                 (FieldType/notNullable (ArrowType$Utf8.))
                                 nil)
                         (Field. "value"
                                 (FieldType/nullable (ArrowType$Utf8.))
                                 nil)])])

       :list
       (Field. field-name
               (field-type nullable? ArrowType$List/INSTANCE nil)
               [(descriptor->field (:element descriptor) "item")])

       :fixed-size-list
       (Field. field-name
               (field-type nullable?
                           (ArrowType$FixedSizeList. (int (:size descriptor)))
                           nil)
               [(descriptor->field (:element descriptor) "item")])

       :decimal
       (Field. field-name
               (field-type nullable?
                           (ArrowType$Decimal. (int (:precision descriptor))
                                               (int (:scale descriptor))
                                               (int (:bit-width descriptor)))
                           (decimal-metadata descriptor))
               nil)

       (if (and (= :uuid type) (= "arrow.uuid" (:extension descriptor)))
         (Field. field-name
                 (field-type nullable?
                             (ArrowType$FixedSizeBinary. 16)
                             {"ARROW:extension:name" "arrow.uuid" "ARROW:extension:metadata" ""})
                 nil)
         (Field. field-name
                 (field-type nullable? (scalar-arrow-type descriptor) nil)
                 nil))))))


(defn create-schema
  "Create an authoritative Arrow Schema from a schema map."
  [columns]
  (let [schema (schema/normalize columns)]
    (Schema. (mapv descriptor->field (:fields schema)))))


(defn local-time->millis
  ^Integer [^LocalTime time]
  (let [seconds (.toSecondOfDay time)
        nanos   (.getNano time)]
    (int (+ (* seconds 1000) (quot nanos 1000000)))))


(defn local-time->micros
  ^long [^LocalTime time]
  (let [seconds (.toSecondOfDay time)
        nanos   (.getNano time)]
    (+ (* seconds 1000000) (quot nanos 1000))))


(defn duration->micros
  ^long [^Duration duration]
  (+ (* (.getSeconds duration) 1000000)
     (quot (.getNano duration) 1000)))


(defn instant->micros
  ^long [^Instant instant]
  (+ (* (.getEpochSecond instant) 1000000)
     (quot (.getNano instant) 1000)))


(defn date-time->micros
  ^long [^LocalDateTime date-time]
  (+ (* (.toEpochSecond date-time ZoneOffset/UTC) 1000000)
     (quot (.getNano date-time) 1000)))


(defn instant->nanos
  ^long [^Instant instant]
  (+ (* (.getEpochSecond instant) 1000000000)
     (.getNano instant)))


(defn- ->big-integer
  [value]
  (cond
    (instance? BigInteger value)
    value

    (instance? BigInt value)
    (.toBigInteger ^BigInt value)

    (int? value)
    (BigInteger/valueOf (long value))

    :else
    nil))


(def ^:private integer-bounds
  (into {}
        (for [bits    [8 16 32 64]
              signed? [true false]
              :let    [limit (.shiftLeft BigInteger/ONE (if signed? (dec bits) bits))]]
          [(keyword (str (if signed? "int" "uint") bits))
           [(if signed? (.negate limit) BigInteger/ZERO) (.subtract limit BigInteger/ONE)]])))


(defn- checked-integer
  [value type path descriptor]
  (let [integer (->big-integer value)]
    (when-not integer
      (value-error! path descriptor :expected-integer value))
    (let [[minimum maximum] (integer-bounds type)]
      (when (or (neg? (.compareTo ^BigInteger integer minimum))
                (pos? (.compareTo ^BigInteger integer maximum)))
        (value-error! path descriptor :integer-overflow value)))
    integer))


(defn- write-decimal!
  [arrow-vector descriptor index value path]
  (let [logical-type (:logical-type descriptor)
        decimal      (cond
                       (= logical-type :big-integer)
                       (let [integer (or (when (instance? BigInteger value) value)
                                         (when (instance? BigInt value)
                                           (.toBigInteger ^BigInt value)))]
                         (when-not integer
                           (value-error! path descriptor :expected-big-integer value))
                         (BigDecimal. ^BigInteger integer))

                       (instance? BigDecimal value)
                       value

                       :else
                       (value-error! path descriptor :expected-big-decimal value))
        decimal      (try
                       (.setScale ^BigDecimal decimal
                                  (int (:scale descriptor))
                                  RoundingMode/UNNECESSARY)
                       (catch ArithmeticException _
                         (value-error! path descriptor :rounding-required value)))]
    (when (> (.precision ^BigDecimal decimal) (:precision descriptor))
      (value-error! path descriptor :decimal-precision-exceeded value))
    (if (= 128 (:bit-width descriptor))
      (.setSafe ^DecimalVector arrow-vector (int index) ^BigDecimal decimal)
      (.setSafe ^Decimal256Vector arrow-vector (int index) ^BigDecimal decimal))))


(defn- write-string! [^VarCharVector vector index ^String value]
  (.setSafe vector (int index) (.getBytes value StandardCharsets/UTF_8)))


(defn- write-scalar!
  [arrow-vector {:keys [type] :as descriptor} index value path]
  (when (instance? Date value)
    (schema/unsupported-date! path value))
  (case type
    :boolean
    (do
      (when-not (instance? Boolean value)
        (value-error! path descriptor :expected-boolean value))
      (.setSafe ^BitVector arrow-vector (int index) (if value 1 0)))

    :uint8
    (let [value (checked-integer value type path descriptor)]
      (.setSafe ^UInt1Vector arrow-vector (int index) (.intValue ^BigInteger value)))

    :int8
    (let [value (checked-integer value type path descriptor)]
      (.setSafe ^TinyIntVector arrow-vector (int index) (.intValue ^BigInteger value)))

    :uint16
    (let [value (checked-integer value type path descriptor)]
      (.setSafe ^UInt2Vector arrow-vector (int index) (.intValue ^BigInteger value)))

    :int16
    (let [value (checked-integer value type path descriptor)]
      (.setSafe ^SmallIntVector arrow-vector (int index) (.intValue ^BigInteger value)))

    :uint32
    (let [value (checked-integer value type path descriptor)]
      (.setSafe ^UInt4Vector arrow-vector (int index) (.intValue ^BigInteger value)))

    :int32
    (let [value (checked-integer value type path descriptor)]
      (.setSafe ^IntVector arrow-vector (int index) (.intValue ^BigInteger value)))

    :uint64
    (let [value (checked-integer value type path descriptor)]
      (.setSafe ^UInt8Vector arrow-vector (int index) (.longValue ^BigInteger value)))

    :int64
    (let [value (if (int? value) value (checked-integer value type path descriptor))]
      (.setSafe ^BigIntVector arrow-vector (int index) (long value)))

    :float32
    (do
      (when-not (number? value)
        (value-error! path descriptor :expected-number value))
      (.setSafe ^Float4Vector arrow-vector (int index) (float value)))

    :float64
    (do
      (when-not (number? value)
        (value-error! path descriptor :expected-number value))
      (.setSafe ^Float8Vector arrow-vector (int index) (double value)))

    (:epoch-days :local-date)
    (do
      (when-not (instance? LocalDate value)
        (value-error! path descriptor :expected-local-date value))
      (.setSafe ^DateDayVector arrow-vector (int index) (.toEpochDay ^LocalDate value)))

    :local-time
    (do
      (when-not (instance? LocalTime value)
        (value-error! path descriptor :expected-local-time value))
      (.setSafe ^TimeMicroVector arrow-vector (int index) (local-time->micros value)))

    (:local-date-time :local-date-time-nanos)
    (do
      (when-not (instance? LocalDateTime value)
        (value-error! path descriptor :expected-local-date-time value))
      (if (= :local-date-time-nanos (:type descriptor))
        (.setSafe ^TimeStampNanoVector arrow-vector (int index) (instant->nanos (.toInstant ^LocalDateTime value ZoneOffset/UTC)))
        (.setSafe ^TimeStampMicroVector arrow-vector (int index) (date-time->micros value))))

    :time-nanoseconds
    (do
      (when-not (instance? LocalTime value)
        (value-error! path descriptor :expected-local-time value))
      (.setSafe ^TimeNanoVector arrow-vector (int index) (.toNanoOfDay ^LocalTime value)))

    :time-microseconds
    (do
      (when-not (instance? LocalTime value)
        (value-error! path descriptor :expected-local-time value))
      (.setSafe ^TimeMicroVector arrow-vector (int index) (local-time->micros value)))

    :time-milliseconds
    (do
      (when-not (instance? LocalTime value)
        (value-error! path descriptor :expected-local-time value))
      (.setSafe ^TimeMilliVector arrow-vector (int index) (local-time->millis value)))

    :time-seconds
    (do
      (when-not (instance? LocalTime value)
        (value-error! path descriptor :expected-local-time value))
      (.setSafe ^TimeSecVector arrow-vector (int index) (.toSecondOfDay ^LocalTime value)))

    :duration
    (do
      (when-not (instance? Duration value)
        (value-error! path descriptor :expected-duration value))
      (.setSafe ^DurationVector arrow-vector (int index) (duration->micros value)))

    :binary
    (do
      (when-not (bytes? value) (value-error! path descriptor :expected-bytes value))
      (.setSafe ^VarBinaryVector arrow-vector (int index) ^bytes value))

    (:string :uuid :text :encoded-text)
    (if (instance? FixedSizeBinaryVector arrow-vector)
      (let [^UUID id (if (uuid? value) value (UUID/fromString (str value)))
            buffer   (doto (ByteBuffer/allocate 16)
                       (.putLong (.getMostSignificantBits id))
                       (.putLong (.getLeastSignificantBits id)))]
        (.setSafe ^FixedSizeBinaryVector arrow-vector (int index) (.array buffer)))
      (write-string! arrow-vector
                     index
                     (if (::schema/rule descriptor)
                       (schema/check-string! descriptor nil value)
                       (str value))))

    (:instant :epoch-microseconds)
    (do
      (when-not (instance? Instant value)
        (value-error! path descriptor :expected-instant value))
      (.setSafe ^TimeStampVector arrow-vector (int index) (instant->micros value)))

    :epoch-milliseconds
    (do
      (when-not (instance? Instant value)
        (value-error! path descriptor :expected-instant value))
      (.setSafe ^TimeStampVector arrow-vector (int index) (.toEpochMilli ^Instant value)))

    :epoch-nanoseconds
    (do
      (when-not (instance? Instant value)
        (value-error! path descriptor :expected-instant value))
      (.setSafe ^TimeStampVector arrow-vector (int index) (instant->nanos value)))

    :decimal
    (write-decimal! arrow-vector descriptor index value path)))


(defn- prepare-field [field]
  ;; A logical fallback must not read a sibling's physical name.
  (case (:type field)
    :struct
    (let [fields (:fields field)
          names  (reduce (fn [s {:keys [name]}] (conj s name (keyword name))) #{} fields)]
      (assoc field
        ::keys (into #{} (map :key) fields)
        :fields (mapv (fn [{:keys [key name] :as child}]
                        (cond-> (assoc (prepare-field child) ::physical (keyword name))
                          (not (contains? names key)) (assoc ::logical key)))
                      fields)))
    (:list :fixed-size-list) (update field :element prepare-field)
    field))


(declare write-value!)


(defn- write-struct!
  [^StructVector arrow-vector descriptor index value path cursors]
  (when-not (map? value)
    (value-error! path descriptor :expected-map value))
  (let [allowed (::keys descriptor)]
    (reduce-kv (fn [_ k _]
                 (when-not (contains? allowed k)
                   (value-error! path descriptor :unknown-struct-key k)))
               nil
               value))
  (.setIndexDefined arrow-vector (int index))
  (doseq [{:keys [key name] :as field} (:fields descriptor)]
    (write-value! (.getChild arrow-vector ^String name) field index (get value key) (conj path key) cursors)))


(defn- write-map!
  [^MapVector arrow-vector descriptor index value path cursors]
  (when-not (map? value)
    (value-error! path descriptor :expected-map value))
  (let [entries-vector ^StructVector (.getDataVector arrow-vector)
        key-vector     (.getChild entries-vector "key")
        value-vector   (.getChild entries-vector "value")
        start          (.startNewValue arrow-vector (int index))
        key-desc       (:key-type descriptor)
        value-desc     (:value-type descriptor)
        size           (loop [entry-seq   (seq value)
                              entry-index start
                              size        0]
                         (if-let [[entry-key entry-value] (first entry-seq)]
                           (do
                             (when-not (string? entry-key)
                               (value-error! (conj path entry-key)
                                             key-desc
                                             :map-key-not-string
                                             entry-key))
                             (when (and (some? entry-value)
                                        (not (string? entry-value)))
                               (value-error! (conj path entry-key)
                                             value-desc
                                             :map-value-not-string
                                             entry-value))
                             (.setIndexDefined entries-vector (int entry-index))
                             (write-value! key-vector
                                           key-desc
                                           entry-index
                                           entry-key
                                           (conj path entry-key)
                                           cursors)
                             (write-value! value-vector
                                           value-desc
                                           entry-index
                                           entry-value
                                           (conj path entry-key)
                                           cursors)
                             (recur (next entry-seq) (inc entry-index) (inc size)))
                           size))]
    (vswap! cursors assoc entries-vector (+ start size))
    (.endValue arrow-vector (int index) size)))


(defn- write-list!
  [^ListVector arrow-vector descriptor index value path cursors]
  (when-not (and (sequential? value) (not (string? value)))
    (value-error! path descriptor :expected-sequential value))
  (let [child    (.getDataVector arrow-vector)
        element  (:element descriptor)
        strings? (= :string (:type element))
        rule     (::schema/rule descriptor)
        items    (stream/list-iterator value)
        start    (.startNewValue arrow-vector (int index))
        size     (loop [i 0]
                   (if (.hasNext items)
                     (let [item (.next items)]
                       (cond
                         (and strings? (string? item)) (write-string! child (+ start i) item)
                         (and rule (some? item)) (schema/check-string! descriptor i item)
                         :else (write-value! child element (+ start i) item (conj path i) cursors))
                       (recur (inc i)))
                     i))]
    (vswap! cursors assoc child (+ start size))
    (.endValue arrow-vector (int index) size)))


(defn- fixed-items
  [value size path descriptor]
  (when-not (and (sequential? value) (not (string? value)))
    (value-error! path descriptor :expected-sequential value))
  (let [items (vec (take (inc size) value))]
    (when-not (= size (count items))
      (value-error! path descriptor :wrong-fixed-size value))
    items))


(defn- write-fixed-size-list!
  [^FixedSizeListVector arrow-vector descriptor index value path cursors]
  (let [size  (:size descriptor)
        items (fixed-items value size path descriptor)
        child (.getDataVector arrow-vector)
        start (* index size)]
    (.setNotNull arrow-vector (int index))
    (doseq [[item-index item] (map-indexed clojure.core/vector items)]
      (write-value! child
                    (:element descriptor)
                    (+ start item-index)
                    item
                    (conj path item-index)
                    cursors))))


(defn- write-value!
  [^FieldVector arrow-vector descriptor index value path cursors]
  (if (nil? value)
    (if (:nullable? descriptor)
      (.setNull arrow-vector (int index))
      (value-error! path descriptor :non-nullable nil))
    (case (:type descriptor)
      :struct (write-struct! ^StructVector arrow-vector descriptor index value path cursors)
      :map (write-map! ^MapVector arrow-vector descriptor index value path cursors)
      :list (write-list! ^ListVector arrow-vector descriptor index value path cursors)
      :fixed-size-list (write-fixed-size-list! ^FixedSizeListVector arrow-vector descriptor index value path cursors)
      (write-scalar! arrow-vector descriptor index value path))))


(declare finish-vector!)


(defn- finish-map-vector!
  [^MapVector arrow-vector descriptor count cursors]
  (let [entries      ^StructVector (.getDataVector arrow-vector)
        key-vector   (.getChild entries "key")
        value-vector (.getChild entries "value")
        entry-count  (get @cursors entries 0)]
    (finish-vector! key-vector (:key-type descriptor) entry-count cursors)
    (finish-vector! value-vector (:value-type descriptor) entry-count cursors)
    (.setValueCount entries entry-count)
    (.setValueCount arrow-vector (int count))))


(defn- finish-vector!
  [^FieldVector arrow-vector descriptor count cursors]
  (case (:type descriptor)
    :struct
    (do
      (doseq [field (:fields descriptor)]
        (finish-vector! (.getChild ^StructVector arrow-vector ^String (:name field))
                        field
                        count
                        cursors))
      (.setValueCount arrow-vector (int count)))

    :map
    (finish-map-vector! ^MapVector arrow-vector descriptor count cursors)

    :list
    (do
      (finish-vector! (.getDataVector ^ListVector arrow-vector)
                      (:element descriptor)
                      (get @cursors (.getDataVector ^ListVector arrow-vector) 0)
                      cursors)
      (.setValueCount arrow-vector (int count)))

    :fixed-size-list
    (do
      (finish-vector! (.getDataVector ^FixedSizeListVector arrow-vector)
                      (:element descriptor)
                      (* count (:size descriptor))
                      cursors)
      (.setValueCount arrow-vector (int count)))

    (.setValueCount arrow-vector (int count))))


(defn- allocate-vector!
  [^FieldVector arrow-vector batch-size]
  (.setInitialCapacity arrow-vector (int batch-size))
  (.allocateNew arrow-vector))


(defn- set-column-vector!
  [^VectorSchemaRoot schema-root descriptor column batch-size]
  (let [arrow-vector (.getVector schema-root ^String (:name descriptor))
        ;; Only variable-length children need counts beyond the batch size.
        cursors      (volatile! {})
        k            (:key descriptor)]
    (allocate-vector! arrow-vector batch-size)
    (reduce (fn [index value]
              (write-value! arrow-vector descriptor index value [index k] cursors)
              (inc index))
            0
            column)
    (finish-vector! arrow-vector descriptor batch-size cursors)))


(declare decode-value)


(defn- write-columns! [root fields batch batch-size]
  (let [dataset?  (ds/dataset? batch)
        physical? (and dataset? (stream/physical? batch))]
    (doseq [{:keys [key name] :as field} fields]
      (let [column (if dataset?
                     (let [values (or (get batch (if physical? (keyword name) key)) (repeat batch-size nil))]
                       (if physical? (eduction (map #(decode-value field %)) values) values))
                     (eduction (map (fn [row]
                                      (if (map? row)
                                        (get row key)
                                        (schema/required! [] :non-record-result row))))
                               batch))]
        (set-column-vector! root field column batch-size)))))


(defn set-vectors-data
  "Write logical records or a dataset using its declared encoding."
  [root columns batch]
  (write-columns! root (mapv prepare-field (:fields (schema/normalize columns))) batch (get-batch-size batch)))


(defprotocol PWriter
  (write [this batch]))


(defn make-writer
  "Create an Arrow IPC writer for a schema map."
  [file-or-path columns]
  (stream/open-resources
   (fn [own! close!]
     (let [schema (schema/normalize columns)
           fields (mapv prepare-field (:fields schema))
           arrow-schema (create-schema schema)
           ^RootAllocator allocator (own! (RootAllocator.))
           ^VectorSchemaRoot schema-root (own! (VectorSchemaRoot/create arrow-schema allocator))
           ^FileOutputStream output-stream (own! (if (instance? File file-or-path)
                                                   (FileOutputStream. ^File file-or-path)
                                                   (FileOutputStream. (str file-or-path))))
           ^ArrowFileWriter writer (own! (ArrowFileWriter. schema-root nil (.getChannel output-stream)))]
       (.start writer)
       (reify
        PWriter
        (write [_ batch]
          (let [batch-size (get-batch-size batch)]
            (when (pos? batch-size)
              (try
                (write-columns! schema-root
                                (if-let [override (stream/replacement-schema batch)]
                                  (schema/apply-replacements fields override)
                                  fields)
                                batch
                                batch-size)
                (.setRowCount schema-root batch-size)
                (.writeBatch writer)
                (catch ExceptionInfo error
                  (if (:collet.error/type (ex-data error))
                    (throw error)
                    (throw
                     (ex-info "Error writing Arrow file."
                              {:file   file-or-path
                               :schema schema}
                              error))))
                (catch Exception error
                  (throw
                   (ex-info "Error writing Arrow file."
                            {:file   file-or-path
                             :schema schema}
                            error)))))))

        Closeable
        ;; ArrowFileWriter.close finishes the IPC footer before closing the channel.
        (close [_] (close!)))))))


(defn- inferred-writer [columns]
  ;; Only inferred records must reject keys outside the frozen schema.
  (let [fields (schema/index columns)
        check  (fn [_ k _] (when-not (fields k) (schema/required! [k] :unexpected-field nil)))]
    (fn [writer rows]
      (doseq [row rows]
        (when-not (map? row) (schema/required! [] :non-record-result row))
        (reduce-kv check nil row))
      (write writer rows))))


(defn open-spill!
  "Open an IPC spill for stream/collect! with the selected logical schema."
  [prefix columns inferred?]
  (let [append (if inferred? (inferred-writer columns) write)
        output (if inferred? (schema/inferred columns) columns)]
    (assoc (stream/open-spill! prefix ".arrow" #(make-writer % output) append)
      :schema (schema/public columns))))


(defn- file-path
  [file-or-path]
  (cond
    (instance? File file-or-path)
    (.toPath ^File file-or-path)

    (instance? Path file-or-path)
    file-or-path

    :else
    (Paths/get (str file-or-path) (make-array String 0))))


(defn- read-channel ^FileChannel
                    [path]
  (FileChannel/open ^Path path
                    (into-array OpenOption [StandardOpenOption/READ])))


(defn- validate-file-schema!
  [path expected-schema]
  (with-open [allocator (RootAllocator.)
              channel   (read-channel path)
              reader    (ArrowFileReader. ^SeekableByteChannel channel allocator)]
    (let [actual-schema (.getSchema (.getVectorSchemaRoot reader))]
      (when-not (= expected-schema actual-schema)
        (arrow-error!
         :collet.error/arrow-schema-mismatch
         "Arrow IPC schema differs from the declared schema."
         {:expected (str expected-schema)
          :actual   (str actual-schema)})))))


(defn- object-column-schema?
  [descriptor]
  (case (:type descriptor)
    (:local-date-time-nanos :binary) true
    :uuid (= "arrow.uuid" (:extension descriptor))
    :struct true
    :map true
    :fixed-size-list true
    :decimal true
    :list true
    false))


(defn- nested-schema?
  [schema]
  (boolean (some object-column-schema? (:fields schema))))


(defn micros->duration
  [micros]
  (Duration/ofNanos (* (long micros) 1000)))


(defn- micros->instant
  [micros]
  (Instant/ofEpochSecond (quot (long micros) 1000000)
                         (* (rem (long micros) 1000000) 1000)))


(defn- unsigned-value
  [type value]
  (let [value (long value)]
    (case type
      :uint8 (bit-and value 0xff)
      :uint16 (bit-and value 0xffff)
      :uint32 (Integer/toUnsignedLong (int value))
      :uint64 (let [integer (BigInteger/valueOf value)]
                (if (neg? value)
                  (.add integer (.shiftLeft BigInteger/ONE 64))
                  integer)))))


(defn- logical-scalar
  [descriptor value]
  (let [type (:type descriptor)]
    (cond
      (nil? value)
      nil

      ;; DuckDB's lossless Arrow export uses arrow.bool8, including in structs.
      (and (= :boolean type) (number? value))
      (not (zero? value))

      (= :uuid type)
      (cond
        (uuid? value) value
        (bytes? value) (let [buffer (ByteBuffer/wrap ^bytes value)]
                         (UUID. (.getLong buffer) (.getLong buffer)))
        :else (parse-uuid (str value)))

      (contains? varchar-types type)
      (str value)

      (contains? #{:uint8 :uint16 :uint32 :uint64} type)
      (unsigned-value type value)

      (= :epoch-days type)
      (if (instance? LocalDate value)
        value
        (LocalDate/ofEpochDay (long value)))

      (= :local-date type)
      (if (instance? LocalDate value)
        value
        (LocalDate/ofEpochDay (long value)))

      (= :local-time type)
      (if (instance? LocalTime value)
        value
        (LocalTime/ofNanoOfDay (* (long value) 1000)))

      (= :time-nanoseconds type)
      (if (instance? LocalTime value)
        value
        (LocalTime/ofNanoOfDay (long value)))

      (= :time-microseconds type)
      (if (instance? LocalTime value)
        value
        (LocalTime/ofNanoOfDay (* (long value) 1000)))

      (= :time-milliseconds type)
      (if (instance? LocalTime value)
        value
        (LocalTime/ofNanoOfDay (* (long value) 1000000)))

      (= :time-seconds type)
      (if (instance? LocalTime value)
        value
        (LocalTime/ofSecondOfDay (long value)))

      (= :duration type)
      (if (instance? Duration value)
        value
        (micros->duration value))

      (#{:local-date-time :local-date-time-nanos} type)
      (cond
        (instance? LocalDateTime value)
        value

        (instance? Instant value)
        (LocalDateTime/ofInstant ^Instant value ZoneOffset/UTC)

        :else
        (LocalDateTime/ofInstant (if (= type :local-date-time-nanos)
                                   (Instant/ofEpochSecond 0 (long value))
                                   (micros->instant value))
                                 ZoneOffset/UTC))

      (= :instant type)
      (cond
        (instance? Instant value)
        value

        (instance? LocalDateTime value)
        (.toInstant ^LocalDateTime value ZoneOffset/UTC)

        :else
        (micros->instant value))

      (= :epoch-milliseconds type)
      (if (instance? Instant value)
        value
        (Instant/ofEpochMilli (long value)))

      (= :epoch-microseconds type)
      (if (instance? Instant value)
        value
        (micros->instant value))

      (= :epoch-nanoseconds type)
      (if (instance? Instant value)
        value
        (Instant/ofEpochSecond (quot (long value) 1000000000)
                               (rem (long value) 1000000000)))

      :else
      value)))


(defn- child-value [value field]
  (let [raw (get value (:name field) ::absent)]
    (if (identical? raw ::absent)
      (when-let [k (::physical field)]
        (if-let [logical (::logical field)]
          (get value k (get value logical))
          (get value k)))
      raw)))


(defn- decode-value [descriptor value]
  (if (nil? value)
    nil
    (case (:type descriptor)
      :struct
      (reduce
       (fn [result field]
         (assoc result
           (:key field)
           (decode-value field (child-value value field))))
       {}
       (:fields descriptor))

      :map
      (if (map? value)
        value
        (into {}
              (map (fn [entry]
                     [(decode-value (:key-type descriptor) (get entry "key" (:key entry)))
                      (decode-value (:value-type descriptor) (get entry "value" (:value entry)))]))
              value))

      (:list :fixed-size-list)
      (mapv #(decode-value (:element descriptor) %) value)

      :decimal
      (let [decimal (if (instance? BigDecimal value)
                      value
                      (BigDecimal. (str value)))]
        (if (= :big-integer (:logical-type descriptor))
          (.toBigIntegerExact ^BigDecimal decimal)
          decimal))

      (logical-scalar descriptor value))))


(defn logical-value
  "Convert an Arrow vector object into the declared logical Clojure value."
  [descriptor value]
  (decode-value (prepare-field (schema/normalize-descriptor descriptor)) value))


(defn- root->records
  [^VectorSchemaRoot root schema]
  (let [fields (:fields schema)
        rows   (mapv
                (fn [index]
                  (reduce
                   (fn [record field]
                     (let [arrow-vector (.getVector root ^String (:name field))]
                       (assoc record
                         (:key field)
                         (decode-value
                          field
                          (case (:type field)
                            :time-nanoseconds
                            (if (instance? TimeNanoVector arrow-vector)
                              (when-not (.isNull arrow-vector (int index))
                                (.get ^TimeNanoVector arrow-vector (int index)))
                              (.getObject arrow-vector index))

                            :epoch-nanoseconds
                            (if (instance? TimeStampNanoVector arrow-vector)
                              (when-not (.isNull arrow-vector (int index))
                                (.get ^TimeStampNanoVector arrow-vector (int index)))
                              (.getObject arrow-vector index))

                            :duration
                            (if (instance? DurationVector arrow-vector)
                              (let [holder (NullableDurationHolder.)]
                                (.get ^DurationVector arrow-vector (int index) holder)
                                (when (= 1 (.-isSet holder))
                                  (.-value holder)))
                              (.getObject arrow-vector index))

                            (.getObject arrow-vector index))))))
                   {}
                   fields))
                (range (.getRowCount root)))]
    rows))


(defn- root->dataset
  [^VectorSchemaRoot root schema]
  (let [precision-sensitive-columns
        (into {}
              (keep (fn [field]
                      ;; TMD's packed temporal columns have microsecond precision.
                      (when (contains? #{:time-nanoseconds :epoch-nanoseconds :local-date-time-nanos :binary}
                                       (:type field))
                        [(:key field) :object])))
              (:fields schema))
        dataset
        (if (seq precision-sensitive-columns)
          (ds/->dataset (root->records root schema)
                        {:parser-fn precision-sensitive-columns})
          (ds/->dataset (root->records root schema)))]
    ;; A row map loses insertion order once it becomes a hash map.
    (with-meta (ds/select-columns dataset (mapv :key (:fields schema))) (stream/schema-meta {} schema))))


(defn- open-ipc-reader [path read-batches]
  (stream/open-resources
   (fn [own! close!]
     (let [^RootAllocator allocator (own! (RootAllocator.))
           ^SeekableByteChannel channel (own! (read-channel path))
           reader (own! (ArrowFileReader. channel allocator))]
       (read-batches reader close!)))))


(defn- reader-batch-seq
  "Drain each root's detached batches before advancing the reusable Arrow vectors."
  [^ArrowReader reader close! root->batches metadata]
  (let [[owner close-reader!] (stream/owned close!)
        step (fn step [pending]
               (lazy-seq
                (try
                  (stream/on-failure
                   close-reader!
                   #(loop [batches pending]
                      (if-let [xs (seq batches)]
                        (cons (first xs) (step (rest xs)))
                        (if (.loadNextBatch reader)
                          (recur (root->batches (.getVectorSchemaRoot reader)))
                          (do (close-reader!) nil)))))
                  (finally (Reference/reachabilityFence owner)))))]
    (with-meta (step nil) (assoc metadata :collet/close close-reader!))))


(defn- nested-dataset-seq [path schema]
  (open-ipc-reader
   path
   (fn [reader close!]
     (reader-batch-seq reader
                       close!
                       #(list (root->dataset % schema))
                       (stream/schema-meta {:ds-seq true} schema)))))


(defn reader->dataset-seq
  "Read bounded Arrow batches from an open reader using a declared logical schema.

  The caller owns the reader resources and supplies their close function.
  This is used by format adapters whose physical Arrow schema differs from Collet's
  logical schema, such as Parquet fixed-size embeddings."
  [^ArrowReader reader columns close!]
  (let [schema (schema/normalize columns)]
    (reader-batch-seq reader
                      close!
                      #(list (root->dataset % schema))
                      (stream/schema-meta {:ds-seq true} schema))))


(def ^:private external-scalars
  {"BIT"              :boolean
   "SMALLINT"         :int16
   "INT"              :int32
   "BIGINT"           :int64
   "UINT1"            :uint8
   "UINT2"            :uint16
   "UINT4"            :uint32
   "UINT8"            :uint64
   "FLOAT4"           :float32
   "FLOAT8"           :float64
   "VARBINARY"        :binary
   "LARGEVARBINARY"   :binary
   "VARCHAR"          :string
   "LARGEVARCHAR"     :string
   "DATEDAY"          :local-date
   "TIMEMICRO"        :time-microseconds
   "TIMENANO"         :time-nanoseconds
   "TIMESTAMPMICRO"   :local-date-time
   "TIMESTAMPNANO"    :local-date-time-nanos
   "TIMESTAMPMICROTZ" :instant
   "TIMESTAMPNANOTZ"  :epoch-nanoseconds})


(defn- external-descriptor
  "Describe the source field once, before detaching any rows, including nested UUIDs."
  [^Field field key-fn]
  (let [t        (.getType field)
        kind     (.name (Types/getMinorTypeForArrowType t))
        children (.getChildren field)
        child    #(external-descriptor % key-fn)]
    (case kind
      "STRUCT"
      {:type   :struct
       :fields (mapv (fn [^Field f]
                       (assoc (child f)
                         :name (.getName f)
                         :key (key-fn (.getName f))))
                     children)}

      "MAP"
      (let [[k v] (.getChildren ^Field (first children))]
        {:type :map :key-type (assoc (child k) :nullable? false) :value-type (child v)})

      ("LIST" "FIXED_SIZE_LIST" "LARGELIST")
      {:type :list :element (child (first children))}

      "TINYINT"
      {:type (if (= "arrow.bool8" (get (.getMetadata field) "ARROW:extension:name")) :boolean :int8)}

      ("DECIMAL" "DECIMAL256")
      {:type      :decimal
       :precision (.getPrecision ^ArrowType$Decimal t)
       :scale     (.getScale ^ArrowType$Decimal t)
       :bit-width (.getBitWidth ^ArrowType$Decimal t)}

      "FIXEDSIZEBINARY"
      (if (= "arrow.uuid" (get (.getMetadata field) "ARROW:extension:name"))
        {:type :uuid :extension "arrow.uuid"}
        {:type :binary})

      {:type (get external-scalars kind :unsupported)})))


(defn- external-dataset [columns options schema start end]
  (let [data (LinkedHashMap.)]
    (doseq [[k ^FieldVector v decode] columns]
      (.put data k (mapv #(decode (.getObject v (int %))) (range start end))))
    (vary-meta (ds/->dataset data options) stream/schema-meta schema)))


(defn- external-slices [^VectorSchemaRoot root build]
  ;; An external file has no manifest with a maximum row width. Estimate from
  ;; this Arrow batch and detach wide batches in smaller, unchunked slices.
  (let [n     (.getRowCount root)
        bytes (reduce + (map #(.getBufferSize ^FieldVector %) (.getFieldVectors root)))
        size  (max 1 (min stream/row-limit (quot (* stream/byte-target n) (max 1 bytes))))]
    (letfn [(step [start]
              (lazy-seq
               (when (< start n)
                 (let [end (min n (+ start size))]
                   (cons (build start end) (step end))))))]
      (step 0))))


(defn reader->external-batches
  "Detach Arrow batches using source column types, including an empty file's columns."
  [^ArrowReader reader names key-fn options close!]
  (let [root    (.getVectorSchemaRoot reader)
        vectors (.getFieldVectors root)
        fields  (mapv (fn [k ^FieldVector v]
                        (let [f (.getField v)]
                          (assoc (external-descriptor f key-fn)
                            :key k
                            :name (.getName f))))
                      names
                      vectors)
        ;; Validate only on write. Even when a type is outside the durable
        ;; schema, reads and projections still work. Never fall back to sampling.
        schema  {:version schema/schema-version :fields fields}
        columns (mapv (fn [k v field] [k v (partial decode-value field)]) names vectors fields)
        build   (partial external-dataset columns options schema)
        batches (reader-batch-seq reader close! #(external-slices % build) {:ds-seq true})]
    (if (seq batches)
      batches
      (list (build 0 0)))))


(defn reader->record-batches
  "Read bounded batches as logical Clojure records without dataset coercion.

  This preserves values such as nanosecond time and instant fields while a
  format adapter rewrites their physical representation."
  [^ArrowReader reader columns close!]
  (let [schema (schema/normalize columns)]
    (reader-batch-seq reader close! #(list (root->records % schema)) nil)))


(defn read-arrow-record-batches
  "Read bounded IPC record batches through the logical Arrow schema adapter."
  [file-or-path columns]
  (let [schema       (schema/normalize columns)
        arrow-schema (create-schema schema)
        path         (file-path file-or-path)]
    (validate-file-schema! path arrow-schema)
    (open-ipc-reader path #(reader->record-batches %1 schema %2))))


(defn read-dataset
  "Read IPC as replayable TMD datasets. An optional disposer transfers
  ownership of private storage to this handle, including on setup failure."
  ([file-or-path columns]
   (read-dataset file-or-path columns nil))
  ([file-or-path columns dispose]
   (let [[schema path]
         (stream/on-failure
          (or dispose (constantly nil))
          #(let [schema (schema/normalize columns)
                 path   (file-path file-or-path)]
             (validate-file-schema! path (create-schema schema))
             [schema path]))
         nested? (nested-schema? schema)
         metadata (if nested? (stream/schema-meta {} schema) (stream/declared-meta schema))]
     (stream/managed-view
      #(if nested?
         (nested-dataset-seq path schema)
         ;; Preserve the encoding when a caller hands off just one batch.
         ;; Iterate directly so a pull never realizes a chunk of datasets.
         (eduction (map (fn [batch] (vary-meta batch merge metadata)))
                   (arrow/stream->dataset-iterable path {:open-type :mmap :key-fn keyword})))
      metadata
      dispose))))


(defn- restore-field [row [target physical field]]
  (let [value (cond
                (contains? row target) (decode-value field (get row target))
                (contains? row physical) (decode-value field (get row physical)))
        row   (assoc row target value)]
    (if (= target physical) row (dissoc row physical))))


(defn- decoder-fields [schema]
  (when-not (map? schema) (schema/invalid! :invalid-schema "Arrow schema must be a map."))
  (mapv (fn [field] [(:key field) (keyword (:name field)) (prepare-field field)]) (:fields schema)))


(defn aliased?
  "Does a physical column name differ from its logical key?"
  [columns]
  (boolean (some #(not= (:key %) (keyword (:name %))) (:fields columns))))


(def ^:private direct-column-types
  #{:int8 :int16 :int32 :int64 :float32 :float64 :binary})


(defn- restore-column [batch result [target physical field]]
  (let [values (get batch physical)
        column (cond
                 (nil? values) (repeat (ds/row-count batch) nil)
                 (direct-column-types (:type field)) values
                 (= :string (dtype/elemwise-datatype values) (:type field)) values
                 :else (mapv #(decode-value field %) values))]
    (assoc result target column)))


(defn batch-decoder
  "Restore an entire physical dataset in logical field order. Reuse
  unchanged columns and convert encoded values without building row maps."
  [schema]
  (let [fields (decoder-fields schema)
        direct (when (and (not (aliased? schema)) (every? #(direct-column-types (:type %)) (:fields schema)))
                 (mapv :key (:fields schema)))]
    (fn [batch]
      (if (and direct (= direct (keys batch)))
        batch
        (reduce (partial restore-column batch) (ds/->dataset []) fields)))))


(def ^:private text-column-types
  "Stored text prints exactly like the logical value, so text codecs skip the conversion."
  #{:string :uuid})


(defn- unchanged? [text? {:keys [type]} values]
  (or (direct-column-types type)
      (#{:boolean :local-date} type)
      (and text? (text-column-types type))
      (and (= :string type) (= :string (dtype/elemwise-datatype values)))))


(defn- consumer-decoder
  "Convert only the columns whose stored form differs from the logical one."
  [columns text?]
  (let [fields (decoder-fields columns)
        keys   (mapv first fields)]
    (fn [batch]
      (if (and (= keys (ds/column-names batch))
               (every? (fn [[target _ field]] (unchanged? text? field (get batch target))) fields))
        batch
        (reduce (fn [result [target physical field]]
                  (let [values (get batch physical)]
                    (assoc result
                      target
                      (cond
                        (nil? values) (repeat (ds/row-count batch) nil)
                        (unchanged? text? field values) values
                        :else (mapv #(decode-value field %) values)))))
                (ds/->dataset [])
                fields)))))


(defn batch-reader
  "Return a function that restores the physical batches of one traversal to
  logical keys and values, for a consumer that reads values directly.
  Logical batches pass through. Pass :text? when the consumer only prints
  values, to skip strings and UUIDs that already print the same."
  ([metadata]
   (batch-reader metadata nil))
  ([metadata {:keys [text?]}]
   (let [declared? (some? (stream/metadata-schema metadata))
         decoder   (schema/per-schema #(consumer-decoder % text?))]
     (fn [batch]
       (let [m       (if declared? metadata (meta batch))
             columns (when (and (= :physical (::stream/encoding m)) (ds/dataset? batch))
                       (schema/complete (stream/metadata-schema m)))]
         (if columns ((decoder columns) batch) batch))))))


(defn row-decoder
  "Prepare a reusable logical row decoder from a normalized schema."
  [schema]
  (let [fields  (decoder-fields schema)
        aliases (when (aliased? schema)
                  (into #{} (keep (fn [[k p]] (when (not= k p) p))) fields))]
    (if (some #(contains? aliases (first %)) fields)
      ;; A physical key can itself be another field's logical key. Read all
      ;; values from the original row, including when a column is missing.
      (fn [row]
        (reduce (fn [out [target physical field]]
                  (assoc out target (decode-value field (get row physical))))
                (reduce dissoc row aliases)
                fields))
      (fn [row] (reduce restore-field row fields)))))


(defn input-decoder
  "Prepare once per physical input. Logical rows and unresolved mapped
  fields are already in the application's key space."
  [columns physical?]
  (when physical?
    (some-> columns
            schema/complete
            row-decoder)))


(defn prep-record
  "Restore logical values and top-level nil keys from canonical Arrow metadata."
  [record columns]
  ((row-decoder (schema/normalize columns)) record))
