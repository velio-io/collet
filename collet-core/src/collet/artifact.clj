(ns collet.artifact
  (:require
   [clojure.edn :as edn]
   [collet.durable :as durable]
   [collet.parquet :as parquet]
   [collet.schema :as schema]
   [collet.stream :as stream])
  (:import
   [java.io BufferedReader BufferedWriter InputStreamReader OutputStream OutputStreamWriter PushbackReader]
   [java.nio.channels FileChannel]
   [java.nio.charset StandardCharsets]
   [java.nio.file Files LinkOption NoSuchFileException OpenOption Path Paths StandardCopyOption StandardOpenOption]
   [java.nio.file.attribute FileAttribute]
   [java.security DigestInputStream DigestOutputStream MessageDigest]
   [java.time Duration Instant LocalDate LocalDateTime LocalTime]
   [java.util Base64 HexFormat UUID]
   [java.util.regex Pattern]))


(def ^:private no-link-options
  (make-array LinkOption 0))


(def ^:private no-file-attributes
  (make-array FileAttribute 0))


(def ^:private no-open-options
  (make-array OpenOption 0))


(defn- artifact-error!
  [type message data]
  (throw (ex-info message (assoc data :collet.error/type type))))


(defn- ->path
  ^Path
  [value]
  (cond
    (instance? Path value) value
    :else (Paths/get (str value) (make-array String 0))))


(defn- exists?
  [^Path path]
  (Files/exists path no-link-options))


(defn data-layout
  "Resolve Collet's local data layout without moving existing Datalevin data."
  [data-dir]
  (let [root    (->path data-dir)
        db-dir  (.resolve root "db")
        legacy? (some #(exists? (.resolve root ^String %))
                      ["VERSION" "data.mdb" "lock.mdb"])]
    (when (and legacy? (exists? db-dir))
      (artifact-error!
       :collet.error/ambiguous-data-layout
       "COLLET_DATA_DIR contains both a legacy Datalevin store and db/."
       {:data-dir (str root)}))
    {:data-dir     root
     :db-dir       (if legacy? root db-dir)
     :artifact-dir (.resolve root "artifacts")
     :legacy?      (boolean legacy?)}))


(defn ensure-artifact-dir!
  ^Path
  [artifact-dir]
  (let [path (->path artifact-dir)]
    (Files/createDirectories path no-file-attributes)
    path))


(defn- artifact-directory
  ^Path
  ([artifact-dir artifact]
   (artifact-directory artifact-dir
                       (:artifact/run-id artifact)
                       (:artifact/task-id artifact)
                       (:artifact/id artifact)))
  ([artifact-dir run-id task-id artifact-id]
   (.resolve (->path artifact-dir)
             (str "runs/" run-id "/tasks/" task-id "/" artifact-id))))


(defn- artifact-data-file
  [artifact]
  (case (:artifact/kind artifact)
    :dataset "data.parquet"
    :scalar "value.edn"
    (artifact-error!
     :collet.error/invalid-artifact
     "Artifact has no supported kind."
     {:artifact/id (:artifact/id artifact)
      :kind        (:artifact/kind artifact)})))


(defn- checksum
  [^bytes bytes]
  (str "sha256:" (.formatHex (HexFormat/of) bytes)))


(defn- force-file!
  [^Path path]
  (with-open [channel (->> (into-array OpenOption [StandardOpenOption/WRITE])
                           (FileChannel/open path))]
    (.force channel true))
  path)


(defn- scalar-error!
  [path value]
  (artifact-error!
   :collet.error/non-durable-output
   (str "Task output contains a value that cannot be stored durably at "
        (pr-str path)
        ".")
   {:path       path
    :value-type (some-> value class .getName)}))


