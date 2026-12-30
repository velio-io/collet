(ns collet.parquet
  "Parquet conversion and scanning. Callers own paths, publication and replay."
  (:require
   [clojure.string :as string]
   [collet.arrow :as arrow]
   [collet.stream :as stream]
   [tech.v3.dataset :as ds]
   [tech.v3.dataset.protocols :as ds-proto])
  (:import
   [java.nio.channels FileChannel]
   [java.nio.file Files OpenOption Path StandardOpenOption]
   [java.nio.file.attribute FileAttribute]
   [java.sql Array Blob Connection DriverManager PreparedStatement ResultSet ResultSetMetaData Statement Timestamp]
   [java.time Duration Instant LocalTime OffsetDateTime]
   [java.util LinkedHashMap Map Properties]
   [org.apache.arrow.c ArrowArrayStream Data]
   [org.apache.arrow.memory RootAllocator]
   [org.apache.arrow.vector.ipc ArrowFileReader]
   [org.duckdb DuckDBConnection DuckDBResultSet DuckDBStruct]))


(defn- sql-literal
  [value]
  (str "'" (string/replace (str value) "'" "''") "'"))


(defn- physical-descriptor
  [descriptor]
  (case (:type descriptor)
    :struct
    (update descriptor :fields #(mapv physical-descriptor %))

    :map
    (-> descriptor
        (update :key-type physical-descriptor)
        (update :value-type physical-descriptor))

    (:list :fixed-size-list)
    (update descriptor :element physical-descriptor)

    :decimal
    (if (or (= 256 (:bit-width descriptor))
            (= :big-integer (:logical-type descriptor)))
      (select-keys (assoc descriptor :type :string)
                   [:key :name :type :nullable?])
      descriptor)

    (:time-nanoseconds :epoch-nanoseconds :duration)
    (select-keys (assoc descriptor :type :int64)
                 [:key :name :type :nullable?])

    descriptor))


(defn- physical-schema
  [schema]
  (assoc schema :fields (mapv physical-descriptor (:fields schema))))


(defn- physical-value
  [descriptor value]
  (when-some [value value]
    (case (:type descriptor)
      :struct
      (reduce (fn [result field]
                (assoc result
                  (:key field)
                  (physical-value field (get value (:key field)))))
              {}
              (:fields descriptor))

      :map
      (into {}
            (map (fn [[key item]]
                   [(physical-value (:key-type descriptor) key)
                    (physical-value (:value-type descriptor) item)]))
            value)

      (:list :fixed-size-list)
      (mapv #(physical-value (:element descriptor) %) value)

      :decimal
      (if (or (= 256 (:bit-width descriptor))
              (= :big-integer (:logical-type descriptor)))
        (str value)
        value)

      :time-nanoseconds
      (if (instance? LocalTime value)
        (.toNanoOfDay ^LocalTime value)
        value)

      :epoch-nanoseconds
      (if (instance? Instant value)
        (arrow/instant->nanos value)
        value)

      :duration
      (if (instance? Duration value)
        (arrow/duration->micros value)
        value)

      value)))


(defn- reduce-ipc [f init source schema]
  ;; The cursor retains the close hook without pinning the head of the lazy IPC sequence.
  (stream/reduce-batches f init (stream/view #(arrow/read-arrow-record-batches source schema) {})))


(defn- rewrite-batch! [writer record [n width] batch]
  (let [rows (mapv #(physical-value record %) batch)]
    (when (seq rows)
      (arrow/write writer rows))
    [(+ n (count rows))
     (reduce max width (map stream/estimated-bytes rows))]))


(defn prepare-ipc!
  "Rewrite logical IPC to Parquet-compatible Arrow values. Return the
  physical columns, record count and largest estimated physical row width."
  [source target schema]
  (let [columns (physical-schema schema)
        record  (assoc schema :type :struct)
        [records width]
        (stream/call-with-close
         (arrow/make-writer target columns)
         (fn [writer]
           (reduce-ipc (partial rewrite-batch! writer record) [0 1] source schema)))]
    {:columns columns :records records :max-row-bytes width}))


(defn- configure-duckdb!
  ([statement]
   (configure-duckdb! statement "128MB"))
  ([^Statement statement memory-limit]
   (.execute statement "SET threads=1")
   (.execute statement (str "SET memory_limit='" memory-limit "'"))))


(defn- streaming-duckdb ^Connection []
  (->> (doto (Properties.)
         (.setProperty "jdbc_stream_results" "true"))
       (DriverManager/getConnection "jdbc:duckdb:")))


(defn arrow-ipc->parquet!
  "Copy IPC to ZSTD Parquet. Standalone files preserve insertion order.
  A caller writing bounded physical parts may use a byte-sized row group."
  ([source target]
   (arrow-ipc->parquet! source target true))
  ([^Path source target preserve-order?]
   (stream/open-resources
    (fn [own! close!]
      (let [^RootAllocator allocator     (own! (RootAllocator.))
            ^FileChannel channel         (own! (FileChannel/open source (into-array OpenOption [StandardOpenOption/READ])))
            ^ArrowFileReader reader      (own! (ArrowFileReader. channel allocator))
            ^ArrowArrayStream stream     (own! (ArrowArrayStream/allocateNew allocator))
            ^DuckDBConnection connection (own! (DriverManager/getConnection "jdbc:duckdb:"))]
        (Data/exportArrayStream allocator reader stream)
        (.registerArrowStream connection "input" stream)
        (let [^Statement statement (own! (.createStatement connection))]
          ;; Ordered COPY cannot use a byte target. Use DuckDB's smallest row group
          ;; and leave space for the input vectors and compression of wide columns.
          (configure-duckdb! statement (if preserve-order? "192MB" "128MB"))
          (when-not preserve-order?
            (.execute statement "SET preserve_insertion_order=false"))
          (.execute statement
                    (str "COPY input TO "
                         (sql-literal target)
                         " (FORMAT PARQUET, COMPRESSION ZSTD, "
                         (if preserve-order? "ROW_GROUP_SIZE 2048" "ROW_GROUP_SIZE_BYTES '8MB'")
                         ")")))
        (close!)
        target)))))


(defn write-parts!
  "Write each physical IPC batch to a separate path supplied by part-path.
  Reuse one private IPC file and return the number of parts written."
  [^Path source columns part-path]
  (let [piece   (Files/createTempFile (.getParent (.toAbsolutePath source)) "part-" ".arrow" (make-array FileAttribute 0))
        dispose #(Files/deleteIfExists piece)
        write!  (fn [i rows]
                  (stream/call-with-close (arrow/make-writer piece columns) #(arrow/write % rows))
                  (arrow-ipc->parquet! piece (part-path i) false)
                  (inc i))
        n       (stream/on-failure dispose #(reduce-ipc write! 0 source columns))]
    (dispose)
    n))


(def ^:private parquet-datatypes
  {"BOOLEAN"                  :boolean
   "TINYINT"                  :int8
   "SMALLINT"                 :int16
   "INTEGER"                  :int32
   "BIGINT"                   :int64
   "UTINYINT"                 :uint8
   "USMALLINT"                :uint16
   "UINTEGER"                 :uint32
   "FLOAT"                    :float32
   "DOUBLE"                   :float64
   "VARCHAR"                  :string
   "DATE"                     :packed-local-date
   "TIME"                     :packed-local-time
   "TIMESTAMP"                :packed-local-date-time
   "TIMESTAMP WITH TIME ZONE" :packed-instant})


(defn- parquet-value [key-fn value]
  (cond
    (instance? Timestamp value)
    (.toLocalDateTime ^Timestamp value)

    (instance? OffsetDateTime value)
    (.toInstant ^OffsetDateTime value)

    (instance? DuckDBStruct value)
    (into {}
          (map (fn [[k v]]
                 [(key-fn k) (parquet-value key-fn v)]))
          (.getMap ^DuckDBStruct value))

    (instance? Map value)
    (into {}
          (map (fn [[k v]]
                 [(parquet-value key-fn k) (parquet-value key-fn v)]))
          value)

    (instance? Array value)
    (try (mapv #(parquet-value key-fn %) (.getArray ^Array value))
         (finally (.free ^Array value)))

    (instance? Blob value)
    (try (.getBytes ^Blob value 1 (Math/toIntExact (.length ^Blob value)))
         (finally (.free ^Blob value)))

    :else value))


(defn- parquet-layout [^ResultSetMetaData metadata key-fn datatypes]
  (let [indexes (range 1 (inc (.getColumnCount metadata)))
        columns (mapv #(key-fn (.getColumnLabel metadata (int %))) indexes)
        parsers (map (fn [index]
                       (let [type (.getColumnTypeName metadata (int index))]
                         (if (string/starts-with? type "DECIMAL(")
                           :decimal
                           (get datatypes type :object))))
                     indexes)]
    [columns {:parser-fn (zipmap columns parsers)}]))


(defn- configure-scan! [^Statement settings export?]
  (configure-duckdb! settings)
  (when export?
    ;; Preserve arrow.uuid through structs, lists and maps. Limit read-ahead
    ;; before Arrow sees the first wide batch.
    (.execute settings "SET arrow_lossless_conversion=true")
    (.execute settings "SET streaming_buffer_size='32KB'")))


(defn- open-scan [path export? consume]
  (stream/open-resources
   (fn [own! close!]
     (let [^Connection connection       (own! (streaming-duckdb))
           _                            (stream/call-with-close (.createStatement connection) #(configure-scan! % export?))
           ^PreparedStatement statement (own! (.prepareStatement connection "SELECT * FROM read_parquet(?, hive_partitioning=false)"))]
       (.setString statement 1 (str path))
       (consume (own! (.executeQuery statement)) own! close!)))))


(defn- materialize [^ResultSet result key-fn]
  (let [[columns options] (parquet-layout (.getMetaData result) key-fn parquet-datatypes)
        parser (ds/dataset-parser options)
        row    (LinkedHashMap.)]
    (while (.next result)
      (dotimes [index (count columns)]
        (.put row (nth columns index) (parquet-value key-fn (.getObject result (int (inc index))))))
      (ds-proto/add-row parser row))

    (if (pos? (count parser))
      @parser
      (do (doseq [column columns]
            (.put row column []))
          (ds/->dataset row options)))))


(defn read-dataset
  "Materialize a local Parquet file as one typed TMD dataset."
  [path key-fn]
  (open-scan path
             false
             (fn [result _ close!]
               (let [dataset (materialize result key-fn)]
                 (close!)
                 dataset))))


(defn- export-batches [path batch-size read-batches]
  (open-scan path
             true
             (fn [^DuckDBResultSet result own! close!]
               (let [^RootAllocator allocator (own! (RootAllocator.))
                     reader                   (own! (.arrowExportStream result allocator (int batch-size)))]
                 (read-batches reader (.getMetaData result) close!)))))


(def default-batch-size 256)


(defn check-batch-size!
  "Validate the external Parquet row limit before fetching or staging the input."
  [batch-size]
  (when-not (and (pos-int? batch-size) (<= batch-size stream/row-limit))
    (throw (ex-info (str ":batch-size must be an integer from 1 to " stream/row-limit ".")
                    {:batch-size batch-size}))))


(defn open-batches
  "Open a local Parquet cursor without a Collet manifest. Batch size is in rows."
  ([path key-fn]
   (open-batches path key-fn default-batch-size))
  ([path key-fn batch-size]
   ;; Limit native export before detaching columns. Slicing a wide result later
   ;; cannot reduce the memory already allocated by the Arrow reader.
   (check-batch-size! batch-size)
   (export-batches path
                   batch-size
                   (fn [reader metadata close!]
                     (let [[columns options] (parquet-layout metadata key-fn (assoc parquet-datatypes "UUID" :uuid))]
                       (arrow/reader->external-batches reader columns key-fn options close!))))))


(defn open-typed-batches
  "Open one bounded scan decoded with the caller's logical schema."
  [path columns batch-size]
  (check-batch-size! batch-size)
  (export-batches path
                  batch-size
                  (fn [reader _ close!]
                    (arrow/reader->dataset-seq reader columns close!))))
