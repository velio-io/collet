(ns collet.actions.file
  (:require
   [charred.api :as charred]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [collet.action :as action]
   [collet.actions.http :as http]
   [collet.arrow :as collet.arrow]
   [collet.parquet :as parquet]
   [collet.schema :as schema]
   [collet.stream :as stream]
   [collet.utils :as utils]
   [ham-fisted.lazy-noncaching :as lznc]
   [tech.v3.dataset :as ds]
   [tech.v3.dataset.protocols :as ds-proto]
   [tech.v3.datatype :as dtype]
   [tech.v3.libs.arrow :as arrow])
  (:import
   [charred JSONWriter]
   [clojure.lang BigInt ExceptionInfo Ratio]
   [java.io ByteArrayOutputStream File FilterInputStream
    IOException InputStream InputStreamReader OutputStream PushbackReader StringReader Writer]
   [java.net URI URISyntaxException]
   [java.nio ByteBuffer ByteOrder]
   [java.nio.channels Channels FileChannel]
   [java.nio.file AtomicMoveNotSupportedException CopyOption FileAlreadyExistsException
    FileSystemException FileVisitOption FileVisitResult Files FileSystems
    LinkOption NoSuchFileException OpenOption Path PathMatcher SimpleFileVisitor StandardCopyOption]
   [java.nio.file.attribute BasicFileAttributes FileAttribute PosixFileAttributes PosixFileAttributeView]
   [java.security DigestInputStream MessageDigest]
   [java.sql Time Timestamp]
   [java.time Instant]
   [java.util ArrayList Base64 Collection Date EnumSet HexFormat Locale PriorityQueue]
   [javax.imageio ImageIO ImageReader]
   [java.util.zip GZIPInputStream GZIPOutputStream ZipEntry ZipException ZipInputStream ZipOutputStream]
   [javax.imageio.stream MemoryCacheImageInputStream]))


(defn ->string
  "Converts the input to a string."
  ^String [x]
  (when-not (nil? x)
    (cond
      (string? x) x
      (keyword? x) (name x)
      (symbol? x) (name x)
      :else (.toString ^Object x))))


(def ^LinkOption/1 no-links
  (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))


(def ^FileAttribute/1 no-attributes
  (make-array FileAttribute 0))


(defn- local-path ^Path [path]
  (if (instance? Path path)
    path
    (.toPath (io/file path))))


(defn file-path ^Path [path]
  (let [absolute (.toAbsolutePath (local-path path))]
    (.normalize
     ^Path
     (reduce (fn [^Path parent ^Path component]
               (let [next-path (.resolve parent component)]
                 (if (= ".." (str component))
                   ;; Resolve the parent through the filesystem before following or replacing the leaf.
                   (.toRealPath next-path (make-array LinkOption 0))
                   next-path)))
             (.getRoot absolute)
             absolute))))


(defn file-receipt [path]
  (let [path (file-path path)]
    {:file-name (str (.getFileName path))
     :path      (str path)}))


(defn- atomic-replace! [^Path source ^Path target]
  (Files/move source target (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING])))


(defn- create-file-staging! ^Path [^Path target]
  (let [parent (.getParent target)]
    (Files/createDirectories parent no-attributes)
    (Files/createTempFile parent ".collet-" ".part" no-attributes)))


(defn- publish-staged-file! [^Path target overwrite? ^Path staging write!]
  (try
    (let [result (write! staging)]
      (if overwrite?
        (atomic-replace! staging target)
        (Files/createLink target staging))
      result)
    (finally
      (Files/deleteIfExists staging))))


(defn- publish-file! [target overwrite? write!]
  (publish-staged-file! target overwrite? (create-file-staging! target) write!))