(defn- portable-scalar
  [path value]
  (durable/value
   path
   value
   {:extension?              #(or (instance? UUID %)
                                  (bytes? %)
                                  (instance? Pattern %)
                                  (instance? Instant %)
                                  (instance? LocalDate %)
                                  (instance? LocalTime %)
                                  (instance? LocalDateTime %)
                                  (instance? Duration %))
    :encode-extension        (fn [_ value]
                               (cond
                                 (instance? UUID value)
                                 (tagged-literal 'uuid (str value))

                                 (bytes? value)
                                 (tagged-literal
                                  'collet/bytes
                                  (.encodeToString (Base64/getEncoder) ^bytes value))

                                 (instance? Pattern value)
                                 (tagged-literal
                                  'collet/regex
                                  {:pattern (.pattern ^Pattern value)
                                   :flags   (.flags ^Pattern value)})

                                 (instance? Instant value)
                                 (tagged-literal 'inst (str value))

                                 (instance? LocalDate value)
                                 (tagged-literal 'collet/local-date (str value))

                                 (instance? LocalTime value)
                                 (tagged-literal 'collet/local-time (str value))

                                 (instance? LocalDateTime value)
                                 (tagged-literal 'collet/local-date-time (str value))

                                 :else
                                 (tagged-literal 'collet/duration (str value))))
    :unsupported!            scalar-error!
    :materialize-sequential? true}))


(defn- parse-tagged-string
  [tag parser value]
  (if (string? value)
    (try
      (parser ^String value)
      (catch Throwable error
        (artifact-error!
         :collet.error/invalid-scalar-artifact
         "Scalar artifact contains an invalid tagged value."
         {:tag tag :value value :cause (ex-message error)})))
    (artifact-error!
     :collet.error/invalid-scalar-artifact
     "Scalar artifact contains an invalid tagged value."
     {:tag tag :value value})))


(defn- reject-scalar-tag
  [tag value]
  (artifact-error!
   :collet.error/invalid-scalar-artifact
   "Scalar artifact contains an unsupported tagged value."
   {:tag tag :value value}))


(def ^:private scalar-readers
  {'inst                   #(parse-tagged-string 'inst Instant/parse %)
   'collet/bytes           #(parse-tagged-string
                             'collet/bytes
                             (fn [value]
                               (.decode (Base64/getDecoder) ^String value))
                             %)
   'collet/regex           (fn [value]
                             (if (and (map? value)
                                      (string? (:pattern value))
                                      (int? (:flags value)))
                               (Pattern/compile (:pattern value) (:flags value))
                               (artifact-error!
                                :collet.error/invalid-scalar-artifact
                                "Scalar artifact contains an invalid regex value."
                                {:tag 'collet/regex :value value})))
   'collet/local-date      #(parse-tagged-string 'collet/local-date ^[CharSequence] LocalDate/parse %)
   'collet/local-time      #(parse-tagged-string 'collet/local-time ^[CharSequence] LocalTime/parse %)
   'collet/local-date-time #(parse-tagged-string 'collet/local-date-time ^[CharSequence] LocalDateTime/parse %)
   'collet/duration        #(parse-tagged-string 'collet/duration Duration/parse %)})


(defn encode-row [row]
  (pr-str (portable-scalar [] row)))


(defn decode-row [text]
  (edn/read-string {:readers scalar-readers :default reject-scalar-tag} text))


(defn- read-edn-file
  [^Path path readers]
  (with-open [reader (PushbackReader.
                      (BufferedReader.
                       (InputStreamReader.
                        (Files/newInputStream path no-open-options)
                        StandardCharsets/UTF_8)))]
    (let [eof    ::eof
          opts   {:eof     eof
                  :readers readers
                  :default reject-scalar-tag}
          value  (edn/read opts reader)
          suffix (edn/read opts reader)]
      (when (= eof value)
        (artifact-error!
         :collet.error/invalid-scalar-artifact
         "Scalar artifact is empty."
         {:path (str path)}))
      (when-not (= eof suffix)
        (artifact-error!
         :collet.error/invalid-scalar-artifact
         "Scalar artifact contains more than one EDN value."
         {:path (str path)}))
      value)))


(defn- write-edn-file!
  [^Path path value]
  (let [digest (MessageDigest/getInstance "SHA-256")]
    (with-open [stream (DigestOutputStream.
                        (Files/newOutputStream
                         path
                         (into-array OpenOption
                                     [StandardOpenOption/CREATE_NEW
                                      StandardOpenOption/WRITE]))
                        digest)
                writer (BufferedWriter.
                        (OutputStreamWriter. stream StandardCharsets/UTF_8))]
      (binding [*out* writer]
        (prn value)))
    (force-file! path)
    {:checksum (checksum (.digest digest))
     :bytes    (Files/size path)}))


(defn- part-path [^Path directory index]
  (.resolve directory (str index ".parquet")))


(defn- payload-stats [files]
  (let [digest (MessageDigest/getInstance "SHA-256")
        bytes  (reduce (fn [total path]
                         (with-open [in (DigestInputStream. (Files/newInputStream path no-open-options) digest)]
                           (+ total (.transferTo in (OutputStream/nullOutputStream)))))
                       0
                       files)]
    {:checksum (checksum (.digest digest)) :bytes bytes}))


(defn- payload-files [path artifact]
  (if-let [n (:artifact/parts artifact)]
    (map #(part-path path %) (range n))
    [path]))


(defn- write-payload! [^Path ipc ^Path target {:keys [records max-row-bytes columns]}]
  ;; DuckDB can coalesce up to 2,048 rows. Isolate wide IPC batches in
  ;; numbered files so each native COPY and scan stays bounded.
  (if (> (* (min records 2048) max-row-bytes) stream/byte-target)
    (do (Files/createDirectory target no-file-attributes)
        (parquet/write-parts! ipc columns #(part-path target %)))
    (do (parquet/arrow-ipc->parquet! ipc target false)
        nil)))


(defn- manifest
  [artifact]
  (cond-> {:collet.artifact/version 1
           :artifact/id             (str (:artifact/id artifact))
           :artifact/run-id         (str (:artifact/run-id artifact))
           :artifact/task-id        (str (:artifact/task-id artifact))
           :artifact/kind           (:artifact/kind artifact)
           :artifact/format         (:artifact/format artifact)
           :artifact/version        (:artifact/version artifact)
           :artifact/data-file      (artifact-data-file artifact)
           :artifact/checksum       (:artifact/checksum artifact)
           :artifact/bytes          (:artifact/bytes artifact)
           :artifact/records        (:artifact/records artifact)
           :artifact/schema         (:artifact/schema artifact)
           :artifact/created-at     (:artifact/created-at artifact)}
    (:artifact/max-row-bytes artifact) (assoc :artifact/max-row-bytes (:artifact/max-row-bytes artifact))
    (:artifact/parts artifact) (assoc :artifact/parts (:artifact/parts artifact))))


(defn- read-manifest
  [^Path directory artifact]
  (let [path (.resolve directory "manifest.edn")]
    (when-not (exists? path)
      (artifact-error!
       :collet.error/artifact-corrupt
       "Artifact manifest is missing."
       {:artifact/id (:artifact/id artifact) :path (str path)}))
    (read-edn-file path {})))


(defn- validate-artifact!
  "Validate the immutable local artifact manifest and payload checksum."
  [^Path directory artifact]
  (let [data-file         (artifact-data-file artifact)
        actual-manifest   (read-manifest directory artifact)
        expected-manifest (manifest artifact)
        data-path         (.resolve directory ^String data-file)]
    (when-not (= expected-manifest actual-manifest)
      (artifact-error!
       :collet.error/artifact-corrupt
       "Artifact manifest does not match its durable metadata."
       {:artifact/id (:artifact/id artifact)
        :expected    expected-manifest
        :actual      actual-manifest}))
    (when-not (exists? data-path)
      (artifact-error!
       :collet.error/artifact-corrupt
       "Artifact payload is missing."
       {:artifact/id (:artifact/id artifact) :path (str data-path)}))
    (let [{actual-checksum :checksum actual-bytes :bytes}
          (try (payload-stats (payload-files data-path artifact))
               (catch NoSuchFileException e
                 (throw (ex-info "Artifact payload is missing."
                                 {:collet.error/type :collet.error/artifact-corrupt
                                  :artifact/id       (:artifact/id artifact)
                                  :path              (.getFile e)}
                                 e))))]
      (when-not (= actual-checksum (:artifact/checksum artifact))
        (artifact-error!
         :collet.error/artifact-corrupt
         "Artifact payload checksum does not match its durable metadata."
         {:artifact/id (:artifact/id artifact)
          :expected    (:artifact/checksum artifact)
          :actual      actual-checksum}))
      (when-not (= actual-bytes (:artifact/bytes artifact))
        (artifact-error!
         :collet.error/artifact-corrupt
         "Artifact payload byte count does not match its durable metadata."
         {:artifact/id (:artifact/id artifact)
          :expected    (:artifact/bytes artifact)
          :actual      actual-bytes})))
    artifact))


(defn- publish-directory!
  [^Path staging ^Path final]
  (Files/createDirectories (.getParent final) no-file-attributes)
  (Files/move staging final (into-array StandardCopyOption [StandardCopyOption/ATOMIC_MOVE]))
  final)


(defn- stage-directory
  ^Path
  [^Path root run-id task-id artifact-id]
  (doto (.resolve root (str ".staging/runs/" run-id "/tasks/" task-id "/" artifact-id))
    (Files/createDirectories no-file-attributes)))


(defn- write-manifest!
  [^Path directory artifact]
  (write-edn-file! (.resolve directory "manifest.edn")
                   (manifest artifact)))


(defn- dataset-artifact
  [^Path artifact-dir run-id task-id source schema]
  (let [schema      (schema/normalize schema)
        artifact-id (random-uuid)
        created-at  (System/currentTimeMillis)
        staging     (stage-directory artifact-dir run-id task-id artifact-id)
        final       (artifact-directory artifact-dir run-id task-id artifact-id)
        ipc         (.resolve staging "physical.arrow")
        parquet     (.resolve staging "data.parquet")]
    (stream/on-failure
     #(stream/delete-tree! staging)
     (fn []
       (let [{:keys [records max-row-bytes] :as physical} (parquet/prepare-ipc! (->path source) ipc schema)
             parts (write-payload! ipc parquet physical)
             stats (payload-stats (map force-file! (payload-files parquet {:artifact/parts parts})))]
         (Files/deleteIfExists ipc)
         (let [artifact (cond-> {:artifact/id            artifact-id
                                 :artifact/run-id        run-id
                                 :artifact/task-id       task-id
                                 :artifact/kind          :dataset
                                 :artifact/format        :parquet
                                 :artifact/version       (if parts 2 1)
                                 :artifact/checksum      (:checksum stats)
                                 :artifact/schema        schema
                                 :artifact/records       records
                                 :artifact/max-row-bytes max-row-bytes
                                 :artifact/bytes         (:bytes stats)
                                 :artifact/created-at    created-at}
                          parts (assoc :artifact/parts parts))]
           (write-manifest! staging artifact)
           (validate-artifact! staging artifact)
           (publish-directory! staging final)
           artifact))))))


(defn- scalar-artifact
  [^Path artifact-dir run-id task-id value]
  (let [artifact-id (random-uuid)
        created-at  (System/currentTimeMillis)
        staging     (stage-directory artifact-dir run-id task-id artifact-id)
        final       (artifact-directory artifact-dir run-id task-id artifact-id)
        value-file  (.resolve staging "value.edn")]
    (try
      (let [{:keys [checksum bytes]}
            (write-edn-file!
             value-file
             {:collet.scalar/version 1
              :collet.scalar/value   (portable-scalar [] value)})
            artifact {:artifact/id         artifact-id
                      :artifact/run-id     run-id
                      :artifact/task-id    task-id
                      :artifact/kind       :scalar
                      :artifact/format     :edn
                      :artifact/version    1
                      :artifact/checksum   checksum
                      :artifact/bytes      bytes
                      :artifact/created-at created-at}]
        (write-manifest! staging artifact)
        (validate-artifact! staging artifact)
        (publish-directory! staging final)
        artifact)
      (catch Throwable error
        (stream/delete-tree! staging)
        (throw error)))))


(defn publish-output!
  "Publish one run-owned output. Dataset output maps require :file and :schema."
  [artifact-dir run-id task-id output]
  (let [artifact-dir (ensure-artifact-dir! artifact-dir)
        output-kind  (:output/kind output)
        artifact     (case output-kind
                       :dataset
                       (dataset-artifact artifact-dir
                                         run-id
                                         task-id
                                         (:output/file output)
                                         (:output/schema output))

                       :scalar
                       (scalar-artifact artifact-dir
                                        run-id
                                        task-id
                                        (:output/value output))

                       (artifact-error!
                        :collet.error/invalid-output
                        "Durable task output has no supported artifact kind."
                        {:output output}))]
    {:artifact artifact
     :output   {:output/kind output-kind
                :output/ref  [:artifact/id (:artifact/id artifact)]}}))


(defn delete-artifacts!
  "Delete published payload directories after their Store metadata is released."
  [artifact-dir artifacts]
  (doseq [artifact artifacts]
    (stream/delete-tree! (artifact-directory artifact-dir artifact))))


(defn delete-runs!
  "Delete internal run payloads after their Store metadata has been removed."
  [artifact-dir run-ids]
  (doseq [id run-ids]
    (when-not (uuid? id)
      (throw (ex-info "Expected a run UUID." {:run-id id})))
    (stream/delete-tree! (.resolve (->path artifact-dir) (str "runs/" id)))))


(defn- read-scalar
  [artifact-dir artifact]
  (let [^Path directory (artifact-directory artifact-dir artifact)]
    (validate-artifact! directory artifact)
    (let [envelope (read-edn-file (.resolve directory "value.edn")
                                  scalar-readers)]
      (case (:collet.scalar/version envelope)
        1
        (if (contains? envelope :collet.scalar/value)
          (:collet.scalar/value envelope)
          (artifact-error!
           :collet.error/invalid-scalar-artifact
           "Scalar artifact has no value."
           {:artifact/id (:artifact/id artifact)}))

        (artifact-error!
         :collet.error/invalid-scalar-artifact
         "Scalar artifact has an unsupported version."
         {:artifact/id (:artifact/id artifact)
          :version     (:collet.scalar/version envelope)})))))


(defn- open-part [data-path artifact]
  ;; Exporting each wide part in one Arrow batch can accumulate native memory
  ;; across readers. Aim for half the write target when scanning split artifacts.
  (let [target     (if (:artifact/parts artifact) (quot stream/byte-target 2) stream/byte-target)
        batch-size (if-let [width (:artifact/max-row-bytes artifact)]
                     (max 1 (min stream/row-limit (quot target width)))
                     1)]
    (parquet/open-typed-batches data-path (:artifact/schema artifact) batch-size)))


(defn read-artifact
  [artifact-dir artifact]
  (case (:artifact/kind artifact)
    :dataset (let [^Path directory (artifact-directory artifact-dir artifact)
                   path            (.resolve directory "data.parquet")]
               (validate-artifact! directory artifact)
               ;; The cursor binds its scope on every pull, including later parts.
               (letfn [(step [paths]
                         (lazy-seq
                          (when-let [s (seq paths)]
                            (concat (open-part (first s) artifact) (step (rest s))))))]
                 (stream/managed-view #(step (payload-files path artifact))
                                      (stream/schema-meta {:rows-count (:artifact/records artifact)} (:artifact/schema artifact)))))
    :scalar (read-scalar artifact-dir artifact)
    (artifact-error!
     :collet.error/invalid-artifact
     "Artifact has no supported kind."
     {:artifact/id (:artifact/id artifact)
      :kind        (:artifact/kind artifact)})))