(defn- prepare-file-copy! [input prepare!]
  (stream/on-failure #(when (instance? InputStream input) (.close ^InputStream input)) prepare!))


(defn- posix-attributes ^PosixFileAttributes [^Path path]
  (when-let [^PosixFileAttributeView view (Files/getFileAttributeView path PosixFileAttributeView no-links)]
    (try
      (.readAttributes view)
      (catch NoSuchFileException _ nil))))


(defn- publish-sink-file! [^Path target input write!]
  (let [parent  (.getParent target)
        wrapper (prepare-file-copy! input
                                    #(do
                                       (Files/createDirectories parent no-attributes)
                                       (Files/createTempDirectory parent ".collet-" no-attributes)))]
    (try
      (publish-staged-file!
       target
       true
       (.resolve ^Path wrapper "file")
       (fn [^Path staging]
         ;; A regular creation inside the private wrapper inherits the process umask.
         (prepare-file-copy! input #(Files/createFile staging no-attributes))
         (let [result (write! staging)]
           (when-let [attrs (posix-attributes target)]
             (when (.isRegularFile attrs)
               (Files/setPosixFilePermissions staging (.permissions attrs))))
           result)))
      (finally (Files/deleteIfExists wrapper)))))


(defn- check-max-bytes! [limit]
  (when (and (some? limit) (not (nat-int? limit)))
    (throw (ex-info ":max-bytes must be a non-negative integer." {}))))


(defn- limited-input ^InputStream [^InputStream input max-bytes]
  (check-max-bytes! max-bytes)
  (if (nil? max-bytes)
    input
    (let [remaining (volatile! (long max-bytes))
          checked   (fn [n]
                      (when (pos? n)
                        (when (neg? (vswap! remaining - n))
                          (throw (ex-info "File exceeds :max-bytes." {:max-bytes max-bytes}))))
                      n)]
      (proxy [FilterInputStream] [input]
        (read
          ([]
           (let [value (.read input)]
             (when (not= -1 value) (checked 1))
             value))
          ([^bytes buffer] (.read ^InputStream this buffer 0 (alength buffer)))
          ([^bytes buffer offset length]
           (let [length (if (< @remaining length) (inc @remaining) length)]
             (checked (.read input buffer (int offset) (int length))))))
        (skip [n]
          (checked (.skip input (long (if (< @remaining n) (inc @remaining) n)))))
        (markSupported [] false)
        (mark [_] nil)
        (reset [] (throw (IOException. "Mark/reset is unsupported for a byte-limited stream.")))))))


(defn copy-stream!
  "Copy without materializing; an optional byte limit is checked as bytes arrive."
  [^InputStream input ^OutputStream output max-bytes]
  (.transferTo (limited-input input max-bytes) output))


(defn- write-stream! [input ^Path staging max-bytes]
  (with-open [output (Files/newOutputStream staging (make-array OpenOption 0))]
    (copy-stream! input output max-bytes)))


(defn- copy-to-path! [input target overwrite? max-bytes]
  (publish-file! target overwrite? #(write-stream! input % max-bytes)))


(defn- file-read-target [destination]
  (when-not (string? destination)
    (throw (ex-info "File reads require :destination." {})))
  (file-path destination))


(defn stream-to-file
  "Write through a unique sibling staging file without closing the supplied stream."
  [^InputStream input {:keys [destination overwrite? max-bytes]}]
  (let [target (file-read-target destination)]
    (copy-to-path! input target overwrite? max-bytes)
    (file-receipt target)))


(defn- read-to-file! [^InputStream input {:keys [destination overwrite? max-bytes]}]
  (let [[target staging] (prepare-file-copy! input
                                             #(let [target (file-read-target destination)]
                                                [target (create-file-staging! target)]))]
    (publish-staged-file! target
                          overwrite?
                          staging
                          (fn [path]
                            (with-open [source input]
                              (write-stream! source path max-bytes))))
    (file-receipt target)))


(defn- read-edn-value [^PushbackReader reader]
  (let [eof   (Object.)
        opts  {:eof eof}
        value (edn/read opts reader)]
    (when (identical? eof value)
      (throw (ex-info "Expected one EDN value; input is empty." {})))
    (when-not (identical? eof (edn/read opts reader))
      (throw (ex-info "Expected one EDN value; input contains trailing data." {})))
    value))


(def ^:private edn-number-types
  #{Byte Short Integer Long Float Double BigInteger BigDecimal BigInt Ratio})


(def ^:private edn-date-types
  #{Date java.sql.Date Time Timestamp})


(defn- edn-scalar? [value]
  (or (nil? value)
      (boolean? value)
      (char? value)
      (string? value)
      (keyword? value)
      (symbol? value)
      (contains? edn-number-types (class value))
      (contains? edn-date-types (class value))
      (uuid? value)))


(defn- edn-value? [value]
  (or (edn-scalar? value) (and (map? value) (not (record? value))) (set? value) (sequential? value)))


(defn- write-edn! [^Writer writer value batches?]
  (let [checked-tokens (volatile! #{})]
    (binding [*out*                  writer
              *print-length*         nil
              *print-level*          nil
              *print-meta*           false
              *print-readably*       true
              *print-namespace-maps* false
              *print-dup*            false]
      (letfn [(items! [^String start xs ^String end]
                (.write writer start)
                (reduce (fn [first? item]
                          (when-not first? (.write writer " "))
                          (emit! item)
                          false)
                        true
                        xs)
                (.write writer end))
              (map! [entries]
                (.write writer "{")
                (reduce (fn [first? [key item]]
                          (when-not first? (.write writer ", "))
                          (emit! key)
                          (.write writer " ")
                          (emit! item)
                          false)
                        true
                        entries)
                (.write writer "}"))

              (emit! [value]
                (cond
                  (or (keyword? value) (symbol? value))
                  (let [token (str value)]
                    (when-not (contains? @checked-tokens value)
                      (when-not (try (= value (read-edn-value (PushbackReader. (StringReader. token))))
                                     (catch Exception _ false))
                        (throw (ex-info "Invalid EDN symbol or keyword." {:value-type (class value)})))
                      (when (and (< (count @checked-tokens) 128) (< (count token) 128))
                        (vswap! checked-tokens conj value)))
                    (.write writer token))

                  (edn-scalar? value) (pr value)
                  (and (map? value) (not (record? value))) (map! value)
                  (set? value) (items! "#{" value "}")
                  (vector? value) (items! "[" value "]")
                  (sequential? value) (items! "(" value ")")
                  :else (throw (ex-info "Unsupported EDN value." {:value-type (class value)}))))]
        (if batches?
          (items! "[" (eduction (mapcat ds/rows) value) "]")
          (emit! value))))))


(defn- csv-header
  "Use the short name of each column. Columns that would share it keep their namespace."
  [columns]
  (let [shared (frequencies (map ->string columns))]
    (map (fn [column]
           (let [short-name (->string column)]
             (if (and (< 1 (long (shared short-name))) (qualified-ident? column))
               (str (namespace column) "/" short-name)
               short-name)))
         columns)))


(defn- csv-batches! [batches writer header?]
  (let [write-row!      (charred/write-csv-rf writer {:close-writer? false})
        logical-batch   (collet.arrow/batch-reader (stream/reader-meta batches) {:text? true})
        [state columns] (reduce
                         (fn [[state columns column-set] dataset]
                           (let [dataset    (logical-batch dataset)
                                 names      (vec (ds/column-names dataset))
                                 first?     (nil? columns)
                                 columns    (or columns names)
                                 column-set (or column-set (set names))
                                 dataset    (cond
                                              (= columns names) dataset
                                              (= column-set (set names)) (ds/select-columns dataset columns)
                                              :else (throw (ex-info "CSV batches must have matching columns."
                                                                    {:expected columns :actual names})))
                                 state      (if (and first? header?)
                                              (write-row! state (csv-header columns))
                                              state)
                                 rows       (lznc/map #(lznc/map ->string %) (ds-proto/rowvecs dataset nil))]
                             [(reduce write-row! state rows) columns column-set]))
                         [(write-row!) nil nil]
                         batches)
        ;; Empty task results have a schema but no batches. Keep them empty for
        ;; condition checks and recover the header here without reopening the input.
        fields          (when (and header? (nil? columns))
                          (some-> (stream/schema batches)
                                  schema/complete
                                  :fields))]
    (write-row! (cond-> state (seq fields) (write-row! (csv-header (map :key fields)))))))


(defn dataset-seq->csv
  "Writes a sequence of datasets to a CSV file."
  [input file csv-header?]
  (stream/with-cursor [cursor input]
    (with-open [writer (io/writer file :encoding "UTF-8")]
      (csv-batches! cursor writer csv-header?))))


(defn- logical-batches [cursor options]
  (map (collet.arrow/batch-reader (stream/reader-meta cursor) options) cursor))


(defn- json-batches! [batches ^Writer writer]
  (with-open [^JSONWriter json ((charred/json-writer-fn {}) writer)]
    (.writeArray json (.iterator ^Iterable (stream/rows (logical-batches batches {:text? true}))))))


(defn- arrow-fields [dataset]
  (mapv (fn [column]
          [(ds-proto/column-name column) (dtype/elemwise-datatype column)])
        (.values ^java.util.Map dataset)))


(defn- decimal-metadata [dataset column]
  (let [metadata (arrow/decimal-column-metadata (get dataset column))]
    (when (nil? (:scale metadata))
      (throw (ex-info "Cannot infer a decimal column's scale from an empty or all-null batch."
                      {:column column})))
    metadata))


(defn- empty-arrow-batch [dataset]
  ;; TMD needs real buffers even for empty sliced columns.
  (ds/new-dataset
   (mapv (fn [[name datatype]]
           (ds/new-column name (dtype/make-container :jvm-heap datatype 0)))
         (arrow-fields dataset))))


(defn- check-native-columns [fields decimals dataset]
  ;; TMD exposes its ordered column list directly. Avoid constructing
  ;; map entries and full column metadata for each batch.
  (let [columns (.values ^java.util.Map dataset)]
    (when-not (and (= (count fields) (count columns))
                   (loop [index 0]
                     (if (= index (count fields))
                       true
                       (let [[name datatype] (nth fields index)
                             column          (nth columns index)]
                         (and (= name (ds-proto/column-name column))
                              (= datatype (dtype/elemwise-datatype column))
                              (recur (inc index)))))))
      (throw (ex-info "Arrow batches must have matching column names, order and datatypes."
                      {:expected fields :actual (arrow-fields dataset)}))))
  (doseq [[column expected] decimals]
    (let [actual (decimal-metadata dataset column)]
      (when (or (not= (:scale expected) (:scale actual))
                (> (:precision actual) (:precision expected))
                (> (:bit-width actual) (:bit-width expected)))
        (throw (ex-info "Decimal batches must fit the first batch's precision and scale."
                        {:column column :expected expected :actual actual})))))
  dataset)


(defn- columnar-batches [cursor format]
  ;; Validate native evidence as it arrives, even if discovery will
  ;; skip this batch. Sparse mapped columns are resolved across the sample.
  (lazy-seq
   (when-let [items (seq (drop-while #(and (empty? %) (nil? (stream/schema %))) cursor))]
     (let [dataset (first items)]
       (cond
         (empty? dataset) (cons dataset (columnar-batches (rest items) format))
         (and (= format :parquet) (::schema/mapped? (stream/schema dataset))) items
         :else
         (let [fields   (arrow-fields dataset)
               decimals (into []
                              (keep (fn [[column datatype]]
                                      (when (= :decimal datatype)
                                        [column (decimal-metadata dataset column)])))
                              fields)]
           (cons dataset
                 (keep #(when (if (ds/dataset? %) (pos? (ds/column-count %)) (seq %))
                          (check-native-columns fields decimals %))
                       (rest items)))))))))


(defn- native-batches [batches]
  ;; Return the sequence from its own frame. A local kept beside the write
  ;; would pin every batch until the file is finished.
  (loop [tail       (seq batches)
         empty-head nil]
    (if-let [head (first tail)]
      (if (pos? (ds/row-count head))
        (cons head (filter #(pos? (ds/row-count %)) (rest tail)))
        (recur (next tail) (or empty-head head)))
      (when empty-head [(empty-arrow-batch empty-head)]))))


(defn- arrow-batches! [batches path]
  ;; Empty IPC batches preceding data break TMD's concatenation. Emit a
  ;; single empty, buffer-backed batch only when the whole input is empty.
  (arrow/dataset-seq->stream! (str path) {:format :file} (native-batches batches)))


(def ^:private tmd-arrow-types
  "Column datatypes that the native TMD writer can describe."
  #{:int8 :int16 :int32 :int64 :uint8 :uint16 :uint32 :uint64 :float32 :float64 :boolean :string :text :uuid
    :decimal :instant :packed-instant :local-date :packed-local-date})


(defn- needs-inference? [batch]
  (and (ds/dataset? batch)
       (pos? (ds/row-count batch))
       (not-every? #(tmd-arrow-types (dtype/elemwise-datatype %)) (.values ^java.util.Map batch))))


(defn- infer-columns [input tails]
  (try
    (collet.arrow/infer-batches input tails)
    (catch ExceptionInfo e
      (let [{:keys [path] :as data} (ex-data e)]
        (throw (if (= :collet.error/arrow-schema-required (:collet.error/type data))
                 (ex-info (str "Cannot choose an Arrow type for the values at " (pr-str path) ".") data e)
                 e))))))


(defn- ipc-input
  "Describe the input for an IPC file. Without :columns the faster native writer is enough."
  [cursor format tails]
  (let [input  (collet.arrow/batch-input cursor nil (columnar-batches cursor format) tails)
        needs? (needs-inference? (first (drop-while #(zero? (collet.arrow/get-batch-size %)) (:batches input))))]
    (cond
      (and needs? (nil? (:columns input))) (infer-columns input tails)
      (and (= format :arrow) (not needs?)) (assoc input :columns nil)
      :else input)))


(defn- write-ipc! [cursor path format]
  (stream/call-with-writer-samples
   (fn [tails]
     (let [{:keys [columns physical? batches]} (ipc-input cursor format tails)]
       (if columns
         ;; TMD cannot infer logical types from empty, all-null or nested columns.
         (stream/call-with-close
          (collet.arrow/make-writer path columns)
          (fn [writer]
            (let [metadata (if physical? (stream/declared-meta columns) (stream/schema-meta {} columns))]
              ;; A loop in this closure retains the lazy head through the write.
              (run! #(collet.arrow/write writer (if (stream/replacement-schema %) % (with-meta % metadata))) batches))))
         (arrow-batches! batches path))))))


(defn- with-codec-staging [^Path directory suffix f]
  (let [path (if directory
               (Files/createTempFile directory ".collet-parquet-" suffix no-attributes)
               (Files/createTempFile "collet-parquet-" suffix no-attributes))]
    (try (f path) (finally (Files/deleteIfExists path)))))


(defn- parquet-batches! [batches path]
  (let [target (.toAbsolutePath (local-path path))]
    (with-codec-staging
     (.getParent target)
     ".arrow"
     (fn [ipc]
       (write-ipc! batches ipc :parquet)
       (parquet/arrow-ipc->parquet! ipc target)))))


(defn- write-tabular! [input path format csv-header? encoding]
  (stream/with-cursor [cursor input]
    (case format
      :arrow (write-ipc! cursor path :arrow)
      :parquet (parquet-batches! cursor path)
      (with-open [writer (io/writer (str path) :encoding encoding)]
        (case format
          :csv (csv-batches! cursor writer csv-header?)
          :json (json-batches! cursor writer))))))


(defn write-dataset
  "Writes the dataset to a file."
  [dataset file format csv-header?]
  (write-tabular! dataset file format csv-header? "UTF-8"))


(defn is-uri?
  "Returns true for a URI or a string that can be parsed as a URI."
  [x]
  (or (uri? x)
      (and (string? x)
           (try (URI. x) true (catch URISyntaxException _ false)))))


(defn- http-url? [value]
  (when (string? value)
    (try
      (let [uri (URI. value)]
        (and (.getHost uri)
             (#{"https" "http"}
              (some-> (.getScheme uri)
                      str/lower-case))))
      (catch URISyntaxException _ false))))


(defn- local-source? [input]
  (or (string? input) (instance? File input) (instance? Path input)))


(defn- open-local ^InputStream [input]
  (Files/newInputStream (local-path input) (make-array OpenOption 0)))


(defn- open-source ^InputStream [input options]
  (cond
    (instance? InputStream input) input
    (and (http-url? input) (not (.exists (io/file input))))
    (let [{:keys [status body]} (http/make-request (assoc options
                                                     :url input
                                                     :as :stream))]
      (if (and (integer? status) (<= 200 status 299) (instance? InputStream body))
        body
        (with-open [^InputStream _ (when (instance? InputStream body) body)]
          (throw (ex-info "HTTP download failed." {:status status})))))
    :else (open-local input)))


(defn- copy-source! [target input options]
  (publish-sink-file! target
                      input
                      (fn [staging]
                        (with-open [source (open-source input options)]
                          (write-stream! source staging nil)))))


(def input-param-spec
  [:or
   :string
   [:fn bytes?]
   utils/input-stream?
   utils/dataset?
   [:fn local-source?]
   [:fn edn-value?]])


(def sink-input-schema
  [:or
   :string
   :nil
   :boolean
   :keyword
   :symbol
   :map
   [:fn 'bytes?]
   [:fn 'number?]
   [:fn 'char?]
   [:fn 'inst?]
   [:fn 'uuid?]
   [:fn 'set?]
   [:fn 'sequential?]])


(def file-params-spec
  [:map
   [:input input-param-spec]
   [:file-name :string]
   [:folder {:optional true} :string]
   [:cat? {:optional true :default false} :boolean]
   [:format {:optional true} :keyword]
   [:csv-header? {:optional true :default false} :boolean]
   [:encoding {:optional true} :string]
   [:request-options {:optional true} :map]])


(action/defaction
  write-into-file
  "Write input to a local file and return its filename and path."
  {:malli/schema [:=> [:cat file-params-spec]
                  [:map [:file-name :string] [:path :string]]]
   ::action/type ::sink
   ::action/catalogue
   (assoc
     {:effects "filesystem write, plus network read for HTTP(S) inputs"
      :notes
      "Supports CSV, JSON, Arrow IPC, ZSTD Parquet, text, bytes, EDN, local paths, input streams and HTTP(S) downloads. Use :format :text for literal text. Omit :format for a byte-for-byte copy from a path, stream, or URL. UTF-8 is the default text encoding. A successful write replaces the destination after closing the staged output. Input streams are closed."
      :example {:name :write :params {:input [{:total 10}] :file-name "totals.json" :format :json}}}
     :params-schema (assoc-in file-params-spec [1 1] sink-input-schema))}
  [{:keys [input format file-name folder csv-header? cat? request-options encoding]
    :or   {encoding "UTF-8"}}]
  (let [file   (if folder (io/file folder file-name) (io/file file-name))
        target (.toPath (.getAbsoluteFile file))]
    (cond
      (= format :text)
      (do (when-not (string? input)
            (throw (ex-info "Text input must be a string." {})))
          (publish-sink-file! target input #(spit (str %) input :encoding encoding)))

      (= format :bytes)
      (do (when-not (bytes? input)
            (throw (ex-info "Bytes input must be a byte array." {})))
          (publish-sink-file! target input #(Files/write ^Path % ^bytes input ^OpenOption/1 (make-array OpenOption 0))))

      (= format :edn)
      (let [value (stream/writer-input input)]
        (publish-sink-file!
         target
         input
         (fn [staging]
           (with-open [writer (io/writer (str staging) :encoding encoding)]
             (if (or (ds/dataset? value) (utils/ds-seq? value))
               (stream/with-cursor [cursor value]
                 (write-edn! writer (logical-batches cursor nil) true))
               (write-edn! writer value false))))))

      (or (local-source? input) (instance? InputStream input))
      (when-not (and (local-source? input)
                     (Files/exists (local-path input) no-links)
                     (Files/exists target no-links)
                     (Files/isSameFile (local-path input) target))
        (copy-source! target input request-options))

      :else
      (do (when-not (#{:csv :json :arrow :parquet} format)
            (throw (ex-info "Tabular input requires :format :csv, :json, :arrow, or :parquet." {:format format})))
          (when-not (or (ds/dataset? input)
                        (stream/batch-source? input)
                        (and (map? input) (not (record? input)))
                        (sequential? input))
            (throw (ex-info "Expected records or datasets." {:format format})))
          (let [{:keys [shape data]} (stream/classify-input input)
                columns              (when (= :rows shape) (schema/complete (stream/schema data)))
                data                 (utils/make-dataset data {:cat? cat?})
                ;; Keep the faster native writer for columns it can describe.
                data                 (cond-> data
                                       (and columns (needs-inference? data)) (vary-meta stream/schema-meta columns))]
            (publish-sink-file! target input #(write-tabular! data % format csv-header? encoding)))))
    {:file-name file-name
     :path      (str target)}))


(def ^:private dataset-extensions
  {"csv" :csv "json" :json "edn" :edn "arrow" :arrow "parquet" :parquet})


(defn- extension [file-name]
  (some->> file-name
           (re-find #"\.([^./]+)$")
           second
           (#(.toLowerCase ^String % Locale/ROOT))))


(defn- content-format [{:keys [as format source-name]}]
  (or format
      (if (#{:dataset :batches} as)
        (get dataset-extensions (extension source-name) :csv)
        :bytes)))


(defn- parquet-stream->dataset [^InputStream input key-fn]
  (with-codec-staging
   nil
   ".parquet"
   (fn [path]
     (with-open [output (Files/newOutputStream path (make-array OpenOption 0))]
       (.transferTo input output))
     (parquet/read-dataset path key-fn))))


(defn- direct-parquet-path [source {:keys [as max-bytes] :as options}]
  (when (and (#{:dataset :batches} as) (= :parquet (content-format options)) (nil? max-bytes))
    (let [path (.toRealPath (local-path source) (make-array LinkOption 0))]
      (when-not (Files/isRegularFile path no-links)
        (throw (ex-info "Parquet reads require a regular file." {:path (str path)})))
      ;; DuckDB treats glob characters in a path as a wildcard.
      (when-not (re-find #"[?*\[\]\\]" (str path)) path))))


(defn parquet-batch-size
  "Resolve the row cap for a file or S3 batch read before transferring data."
  [{:keys [batch-size] :or {batch-size parquet/default-batch-size}}]
  (parquet/check-batch-size! batch-size)
  batch-size)


(defn- parquet-batches [path key-fn batch-size dispose]
  (stream/managed-view #(parquet/open-batches path key-fn batch-size) {} dispose))


(defn- staged-parquet-batches [^InputStream input {:keys [max-bytes keywordize] :or {keywordize true} :as options}]
  (let [[batch-size ^Path path]
        (prepare-file-copy!
         input
         #(do
            (when-not (= :parquet (content-format options))
              (throw (ex-info ":as :batches requires Parquet input." {:format (content-format options)})))
            [(parquet-batch-size options) (Files/createTempFile "collet-parquet-" ".parquet" no-attributes)]))
        dispose #(Files/deleteIfExists path)]
    (stream/on-failure dispose
                       #(stream/call-with-close input (fn [source] (write-stream! source path max-bytes))))
    (parquet-batches path (if keywordize keyword identity) batch-size dispose)))


(defn read-content
  "Shared decoder. Owns and closes input, except :stream which transfers ownership."
  [^InputStream input
   {:keys [as encoding max-bytes keywordize csv-header?]
    :or   {as :memory encoding "UTF-8" keywordize true csv-header? true}
    :as   options}]
  (cond
    (= as :stream) input
    (= as :file) (read-to-file! input options)
    (= as :batches) (staged-parquet-batches input options)
    :else
    (with-open [source input]
      (let [format (content-format options)
            input  (limited-input source max-bytes)
            key-fn (if keywordize keyword identity)]
        (when-not (case as
                    :memory (#{:bytes :text :json :edn} format)
                    :dataset (#{:csv :json :edn :arrow :parquet} format)
                    false)
          (throw (ex-info "Unsupported file read mode or format." {:as as :format format})))
        (let [result
              (case format
                :bytes (with-open [output (ByteArrayOutputStream.)]
                         (.transferTo input output)
                         (.toByteArray output))
                :parquet (parquet-stream->dataset input key-fn)
                :arrow (apply ds/concat-inplace
                              (arrow/stream->dataset-seq input
                                                         {:open-type           :input-stream
                                                          :close-input-stream? false
                                                          :text-as-strings?    true
                                                          :key-fn              key-fn}))
                (with-open [reader (InputStreamReader. (proxy [FilterInputStream] [input] (close [] nil))
                                                       ^String encoding)]
                  (case format
                    :text (slurp reader)
                    :csv (ds/->dataset reader {:file-type :csv :header-row? csv-header? :key-fn key-fn})
                    (:json :edn)
                    (let [value (if (= format :json)
                                  (charred/read-json reader :key-fn key-fn)
                                  (read-edn-value (PushbackReader. reader)))]
                      (if (= as :dataset)
                        (do (when-not (and (sequential? value) (every? map? value))
                              (throw (ex-info "Dataset input must contain records." {:format format})))
                            (ds/->dataset value))
                        value)))))]
          ;; Some formats can finish before the source's end (e.g. an IPC footer).
          (when (and max-bytes (#{:json :arrow} format))
            (.transferTo input (OutputStream/nullOutputStream)))
          result)))))


(action/defaction
  read-file
  "Read a local file into memory, a dataset, Parquet batches, a local copy, or a raw stream."
  {::action/type ::read
   ::action/catalogue
   {:params-schema [:map
                    [:path {:optional true} :string]
                    [:input {:optional true} [:or :string [:fn bytes?]]]
                    [:as {:optional true :default :memory} [:enum :memory :dataset :batches :file :stream]]
                    [:batch-size {:optional true :default 256} [:int {:min 1 :max 4096}]]
                    [:format {:optional true} [:enum :bytes :text :json :edn :csv :arrow :parquet]]
                    [:encoding {:optional true :default "UTF-8"} :string]
                    [:keywordize {:optional true :default true} :boolean]
                    [:csv-header? {:optional true :default true} :boolean]
                    [:max-bytes {:optional true} [:int {:min 0}]]
                    [:destination {:optional true} :string]
                    [:overwrite? {:optional true} :boolean]]
    :result-schema :any
    :effects "filesystem read, plus a write in :file mode"
    :notes
    "Supply :path or :input. Memory mode defaults to bytes. Dataset mode returns one in-memory dataset and infers CSV, JSON, EDN, Arrow IPC, or Parquet from the filename with CSV as fallback. Use :as :batches for a task-scoped sequence of Parquet datasets consumed by mapper or sink. In batch mode :batch-size limits rows per batch (1 to 4096, default 256). Explicit :format takes precedence. Capped and non-seekable Parquet inputs use temporary local storage. :max-bytes limits source bytes. File mode requires :destination and rejects overwrite by default. Stream mode transfers ownership to the caller. Consume that stream within the task."
    :example {:name :read :params {:path "./input.csv" :as :dataset}}}}
  [{:keys [path input] :as options}]
  (let [source (if (contains? options :input) input path)]
    (cond
      (local-source? source)
      (let [options (assoc options :source-name (str source))]
        (if-let [parquet-path (direct-parquet-path source options)]
          (let [key-fn (if (get options :keywordize true) keyword identity)]
            (if (= :batches (:as options))
              (parquet-batches parquet-path key-fn (parquet-batch-size options) nil)
              (parquet/read-dataset parquet-path key-fn)))
          (read-content (open-local source) options)))

      (or (bytes? source) (instance? InputStream source))
      (read-content (io/input-stream source) options)

      :else (throw (ex-info "File reads require a local path, a byte array, or an input stream." {})))))


(action/defaction inspect-image
  "Read and validate a PNG or JPEG and describe its original bytes"
  {::action/catalogue {:params-schema
                       [:map
                        [:input {:optional true} [:or :string [:fn bytes?]]]
                        [:path {:optional true} :string]
                        [:max-bytes {:optional true} [:int {:min 1}]]
                        [:max-pixels {:optional true} [:int {:min 1}]]
                        [:base64? {:optional true} :boolean]]
                       :effects "reads input path or stream"
                       :notes   "Accepts a path, byte array or owned input stream. Returns detected format, MIME type, dimensions, size and SHA-256. Set :base64? to also encode the original bytes."
                       :example {:name :image :params {:path "./sample.jpg" :max-bytes 3000000}}}}
  [{:keys [input path max-bytes max-pixels base64?]
    :or   {max-bytes 10485760 max-pixels 25000000}}]
  (let [bytes (read-file {:input (or input path) :max-bytes max-bytes})]
    (when-not (pos-int? max-pixels)
      (throw (ex-info ":max-pixels must be positive." {})))
    (with-open [stream (MemoryCacheImageInputStream. (io/input-stream bytes))]
      (let [readers (ImageIO/getImageReaders stream)]
        (when-not (.hasNext readers)
          (throw (ex-info "Input is not a supported image." {})))
        (let [^ImageReader reader (.next readers)]
          (try
            (.setInput reader stream)
            (let [format (case (str/lower-case (.getFormatName reader))
                           "png" :png
                           ("jpg" "jpeg") :jpeg
                           (throw (ex-info "Expected a PNG or JPEG image." {})))
                  width  (.getWidth reader 0)
                  height (.getHeight reader 0)]
              (when (> (* (long width) height) max-pixels)
                (throw (ex-info "Image exceeds :max-pixels." {:max-pixels max-pixels})))
              (.read reader 0)
              (cond-> {:format     format
                       :mime-type  (str "image/" (name format))
                       :width      width
                       :height     height
                       :size-bytes (alength ^bytes bytes)
                       :sha256     (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") bytes))}
                base64? (assoc :base64 (.encodeToString (Base64/getEncoder) bytes))))
            (finally
              (.dispose reader))))))))


(action/defaction decode-base64
  "Decode base64 text into original bytes"
  {::action/catalogue {:params-schema [:map [:input :string]]
                       :effects       "pure"
                       :notes         "Returns a byte array. Pass :format :bytes to file or S3 sinks."
                       :example       {:name :bytes :params {:input "aGk="}}}}
  [{:keys [input]}]
  (.decode (Base64/getDecoder) ^String input))


(action/defaction stat-file
  "Inspect local file metadata without following symlinks"
  {::action/type      ::stat
   ::action/catalogue {:params-schema [:map [:path :string]]
                       :result-schema :map
                       :effects       "filesystem read"
                       :notes
                       "Returns :file-name, :path, :size-bytes, :modified-at (ISO UTC), and :type (:file, :directory, or :symlink). Missing paths fail."
                       :example       {:name :stat :params {:path "./input.csv"}}}}
  [{:keys [path]}]
  (let [p                          (file-path path)
        ^BasicFileAttributes attrs (Files/readAttributes p BasicFileAttributes ^LinkOption/1 no-links)]
    (merge (file-receipt path)
           {:size-bytes  (.size attrs)
            :modified-at (str (.toInstant (.lastModifiedTime attrs)))
            :type        (cond (.isSymbolicLink attrs) :symlink
                               (.isDirectory attrs) :directory
                               :else :file)})))


(action/defaction exists-file?
  "Check whether a local path exists"
  {::action/type      ::exists?
   ::action/catalogue {:params-schema [:map [:path :string]]
                       :result-schema :boolean
                       :effects       "filesystem read"
                       :notes         "Checks the path itself, including a dangling symlink."
                       :example       {:name :exists? :params {:path "./input.csv"}}}}
  [{:keys [path]}]
  (Files/exists (file-path path) no-links))


(defn listing-filter
  "Compile a listing predicate once. Names are relative paths or object keys."
  [{:keys [prefix glob extensions min-size max-size modified-after modified-before]}]
  (when (some some? [prefix glob extensions min-size max-size modified-after modified-before])
    (let [fs         (FileSystems/getDefault)
          matcher    (when glob (.getPathMatcher fs (str "glob:" glob)))
          extensions (when extensions
                       (into #{} (map #(-> (str/replace % #"^\." "") (.toLowerCase Locale/ROOT))) extensions))
          instant    #(if (instance? Instant %) % (Instant/parse %))
          after      (some-> modified-after
                             instant)
          before     (some-> modified-before
                             instant)]
      (fn [{:keys [file-name size-bytes modified-at relative-path key]}]
        (let [name (or relative-path key file-name)]
          (and (or (nil? prefix) (str/starts-with? name prefix))
               (or (nil? matcher) (.matches ^PathMatcher matcher (.getPath fs name (make-array String 0))))
               (or (nil? extensions) (contains? extensions (extension file-name)))
               (or (nil? min-size) (<= min-size size-bytes))
               (or (nil? max-size) (<= size-bytes max-size))
               (or (nil? after) (.isAfter ^Instant (instant modified-at) after))
               (or (nil? before) (.isBefore ^Instant (instant modified-at) before))))))))


(defn listing-dataset [columns rows]
  (ds/->dataset (into (array-map)
                      (map (fn [column] [column (mapv column rows)]))
                      columns)
                {:parser-fn (into {} (map (fn [column] [column (if (= column :size-bytes) :int64 :string)])) columns)}))


(def listing-columns
  [:file-name :path :relative-path :size-bytes :modified-at])


(defn- walk-tree! [^Path root depth {:keys [enter file leave]}]
  (Files/walkFileTree
   root
   (EnumSet/noneOf FileVisitOption)
   (int depth)
   (proxy [SimpleFileVisitor] []
     (preVisitDirectory [dir attrs]
       (when enter (enter dir attrs))
       FileVisitResult/CONTINUE)
     (visitFile [path attrs]
       (when file (file path attrs))
       FileVisitResult/CONTINUE)
     (postVisitDirectory [dir error]
       (when error (throw error))
       (when leave (leave dir))
       FileVisitResult/CONTINUE))))


(action/defaction list-files
  "List local file metadata as a dataset"
  {::action/type      ::list
   ::action/catalogue {:params-schema
                       [:map
                        [:path :string]
                        [:recursive? {:optional true} :boolean]
                        [:prefix {:optional true} :string]
                        [:glob {:optional true} :string]
                        [:extensions {:optional true} [:sequential :string]]
                        [:min-size {:optional true} [:int {:min 0}]]
                        [:max-size {:optional true} [:int {:min 0}]]
                        [:modified-after {:optional true} :string]
                        [:modified-before {:optional true} :string]
                        [:page-size {:optional true} [:int {:min 1}]]
                        [:limit {:optional true} [:int {:min 0}]]]
                       :result-schema :any
                       :effects       "filesystem read"
                       :notes         "All matching files are returned in path order; :limit applies after filters. :page-size is accepted for interface compatibility; local traversal has no storage pages. Symlinks are excluded. Empty listings preserve columns."
                       :example       {:name :list :params {:path "./inbox" :extensions ["csv"]}}}}
  [{:keys [path recursive? limit page-size prefix glob extensions modified-after modified-before]
    :as   options}]
  (when (and limit (not (nat-int? limit)))
    (throw (ex-info ":limit must be a non-negative integer." {})))

  (when (and page-size (not (pos-int? page-size)))
    (throw (ex-info ":page-size must be positive." {})))

  (let [root (file-path path)]
    (when-not (Files/isDirectory root no-links)
      (throw (ex-info "Listing requires a directory, not a symlink." {:path path})))

    (if (= 0 limit)
      (listing-dataset listing-columns [])
      (let [matches?             (listing-filter options)
            depth                (if recursive? Integer/MAX_VALUE 1)
            heap                 (when limit
                                   (PriorityQueue. 11 (fn [a b]
                                                        (compare (first b) (first a)))))
            ^Collection selected (or heap (ArrayList.))]
        (walk-tree! root
                    depth
                    {:file (fn [^Path p ^BasicFileAttributes attrs]
                             (when (and (.isRegularFile attrs)
                                        (or (nil? matches?)
                                            (matches? {:relative-path (when (or prefix glob) (str (.relativize root p)))
                                                       :file-name     (when extensions (str (.getFileName p)))
                                                       :size-bytes    (.size attrs)
                                                       :modified-at   (when (or modified-before modified-after)
                                                                        (.toInstant (.lastModifiedTime attrs)))})))
                               (let [absolute (str p)]
                                 (when (or (nil? heap)
                                           (< (.size heap) limit)
                                           (neg? (compare absolute (first (.peek heap)))))
                                   (when (and heap (= (.size heap) limit)) (.poll heap))
                                   (.add selected [absolute p attrs])))))})
        (listing-dataset
         listing-columns
         (mapv (fn [[absolute ^Path p ^BasicFileAttributes attrs]]
                 {:path          absolute
                  :relative-path (str (.relativize root p))
                  :file-name     (str (.getFileName p))
                  :size-bytes    (.size attrs)
                  :modified-at   (str (.toInstant (.lastModifiedTime attrs)))})
               (sort-by first selected)))))))


(action/defaction mkdir
  "Create a local directory and its parents"
  {::action/catalogue {:params-schema [:map [:path :string]]
                       :result-schema [:map [:file-name :string] [:path :string]]
                       :effects       "filesystem write"
                       :notes         "An existing directory succeeds."
                       :example       {:name :mkdir :params {:path "./reports"}}}}
  [{:keys [path]}]
  (Files/createDirectories (file-path path) no-attributes)
  (file-receipt path))


(action/defaction temp-file
  "Create a unique temporary file"
  {::action/catalogue {:params-schema
                       [:map
                        [:folder {:optional true} :string]
                        [:prefix {:optional true} :string]
                        [:suffix {:optional true} :string]]
                       :result-schema [:map [:file-name :string] [:path :string]]
                       :effects       "filesystem write"
                       :notes
                       "Uses the system temporary directory unless :folder is supplied. The caller removes the file."
                       :example       {:name :temp-file :params {}}}}
  [{:keys [folder prefix suffix] :or {prefix "collet-" suffix ".tmp"}}]
  (file-receipt (str (if folder
                       (Files/createTempFile (file-path folder) prefix suffix no-attributes)
                       (Files/createTempFile prefix suffix no-attributes)))))


(action/defaction temp-dir
  "Create a unique temporary directory"
  {::action/catalogue {:params-schema [:map [:folder {:optional true} :string] [:prefix {:optional true} :string]]
                       :result-schema [:map [:file-name :string] [:path :string]]
                       :effects       "filesystem write"
                       :notes
                       "Uses the system temporary directory unless :folder is supplied. The caller removes the directory."
                       :example       {:name :temp-dir :params {}}}}
  [{:keys [folder prefix] :or {prefix "collet-"}}]
  (file-receipt (str (if folder
                       (Files/createTempDirectory (file-path folder) prefix no-attributes)
                       (Files/createTempDirectory prefix no-attributes)))))


(defn- existing-location ^Path [^Path path]
  (if (Files/exists path no-links)
    (.toRealPath path (make-array LinkOption 0))
    (.resolve (existing-location (.getParent path)) (.getFileName path))))


(defn- inside-source? [^Path source ^Path target]
  (or (.startsWith target source)
      (and (Files/isDirectory source no-links)
           (.startsWith (existing-location target) (existing-location source)))))


(defn- require-regular-file! [path ^BasicFileAttributes attrs]
  (when-not (.isRegularFile attrs)
    (throw (ex-info "Source contains a symbolic link or special file." {:path (str path)}))))


(defn- copy-path-to-staging! [^Path source ^Path staging options]
  (Files/copy source
              staging
              ^CopyOption/1
              (into-array CopyOption
                          (into [LinkOption/NOFOLLOW_LINKS StandardCopyOption/REPLACE_EXISTING] options))))


(defn- copy-entry-to-staging! [^Path source ^Path staging]
  (copy-path-to-staging! source staging [])
  (require-regular-file! source (Files/readAttributes staging BasicFileAttributes ^LinkOption/1 no-links)))


(defn- transfer-paths [{:keys [path destination recursive? overwrite?]}]
  (let [source (file-path path)
        target (file-path destination)]
    (when (inside-source? source target)
      (throw (ex-info "Destination must be outside the source." {})))
    (when (and (Files/isDirectory source no-links)
               (.startsWith (existing-location source) (existing-location target)))
      (throw (ex-info "Source and destination directory trees must not overlap." {})))
    (when (and (Files/exists target no-links) (not overwrite?))
      (throw (ex-info "Destination already exists." {:destination destination})))
    (when (and (Files/isDirectory source no-links) (not recursive?))
      (throw (ex-info "Directory transfer requires :recursive? true." {})))
    [source target]))


(defn- transfer-tree-entries! [^Path source ^Path target transfer-file!]
  (let [destination (fn ^Path [^Path path]
                      (.resolve target (.relativize source path)))]
    (walk-tree! source
                Integer/MAX_VALUE
                {:enter (fn [path _]
                          (Files/createDirectories (destination path) no-attributes))
                 :file  (fn [path attrs]
                          (transfer-file! path (destination path) attrs))})))


(defn- delete-tree! [path]
  (walk-tree! path
              Integer/MAX_VALUE
              {:file  (fn [path _] (Files/delete path))
               :leave #(Files/delete %)}))


(defn- existing-directory ^Path [^Path directory]
  (loop [directory directory]
    (if (Files/isDirectory directory (make-array LinkOption 0))
      directory
      (recur (.getParent directory)))))


(defn- create-directory-staging! ^Path [source ^Path target]
  (try
    (Files/createTempDirectory (existing-directory (.getParent target)) ".collet-" no-attributes)
    (catch FileSystemException error
      ;; A writable destination can have a read-only parent.
      (let [temp (file-path (System/getProperty "java.io.tmpdir"))]
        (when (or (inside-source? source temp) (inside-source? target temp))
          (throw error))
        (Files/createTempDirectory temp ".collet-" no-attributes)))))


(defn- with-directory-staging [source target f]
  (let [staging (create-directory-staging! source target)]
    (try
      (f staging)
      (finally
        (when (Files/exists staging no-links)
          (delete-tree! staging))))))


(defn- stage-tree! [source staging]
  (transfer-tree-entries! source
                          staging
                          (fn [path destination attrs]
                            (require-regular-file! path attrs)
                            (copy-entry-to-staging! path destination))))


(defn- move-leaf! [^Path source ^Path target overwrite?]
  (let [stage! (fn []
                 (when-not (or (Files/isRegularFile source no-links) (Files/isSymbolicLink source))
                   (throw (ex-info "Cannot stage a special file during move." {:path (str source)})))
                 (publish-file! target
                                overwrite?
                                #(copy-path-to-staging! source % [StandardCopyOption/COPY_ATTRIBUTES])))]
    (if overwrite?
      (try (atomic-replace! source target)
           (catch AtomicMoveNotSupportedException _
             (stage!)
             (Files/delete source)))

      (do (if (Files/isSymbolicLink source)
            (Files/createSymbolicLink target (Files/readSymbolicLink source) no-attributes)
            (try (Files/createLink target source)
                 (catch FileAlreadyExistsException error (throw error))
                 (catch FileSystemException _ (stage!))))
          (Files/delete source)))))


(defn- directory-key [^Path path]
  (let [^BasicFileAttributes attrs (Files/readAttributes path BasicFileAttributes ^LinkOption/1 no-links)]
    (when (.isDirectory attrs)
      (.fileKey attrs))))


(defn- publish-moved-directory! [^Path source ^Path staging target modified-at]
  (let [source-attrs  (posix-attributes source)
        staging-attrs (posix-attributes staging)]
    (Files/setLastModifiedTime staging modified-at)
    (try
      (when (and source-attrs staging-attrs)
        (Files/setPosixFilePermissions staging (.permissions source-attrs)))
      (atomic-replace! staging target)
      (finally
       ;; Restore write access for staging cleanup if publication failed.
       (when (and staging-attrs (Files/exists staging no-links))
         (Files/setPosixFilePermissions staging (.permissions staging-attrs)))))))


(defn- copy-and-publish-directory! [^Path source target]
  (let [modified-at (Files/getLastModifiedTime source no-links)]
    (with-directory-staging source
                            target
                            (fn [^Path wrapper]
                              (let [staging (.resolve wrapper "tree")]
                                (stage-tree! source staging)
                                (publish-moved-directory! source staging target modified-at))))))


(defn- rename-or-copy-directory! [source target]
  (try
    (atomic-replace! source target)
    false
    (catch AtomicMoveNotSupportedException _
      (copy-and-publish-directory! source target)
      true)))


(defn- remove-directory-reservation! [^Path target reservation ^Throwable error]
  (try
    (when (= reservation (directory-key target))
      (Files/deleteIfExists target))
    (catch Exception cleanup
      (.addSuppressed error cleanup))))


(defn- move-directory! [source ^Path target overwrite?]
  (let [reservation (when-not overwrite?
                      ;; Atomic rename can replace an empty directory, so claim it first.
                      (Files/createDirectory target no-attributes)
                      (directory-key target))
        copied?     (try
                      (rename-or-copy-directory! source target)
                      (catch Throwable error
                        (when reservation
                          (remove-directory-reservation! target reservation error))
                        (throw error)))]
    (when copied?
      (delete-tree! source))))


(defn- claim-copy-destination! [^Path target]
  (when-not (Files/exists target no-links)
    (Files/createDirectories (.getParent target) no-attributes)
    (try
      (Files/createDirectory target no-attributes)
      (catch FileAlreadyExistsException _ nil))))


(defn- try-publish-new-tree! [staging target overwrite?]
  (let [reservation (directory-key target)
        published?  (try
                      (atomic-replace! staging target)
                      true
                      (catch AtomicMoveNotSupportedException _ false)
                      (catch FileAlreadyExistsException _ false)
                      (catch Throwable error
                        (when reservation
                          (remove-directory-reservation! target reservation error))
                        (throw error)))]
    (when (and (not published?) (not overwrite?) (not= reservation (directory-key target)))
      (throw (FileAlreadyExistsException. (str target))))
    published?))


(defn- publish-copied-tree! [staging target overwrite?]
  (let [claimed? (claim-copy-destination! target)]
    (when-not (or claimed? overwrite?)
      (throw (FileAlreadyExistsException. (str target))))
    (when-not (and claimed? (try-publish-new-tree! staging target overwrite?))
      (transfer-tree-entries! staging
                              target
                              (fn [path destination _]
                                (move-leaf! path destination overwrite?))))))


(defn- copy-tree! [source target overwrite?]
  (with-directory-staging source
                          target
                          (fn [^Path wrapper]
                            ;; The child is created with ordinary directory permissions.
                            (let [staging (.resolve wrapper "tree")]
                              (stage-tree! source staging)
                              (publish-copied-tree! staging target overwrite?)))))


(action/defaction copy-file
  "Copy a local file or directory"
  {::action/type      ::copy
   ::action/catalogue {:params-schema
                       [:map
                        [:path :string]
                        [:destination :string]
                        [:overwrite? {:optional true} :boolean]
                        [:recursive? {:optional true} :boolean]]
                       :result-schema [:map [:file-name :string] [:path :string]]
                       :effects       "filesystem write"
                       :notes         "Directories require :recursive? true. Symbolic links and special files are rejected before publishing the copy. Existing destinations require :overwrite? true."
                       :example       {:name :copy :params {:path "./input.csv" :destination "./backup.csv"}}}}
  [{:keys [overwrite?] :as options}]
  (let [[^Path source target] (transfer-paths options)]
    (if (Files/isDirectory source no-links)
      (copy-tree! source target overwrite?)
      (do
        (require-regular-file! source (Files/readAttributes source BasicFileAttributes ^LinkOption/1 no-links))
        (publish-file! target overwrite? #(copy-entry-to-staging! source %))))
    (file-receipt (str target))))


(action/defaction move-file
  "Move or rename a local file or directory"
  {::action/type      ::move
   ::action/catalogue {:params-schema
                       [:map
                        [:path :string]
                        [:destination :string]
                        [:overwrite? {:optional true} :boolean]
                        [:recursive? {:optional true} :boolean]]
                       :result-schema [:map [:file-name :string] [:path :string]]
                       :effects       "filesystem write and delete"
                       :notes         "Directories require :recursive? true. Existing destinations require :overwrite? true."
                       :example       {:name :move :params {:path "./input.csv" :destination "./archive.csv"}}}}
  [{:keys [overwrite?] :as options}]
  (let [[source ^Path target] (transfer-paths options)]
    (Files/createDirectories (.getParent target) no-attributes)
    (if (Files/isDirectory source no-links)
      (move-directory! source target overwrite?)
      (move-leaf! source target overwrite?))
    (file-receipt (str target))))


(action/defaction delete-file
  "Delete a local file or directory"
  {::action/type      ::delete
   ::action/catalogue {:params-schema [:map [:path :string] [:recursive? {:optional true} :boolean]]
                       :result-schema :boolean
                       :effects       "filesystem delete"
                       :notes         "Returns whether the path was removed; missing paths return false. Nonempty directories require :recursive? true. Does not follow directory symlinks."
                       :example       {:name :delete :params {:path "./temporary.csv"}}}}
  [{:keys [path recursive?]}]
  (let [p (file-path path)]
    (when (nil? (.getParent p))
      (throw (ex-info "Cannot delete a filesystem root." {})))
    (if (and recursive? (Files/isDirectory p no-links))
      (do (delete-tree! p)
          true)
      (Files/deleteIfExists p))))


(action/defaction checksum
  "Compute a streaming file checksum"
  {::action/catalogue {:params-schema [:map [:path :string] [:algorithm {:optional true} :string]]
                       :result-schema [:map [:algorithm :string] [:checksum :string] [:path :string]]
                       :effects       "filesystem read"
                       :notes         "Defaults to SHA-256; :algorithm is a Java MessageDigest algorithm name. Returns lowercase hexadecimal."
                       :example       {:name :checksum :params {:path "./input.csv"}}}}
  [{:keys [path algorithm] :or {algorithm "SHA-256"}}]
  (let [digest (MessageDigest/getInstance algorithm)]
    (with-open [input (DigestInputStream. (io/input-stream path) digest)]
      (.transferTo input (OutputStream/nullOutputStream)))
    {:algorithm algorithm
     :checksum  (.formatHex (HexFormat/of) (.digest digest))
     :path      (str (file-path path))}))


(defn- check-archive-target [^Path root name]
  (let [entry  (.getPath (FileSystems/getDefault) name (make-array String 0))
        target (.normalize (.resolve root entry))]
    (when (or (.isAbsolute entry)
              (str/includes? name "\\")
              (re-find #"^[A-Za-z]:" name)
              (not (.startsWith target root)))
      (throw (ex-info "Unsafe archive entry path." {:entry name})))
    (loop [part target]
      (when (and part (.startsWith part root))
        (when (Files/isSymbolicLink part)
          (throw (ex-info "Archive destination contains a symbolic link." {:entry name})))
        (recur (.getParent part))))
    target))


(action/defaction zip-file
  "Create a ZIP archive from a file or directory"
  {::action/type      ::zip
   ::action/catalogue {:params-schema
                       [:map [:path :string] [:destination :string] [:overwrite? {:optional true} :boolean]]
                       :result-schema [:map [:file-name :string] [:path :string]]
                       :effects       "filesystem read and write"
                       :notes         "Directory contents use relative entry names. Symlinks and a destination inside the source are rejected. Existing destinations require :overwrite? true."
                       :example       {:name :zip :params {:path "./reports" :destination "./reports.zip"}}}}
  [{:keys [path destination overwrite?]}]
  (let [root       (file-path path)
        directory? (Files/isDirectory root no-links)
        base       (if directory? root (.getParent root))
        target     (file-path destination)]
    (when (inside-source? root target)
      (throw (ex-info "ZIP destination must be outside the source." {})))

    (publish-file!
     target
     overwrite?
     (fn [staging]
       (with-open [out (ZipOutputStream. (io/output-stream (str staging)))]
         (letfn [(entry! [^Path p directory?]
                   (let [name (str (str/replace (str (.relativize base p)) "\\" "/")
                                   (when directory? "/"))]
                     (.putNextEntry out (ZipEntry. name))
                     (when-not directory?
                       (with-open [in (Files/newInputStream p no-links)]
                         (.transferTo in out)))
                     (.closeEntry out)))]
           (walk-tree! root
                       Integer/MAX_VALUE
                       {:enter (fn [p _] (when-not (= p root) (entry! p true)))
                        :file  (fn [p attrs]
                                 (require-regular-file! p attrs)
                                 (entry! p false))})))))
    (file-receipt destination)))


(defn- malformed-zip! []
  (throw (ZipException. "Malformed ZIP central directory.")))


(defn- zip-buffer ^ByteBuffer [size]
  (.order (ByteBuffer/allocate (int size)) ByteOrder/LITTLE_ENDIAN))


(defn- read-zip-record! [^FileChannel archive ^ByteBuffer buffer offset]
  (.clear buffer)
  (loop [offset (long offset)]
    (when (.hasRemaining buffer)
      (let [n (.read archive buffer offset)]
        (when (neg? n) (malformed-zip!))
        (recur (+ offset n)))))
  buffer)


(defn- zip-short [^ByteBuffer buffer offset]
  (Short/toUnsignedInt (.getShort buffer (int offset))))


(defn- zip-directory [^FileChannel archive]
  (let [size           (.size archive)
        tail-start     (max 0 (- size 22 65535))
        tail           (zip-buffer (- size tail-start))
        _              (read-zip-record! archive tail tail-start)
        eocd           (loop [i (- (.capacity tail) 22)]
                         (cond
                           (neg? i) (malformed-zip!)
                           (and (= 0x06054b50 (.getInt tail (int i)))
                                (= (zip-short tail (+ i 20)) (- (.capacity tail) i 22))) i
                           :else (recur (dec i))))
        eocd-offset    (+ tail-start eocd)
        locator-offset (- eocd-offset 20)
        locator        (zip-buffer 20)]
    (when-not (and (zero? (zip-short tail (+ eocd 4)))
                   (zero? (zip-short tail (+ eocd 6)))
                   (= (zip-short tail (+ eocd 8)) (zip-short tail (+ eocd 10))))
      (malformed-zip!))

    (if (and (not (neg? locator-offset))
             (do (read-zip-record! archive locator locator-offset)
                 (= 0x07064b50 (.getInt locator 0))))
      (let [end-offset (.getLong locator 8)
            end64      (zip-buffer 56)]
        (when-not (and (zero? (.getInt locator 4))
                       (= 1 (.getInt locator 16))
                       (<= 0 end-offset (- locator-offset 56)))
          (malformed-zip!))
        (read-zip-record! archive end64 end-offset)
        (when-not (and (= 0x06064b50 (.getInt end64 0))
                       (= (.getLong end64 4) (- locator-offset end-offset 12))
                       (zero? (.getInt end64 16))
                       (zero? (.getInt end64 20))
                       (= (.getLong end64 24) (.getLong end64 32)))
          (malformed-zip!))
        {:start   (.getLong end64 48)
         :size    (.getLong end64 40)
         :end     end-offset
         :entries (.getLong end64 32)})

      {:start   (Integer/toUnsignedLong (.getInt tail (int (+ eocd 16))))
       :size    (Integer/toUnsignedLong (.getInt tail (int (+ eocd 12))))
       :end     eocd-offset
       :entries (zip-short tail (+ eocd 10))})))


(defn- check-zip-entry-limit! [entries max-entries]
  (when (> entries max-entries)
    (throw (ex-info "Archive exceeds :max-entries." {:max-entries max-entries}))))


(defn- validate-zip-directory! [^FileChannel archive max-entries]
  (let [{:keys [start size end entries]} (zip-directory archive)
        header (zip-buffer 46)]
    (when-not (and (<= 0 start end) (= size (- end start)) (not (neg? entries)))
      (malformed-zip!))
    (check-zip-entry-limit! entries max-entries)
    (loop [offset start
           count  0]
      (if (= offset end)
        (when-not (= count entries) (malformed-zip!))
        (do
          (check-zip-entry-limit! (inc count) max-entries)
          (when (< (- end offset) 46) (malformed-zip!))
          (read-zip-record! archive header offset)
          (when-not (= 0x02014b50 (.getInt header 0)) (malformed-zip!))
          (let [record-size (+ 46 (zip-short header 28) (zip-short header 30) (zip-short header 32))]
            (when (> record-size (- end offset)) (malformed-zip!))
            (recur (+ offset record-size) (inc count))))))
    entries))


(action/defaction unzip-file
  "Extract a ZIP archive safely"
  {::action/type      ::unzip
   ::action/catalogue {:params-schema
                       [:map
                        [:path :string]
                        [:destination :string]
                        [:overwrite? {:optional true} :boolean]
                        [:max-entries {:optional true} [:int {:min 1}]]
                        [:max-bytes {:optional true} [:int {:min 0}]]]
                       :result-schema [:map [:file-name :string] [:path :string]]
                       :effects       "filesystem read and write"
                       :notes         "Rejects absolute paths, traversal, and symbolic-link destinations. Defaults to 10000 entries and 1 GiB total expanded bytes. Existing files require :overwrite? true. A failed extraction can leave earlier completed entries."
                       :example       {:name :unzip :params {:path "./reports.zip" :destination "./reports"}}}}
  [{:keys [path destination overwrite? max-entries max-bytes]
    :or   {max-entries 10000 max-bytes 1073741824}}]
  (when-not (and (pos-int? max-entries) (nat-int? max-bytes))
    (throw (ex-info "Archive limits must be non-negative, with positive :max-entries." {})))

  (let [root (file-path destination)]
    (check-archive-target root "")
    (with-open [archive (FileChannel/open (local-path path) (make-array OpenOption 0))]
      (let [expected (validate-zip-directory! archive max-entries)]
        (Files/createDirectories root no-attributes)
        (with-open [input (ZipInputStream. (Channels/newInputStream archive))]
          (loop [entries 0
                 total   0]
            (if-let [entry (.getNextEntry input)]
              (do
                (check-zip-entry-limit! (inc entries) max-entries)
                (when (>= entries expected) (malformed-zip!))
                (let [target (check-archive-target root (.getName entry))
                      bytes  (if (.isDirectory entry)
                               (do (when-not (= -1 (.read input))
                                     (throw (ex-info "ZIP directory entry contains data." {:entry (.getName entry)})))
                                   (Files/createDirectories target no-attributes)
                                   0)
                               (long (copy-to-path! input target overwrite? (- max-bytes total))))]
                  (.closeEntry input)
                  (recur (inc entries) (+ total bytes))))

              (when-not (= entries expected)
                (malformed-zip!)))))))
    (file-receipt destination)))


(action/defaction gzip-file
  "Compress one file with gzip"
  {::action/type      ::gzip
   ::action/catalogue {:params-schema
                       [:map [:path :string] [:destination :string] [:overwrite? {:optional true} :boolean]]
                       :result-schema [:map [:file-name :string] [:path :string]]
                       :effects       "filesystem read and write"
                       :notes         "Writes through a staging file. Existing destinations require :overwrite? true."
                       :example       {:name :gzip :params {:path "./input.csv" :destination "./input.csv.gz"}}}}
  [{:keys [path destination overwrite?]}]
  (let [target (file-path destination)]
    (publish-file!
     target
     overwrite?
     (fn [staging]
       (with-open [input  (open-local path)
                   output (GZIPOutputStream. (io/output-stream (str staging)))]
         (.transferTo input output))))
    (file-receipt destination)))


(action/defaction gunzip-file
  "Decompress one gzip file"
  {::action/type      ::gunzip
   ::action/catalogue {:params-schema
                       [:map
                        [:path :string]
                        [:destination :string]
                        [:overwrite? {:optional true} :boolean]
                        [:max-bytes {:optional true} [:int {:min 0}]]]
                       :result-schema [:map [:file-name :string] [:path :string]]
                       :effects       "filesystem read and write"
                       :notes         "Defaults to 1 GiB expanded bytes. Writes through staging; existing destinations require :overwrite? true."
                       :example       {:name :gunzip :params {:path "./input.csv.gz" :destination "./input.csv"}}}}
  [{:keys [path max-bytes] :or {max-bytes 1073741824} :as options}]
  (with-open [source (io/input-stream path)
              input  (GZIPInputStream. source)]
    (stream-to-file input (assoc options :max-bytes max-bytes))))
