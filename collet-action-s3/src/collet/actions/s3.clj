(ns collet.actions.s3
  (:require
   [clojure.core.async :as async]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [cognitect.aws.client.api :as aws]
   [cognitect.aws.credentials :as credentials]
   [cognitect.aws.http :as aws-http]
   [cognitect.aws.http.java :as aws-java]
   [collet.action :as action]
   [collet.actions.file :as actions.file]
   [collet.stream :as stream]
   [collet.utils :as utils]
   [diehard.core :as dh])
  (:import
   [clojure.lang ExceptionInfo]
   [java.io ByteArrayInputStream FilterInputStream InputStream]
   [java.net URLEncoder]
   [java.net.http HttpClient HttpResponse HttpResponse$BodyHandlers]
   [java.nio ByteBuffer]
   [java.nio.file Files]
   [java.nio.file.attribute FileAttribute]
   [java.util Date]))


(defn make-client
  "Creates an AWS client for the S3 service."
  ([api credentials]
   (make-client api credentials nil))
  ([api {:keys [aws-region aws-key aws-secret endpoint-override]} http-client]
   (aws/client
    (utils/assoc-some {:api api}
      ;; R2 accepts this alias; the SDK needs a known AWS region even with an endpoint override.
      :region (if (and endpoint-override (= "auto" aws-region)) "us-east-1" aws-region)
      :credentials-provider (when (and (some? aws-key) (some? aws-secret))
                              (credentials/basic-credentials-provider
                               {:access-key-id     aws-key
                                :secret-access-key aws-secret}))
      :endpoint-override endpoint-override
      :http-client http-client))))


(defn- streaming-response [^HttpResponse response request]
  (let [^InputStream input (.body response)]
    (try
      (let [status (.statusCode response)
            result {:status  status
                    :headers (aws-java/format-response-headers response)
                    :meta    (:meta request)}]
        (if (< status 300)
          ;; The SDK expects a ByteBuffer in :body and preserves the raw response in metadata.
          (assoc result ::response-stream input)
          (with-open [error-body input]
            (assoc result :body (ByteBuffer/wrap (.readNBytes ^InputStream error-body 65536))))))
      (catch Exception error
        (.close input)
        (throw error)))))


(defn- streaming-http-client []
  (let [^HttpClient client (aws-java/http-client)]
    (reify
      aws-http/HttpClient
      (-submit [_ request channel]
        (try
          (.whenComplete
           (.sendAsync client (aws-java/request->java-net-http-request request) (HttpResponse$BodyHandlers/ofInputStream))
           (fn [response failure]
             (async/put! channel
                         (try
                           (if failure (aws-java/error->anomaly failure) (streaming-response response request))
                           (catch Exception error (aws-java/error->anomaly error))))))
          (catch Exception error (async/put! channel (aws-java/error->anomaly error))))
        channel)
      (-stop [_]
        (.shutdownNow client)))))


(defn- response-stream ^InputStream [response]
  (or (-> response meta :http-response ::response-stream)
      (:Body response)))


(defn invoke!
  "Calls AWS invoke and captures the error message string and full response.
   - `client` (required) aws service client
   - `operation` (required) a keyword such as :GetObject
   - `params` (required) aws api request options"
  [client operation params]
  (let [params*  {:op operation :request params}
        response (aws/invoke client params*)
        error    (or (get-in response [:ErrorResponse :Error :Message])
                     (get-in response [:Error :Message])
                     (get-in response [:cognitect.anomalies/message]))]
    (if (some? (:cognitect.anomalies/category response))
      (let [^Throwable failure (ex-info (str "AWS error response: " error) (assoc params* :response response))]
        (when-let [^InputStream input (-> response meta :http-response ::response-stream)]
          (try (.close input)
               (catch Exception cleanup (.addSuppressed failure cleanup))))
        (throw failure))
      response)))


(defn- valid-etag? [etag]
  (and (string? etag)
       (not (str/blank? etag))
       (not (#{"*" "\"\""} etag))))


(def five-gb-in-bytes
  (* 5 1024 1024 1024))


(defn initiate-multipart-upload
  "Initiates the multipart upload process."
  [s3-client bucket key]
  (let [response (invoke! s3-client
                   :CreateMultipartUpload
                   {:Bucket bucket
                    :Key    key})]
    (:UploadId response)))


(defn upload-part
  "Uploads a part of a file to S3."
  [s3-client bucket key upload-id part-number part-content]
  (let [response (invoke! s3-client
                   :UploadPart
                   {:Bucket     bucket
                    :Key        key
                    :UploadId   upload-id
                    :PartNumber part-number
                    :Body       part-content})]
    {:ETag       (:ETag response)
     :PartNumber part-number}))


(defn complete-multipart-upload
  "Completes the multipart upload process."
  [s3-client bucket key upload-id parts]
  (invoke! s3-client
   :CompleteMultipartUpload
   {:Bucket          bucket
    :Key             key
    :UploadId        upload-id
    :MultipartUpload {:Parts parts}}))


(defn- upload-parts! [s3-client bucket key ^InputStream input part-size]
  (let [buffer    (byte-array part-size)
        upload-id (initiate-multipart-upload s3-client bucket key)]
    (try
      (let [parts (loop [part-number 1
                         parts       []]
                    (let [n (.readNBytes input buffer 0 (alength buffer))]
                      (if (pos? n)
                        (let [body (ByteArrayInputStream. buffer 0 n)
                              part (upload-part s3-client bucket key upload-id part-number body)]
                          (recur (inc part-number) (conj parts part)))
                        parts)))]
        (complete-multipart-upload s3-client bucket key upload-id parts))
      (catch Exception e
        (invoke! s3-client
         :AbortMultipartUpload
         {:Bucket   bucket
          :Key      key
          :UploadId upload-id})
        (throw e)))))


(defn multipart-upload
  "Upload an input stream in 50 MiB parts."
  [s3-client bucket key input]
  (upload-parts! s3-client bucket key input (* 50 1024 1024)))


(def ^:private batch-part-bytes (* 16 1024 1024))


(defn- upload-staged! [client bucket key input size batches?]
  (cond
    ;; The SDK buffers each request body on the heap. Keep batch uploads small
    ;; and increase part size only if needed to fit the 10,000-part limit.
    (and batches? (> size batch-part-bytes))
    (upload-parts! client bucket key input (max batch-part-bytes (Math/ceilDiv (long size) 10000)))

    (> size five-gb-in-bytes) (multipart-upload client bucket key input)
    :else (invoke! client :PutObject {:Bucket bucket :Key key :Body input})))


(def s3-params-spec
  [:map
   [:aws-creds
    [:map
     [:aws-region :string]
     [:aws-key :string]
     [:aws-secret :string]
     [:endpoint-override {:optional true}
      [:map
       [:protocol [:enum :http :https]]
       [:hostname :string]
       [:port :int]]]]]
   [:bucket :string]
   [:file-name :string]
   [:input actions.file/input-param-spec]
   [:format {:optional true} :keyword]
   [:cat? {:optional true :default false} :boolean]
   [:csv-header? {:optional true :default false} :boolean]])


(defn upload-file
  "Uploads a file to S3.
   Options:
   :aws-creds   - the AWS credentials (region, key, secret)
   :bucket      - the S3 bucket name
   :format      - a local sink format, including :arrow and :parquet for datasets
   :file-name   - the name of the file
   :input       - the data to write or the actual file (input stream or file path)
   :csv-header? - if true, the CSV file will have a header row"
  {:malli/schema [:=> [:cat s3-params-spec]
                  [:map
                   [:bucket :string]
                   [:key :string]
                   [:etag {:optional true} :string]]]}
  [{:keys [aws-creds bucket file-name] :as options}]
  (let [staging (Files/createTempFile "collet-upload-" ".tmp" (make-array FileAttribute 0))]
    (try
      (actions.file/write-into-file (-> options (dissoc :folder) (assoc :file-name (str staging))))
      (let [size     (Files/size staging)
            batches? (stream/batch-source? (:input options))
            client   (make-client :s3 aws-creds)]
        (try
          (let [response (dh/with-retry
                          {:retry-on Exception :delay-ms 1000 :max-duration-ms (* 1000 60 2)}
                          (with-open [input (io/input-stream (str staging))]
                            (upload-staged! client bucket file-name input size batches?)))]
            (utils/assoc-some {:bucket bucket :key file-name} :etag (:ETag response)))
          (finally (aws/stop client))))
      (finally (Files/deleteIfExists staging)))))


(action/defaction sink
  "Upload records or a binary file to S3-compatible storage, including R2"
  {::action/catalogue
   {:params-schema [:map
                    [:aws-creds
                     [:map
                      [:aws-region :string]
                      [:aws-key :string]
                      [:aws-secret :string]
                      [:endpoint-override
                       {:optional true}
                       [:map [:protocol [:enum :http :https]] [:hostname :string] [:port :int]]]]]
                    [:bucket :string]
                    [:file-name :string]
                    [:input
                     [:or :string :nil :boolean :keyword :symbol :map
                      [:fn bytes?] [:fn number?] [:fn char?] [:fn inst?] [:fn uuid?]
                      [:fn set?] [:fn sequential?]]]
                    [:format {:optional true} :keyword]
                    [:cat? {:optional true} :boolean]
                    [:csv-header? {:optional true} :boolean]
                    [:encoding {:optional true} :string]]
    :result-schema [:map [:bucket :string] [:key :string] [:etag {:optional true} :string]]
    :effects "network and object storage write"
    :notes
    "Select credentials from configuration. :aws-creds may include :endpoint-override {:protocol :https :hostname \"ACCOUNT_ID.r2.cloudflarestorage.com\" :port 443}. With an explicit endpoint, region \"auto\" uses R2's accepted \"us-east-1\" alias for SDK endpoint lookup and signing. :input accepts records, datasets, dataset batches, a local binary file path, or an input stream. Omit :format for an existing file. Returns :bucket, :key and optional :etag from PutObject or completed multipart upload. Preserve :etag as an opaque value, including quotes. Supports CSV, JSON, Arrow IPC, Parquet, text, bytes and EDN through the local serializer. Upload staging uses unique temporary paths and is cleaned up on success or failure. Batch handles use multipart upload for outputs larger than 16 MiB."
    :example {:name      :upload
              :selectors {creds [:config :aws]}
              :params    {:aws-creds creds
                          :bucket    "reports"
                          :file-name "totals.json"
                          :input     [{:total 10}]
                          :format    :json}}}}
  [params]
  (upload-file params))


(defn- with-client [credentials f]
  (let [client (make-client :s3 credentials)]
    (try (f client) (finally (aws/stop client)))))


(defn- not-found? [response]
  (or (= :cognitect.anomalies/not-found (:cognitect.anomalies/category response))
      (contains? #{"NoSuchKey" "NotFound" "404"} (get-in response [:Error :Code]))))


(defn- object-exists? [client bucket key]
  (try
    (invoke! client :HeadObject {:Bucket bucket :Key key})
    true
    (catch ExceptionInfo error
      (if (not-found? (:response (ex-data error))) false (throw error)))))


(defn- modified-at [value]
  (str (if (instance? Date value)
         (.toInstant ^Date value)
         value)))


(defn- object-row [bucket {:keys [Key Size LastModified ETag]}]
  {:bucket      bucket
   :key         Key
   :path        (str "s3://" bucket "/" Key)
   :file-name   (last (str/split Key #"/"))
   :size-bytes  Size
   :modified-at (modified-at LastModified)
   :etag        ETag})


(def listing-columns
  [:file-name :path :bucket :key :size-bytes :modified-at :etag])


(action/defaction list-objects
  "List S3/R2 object metadata as a dataset"
  {::action/type ::list
   ::action/catalogue
   {:params-schema [:map
                    [:aws-creds
                     [:map
                      [:aws-region :string]
                      [:aws-key :string]
                      [:aws-secret :string]
                      [:endpoint-override
                       {:optional true}
                       [:map [:protocol [:enum :http :https]] [:hostname :string] [:port :int]]]]]
                    [:bucket :string]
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
    :effects       "network read"
    :notes         "Uses ListObjectsV2 and follows all continuation tokens. :page-size is 1..1000 (default 1000); :limit applies after filtering. Prefix is sent to S3; other filters run locally on listing metadata, with no HeadObject calls. Returns :file-name, :path, :bucket, :key, :size-bytes, :modified-at and opaque :etag columns, including for empty results."
    :example       {:name   :list
                    :params {:aws-creds
                             {:aws-region "us-east-1" :aws-key "EXAMPLE_KEY" :aws-secret "EXAMPLE_SECRET"}
                             :bucket "reports"
                             :prefix "daily/"}}}}
  [{:keys [aws-creds bucket prefix page-size limit]
    :or   {page-size 1000}
    :as   options}]
  (when-not (and (pos-int? page-size) (<= page-size 1000) (or (nil? limit) (nat-int? limit)))
    (throw (ex-info "Use :page-size 1..1000 and a non-negative :limit." {})))

  (if (= 0 limit)
    (actions.file/listing-dataset listing-columns [])
    (let [matches? (or (actions.file/listing-filter options) (constantly true))]
      (with-client aws-creds
        (fn [client]
          (loop [token nil
                 rows  []]
            (let [response   (invoke! client :ListObjectsV2
                               (utils/assoc-some {:Bucket bucket :MaxKeys page-size}
                                 :Prefix prefix
                                 :ContinuationToken token))
                  rows       (into rows
                                   (comp (map #(object-row bucket %))
                                         (filter matches?)
                                         (take (if limit (- limit (count rows)) Long/MAX_VALUE)))
                                   (:Contents response))
                  next-token (:NextContinuationToken response)]
              (if (and (:IsTruncated response)
                       (or (nil? limit)
                           (< (count rows) limit)))
                (do (when (or (nil? next-token) (= token next-token))
                      (throw (ex-info "S3 returned an invalid continuation token." {})))
                    (recur next-token rows))
                (actions.file/listing-dataset listing-columns rows)))))))))


(action/defaction read-object
  "Read S3/R2 content into memory, a dataset, Parquet batches, a local copy, or a stream"
  {::action/type ::read
   ::action/catalogue
   {:params-schema [:map
                    [:aws-creds
                     [:map
                      [:aws-region :string]
                      [:aws-key :string]
                      [:aws-secret :string]
                      [:endpoint-override
                       {:optional true}
                       [:map [:protocol [:enum :http :https]] [:hostname :string] [:port :int]]]]]
                    [:bucket :string]
                    [:key :string]
                    [:as {:optional true} [:enum :memory :dataset :batches :file :stream]]
                    [:batch-size {:optional true :default 256} [:int {:min 1 :max 4096}]]
                    [:format {:optional true} [:enum :bytes :text :json :edn :csv :arrow :parquet]]
                    [:encoding {:optional true} :string]
                    [:keywordize {:optional true} :boolean]
                    [:csv-header? {:optional true} :boolean]
                    [:max-bytes {:optional true} [:int {:min 0}]]
                    [:destination {:optional true} :string]
                    [:overwrite? {:optional true} :boolean]]
    :result-schema :any
    :effects "network read; :as :file also writes locally"
    :notes
    "Same :as and :format options as file/read. Default :memory returns bytes. Dataset mode returns one in-memory dataset and infers CSV, JSON, EDN, Arrow IPC, or Parquet from the key with CSV as fallback. Use :as :batches for a task-scoped sequence of Parquet datasets consumed by mapper or sink. In batch mode :batch-size limits rows per batch (1 to 4096, default 256). Parquet reads stage the object once on local disk. Explicit :format takes precedence. :file requires :destination. The caller closes :stream, releasing both response body and client. Consume streams within the same task. :max-bytes limits source bytes."
    :example {:name :read
              :params
              {:aws-creds
               {:aws-region "us-east-1" :aws-key "EXAMPLE_KEY" :aws-secret "EXAMPLE_SECRET"}
               :bucket "reports"
               :key "daily.csv"}}}}
  [{:keys [aws-creds bucket key as] :as options}]
  (when (= as :batches)
    (actions.file/parquet-batch-size options))
  (let [client       (make-client :s3 aws-creds `streaming-http-client)
        transferred? (volatile! false)]
    (try
      (let [input (response-stream (invoke! client :GetObject {:Bucket bucket :Key key}))]
        (when-not input
          (throw (ex-info "S3 GetObject returned no response stream." {:bucket bucket :key key})))

        (if (= as :stream)
          (let [closed? (atom false)
                stream  (proxy [FilterInputStream] [input]
                          (close []
                            (when (compare-and-set! closed? false true)
                              (try (.close input) (finally (aws/stop client))))))]
            (vreset! transferred? true)
            stream)
          (actions.file/read-content input (assoc options :source-name key))))
      (finally
        (when-not @transferred?
          (aws/stop client))))))


(action/defaction stat-object
  "Inspect S3/R2 object metadata"
  {::action/type      ::stat
   ::action/catalogue {:params-schema [:map
                                       [:aws-creds
                                        [:map
                                         [:aws-region :string]
                                         [:aws-key :string]
                                         [:aws-secret :string]
                                         [:endpoint-override
                                          {:optional true}
                                          [:map [:protocol [:enum :http :https]] [:hostname :string] [:port :int]]]]]
                                       [:bucket :string]
                                       [:key :string]]
                       :result-schema :map
                       :effects       "network read"
                       :notes         "Uses HeadObject. Includes listing fields plus available :content-type and :metadata. Missing objects fail; ETags are opaque."
                       :example       {:name   :stat
                                       :params {:aws-creds {:aws-region "us-east-1"
                                                            :aws-key    "EXAMPLE_KEY"
                                                            :aws-secret "EXAMPLE_SECRET"}
                                                :bucket    "reports"
                                                :key       "daily.csv"}}}}
  [{:keys [aws-creds bucket key]}]
  (with-client aws-creds
    (fn [client]
      (let [response (invoke! client :HeadObject {:Bucket bucket :Key key})]
        (merge (object-row bucket
                           (assoc response
                             :Key key
                             :Size (:ContentLength response)))
               (utils/assoc-some {}
                 :content-type (:ContentType response)
                 :metadata (:Metadata response)))))))


(action/defaction exists-object?
  "Check whether an S3/R2 object exists"
  {::action/type      ::exists?
   ::action/catalogue {:params-schema [:map
                                       [:aws-creds
                                        [:map
                                         [:aws-region :string]
                                         [:aws-key :string]
                                         [:aws-secret :string]
                                         [:endpoint-override
                                          {:optional true}
                                          [:map [:protocol [:enum :http :https]] [:hostname :string] [:port :int]]]]]
                                       [:bucket :string]
                                       [:key :string]]
                       :result-schema :boolean
                       :effects       "network read"
                       :notes         "Only a not-found response becomes false; permission and transport failures propagate."
                       :example
                       {:name   :exists?
                        :params {:aws-creds {:aws-region "us-east-1"
                                             :aws-key    "EXAMPLE_KEY"
                                             :aws-secret "EXAMPLE_SECRET"}
                                 :bucket    "reports"
                                 :key       "daily.csv"}}}}
  [{:keys [aws-creds bucket key]}]
  (with-client aws-creds #(object-exists? % bucket key)))


(defn- copy-object* [client {:keys [bucket key destination-bucket destination-key overwrite?]}]
  (let [destination-bucket (or destination-bucket bucket)]
    (when-not (and (string? destination-key) (not (str/blank? destination-key)))
      (throw (ex-info "Copy requires :destination-key." {})))
    (when (and (= bucket destination-bucket) (= key destination-key))
      (throw (ex-info "Copy destination must differ from source." {})))

    (let [source      (invoke! client :HeadObject {:Bucket bucket :Key key})
          source-etag (:ETag source)]
      (when (> (:ContentLength source) five-gb-in-bytes)
        (throw (ex-info "Server-side copy is limited to 5 GB." {:bucket bucket :key key})))
      (when-not (valid-etag? source-etag)
        (throw (ex-info "Server-side copy requires the source object's ETag." {:bucket bucket :key key})))
      (when (and (not overwrite?) (object-exists? client destination-bucket destination-key))
        (throw (ex-info "Destination object already exists." {:bucket destination-bucket :key destination-key})))

      (let [response    (invoke! client :CopyObject
                          {:Bucket            destination-bucket
                           :Key               destination-key
                           :CopySource        (str bucket "/" (str/replace (URLEncoder/encode ^String key "UTF-8") "+" "%20"))
                           :CopySourceIfMatch source-etag})
            copied-etag (get-in response [:CopyObjectResult :ETag])]
        (when-not (valid-etag? copied-etag)
          (throw (ex-info "S3 CopyObject returned no destination ETag."
                          {:bucket destination-bucket
                           :key    destination-key})))
        {:source-etag source-etag
         :copied      {:bucket destination-bucket
                       :key    destination-key
                       :etag   copied-etag}}))))


(action/defaction copy-object
  "Copy an S3/R2 object on the server"
  {::action/type ::copy
   ::action/catalogue
   {:params-schema [:map
                    [:aws-creds
                     [:map
                      [:aws-region :string]
                      [:aws-key :string]
                      [:aws-secret :string]
                      [:endpoint-override
                       {:optional true}
                       [:map [:protocol [:enum :http :https]] [:hostname :string] [:port :int]]]]]
                    [:bucket :string]
                    [:key :string]
                    [:destination-bucket {:optional true} :string]
                    [:destination-key :string]
                    [:overwrite? {:optional true} :boolean]]
    :result-schema [:map [:bucket :string] [:key :string] [:etag {:optional true} :string]]
    :effects       "object storage write"
    :notes         "Destination bucket defaults to the source bucket. Copies up to 5 GB, pinned to the source ETag. Rejects an existing destination unless :overwrite? true; this check is best effort under concurrent writes."
    :example       {:name   :copy
                    :params {:aws-creds       {:aws-region "us-east-1"
                                               :aws-key    "EXAMPLE_KEY"
                                               :aws-secret "EXAMPLE_SECRET"}
                             :bucket          "reports"
                             :key             "daily.csv"
                             :destination-key "archive/daily.csv"}}}}
  [{:keys [aws-creds] :as options}]
  (with-client aws-creds #(:copied (copy-object* % options))))


(action/defaction move-object
  "Move an S3 object with a conditional source delete"
  {::action/type ::move
   ::action/catalogue
   {:params-schema [:map
                    [:aws-creds
                     [:map
                      [:aws-region :string]
                      [:aws-key :string]
                      [:aws-secret :string]
                      [:endpoint-override
                       {:optional true}
                       [:map [:protocol [:enum :http :https]] [:hostname :string] [:port :int]]]]]
                    [:bucket :string]
                    [:key :string]
                    [:destination-bucket {:optional true} :string]
                    [:destination-key :string]
                    [:overwrite? {:optional true} :boolean]]
    :result-schema [:map [:bucket :string] [:key :string] [:etag {:optional true} :string]]
    :effects       "object storage write and delete"
    :notes         "Uses the same limits as copy. Deletes the source only when its ETag still matches the one used for copy. A deletion failure reports :copied, :source and :source-retained in exception data. An ETag conflict also reports :source-changed?. Requires a storage endpoint that supports conditional DeleteObject. Cloudflare R2 endpoints are rejected before copying."
    :example       {:name   :move
                    :params {:aws-creds       {:aws-region "us-east-1"
                                               :aws-key    "EXAMPLE_KEY"
                                               :aws-secret "EXAMPLE_SECRET"}
                             :bucket          "reports"
                             :key             "daily.csv"
                             :destination-key "archive/daily.csv"}}}}
  [{:keys [aws-creds bucket key] :as options}]
  (when (re-find #"(?i)(?:^|\.)r2\.cloudflarestorage\.com\.?$" (or (get-in aws-creds [:endpoint-override :hostname]) ""))
    (throw (ex-info "S3 move requires conditional DeleteObject support, which Cloudflare R2 does not document."
                    {:source {:bucket bucket :key key} :source-retained true})))

  (with-client aws-creds
    (fn [client]
      (let [{:keys [copied source-etag]} (copy-object* client options)]
        (try
          (invoke! client :DeleteObject {:Bucket bucket :Key key :IfMatch source-etag})
          copied
          (catch Exception error
            (let [response  (:response (ex-data error))
                  code      (or (:cognitect.aws.error/code response)
                                (get-in response [:Error :Code])
                                (get-in response [:ErrorResponse :Error :Code]))
                  status    (:cognitect.aws.http/status response)
                  conflict? (or (= 412 status) (#{"PreconditionFailed" "ConditionalRequestConflict"} code))
                  message   (cond
                              conflict? "Object copied, but the source changed before deletion."
                              (= 501 status) "Object copied, but the endpoint does not support conditional source deletion."
                              :else "Object copied, but source deletion failed.")]
              (throw (ex-info message
                              (cond-> {:copied copied :source {:bucket bucket :key key} :source-retained true}
                                conflict? (assoc :source-changed? true))
                              error)))))))))


(action/defaction delete-object
  "Delete one S3/R2 object"
  {::action/type      ::delete
   ::action/catalogue {:params-schema [:map
                                       [:aws-creds
                                        [:map
                                         [:aws-region :string]
                                         [:aws-key :string]
                                         [:aws-secret :string]
                                         [:endpoint-override
                                          {:optional true}
                                          [:map [:protocol [:enum :http :https]] [:hostname :string] [:port :int]]]]]
                                       [:bucket :string]
                                       [:key :string]]
                       :result-schema [:map [:bucket :string] [:key :string]]
                       :effects       "object storage delete"
                       :notes         "Deletes the exact key, not a prefix. Returns a receipt; deleting a missing key is idempotent."
                       :example       {:name   :delete
                                       :params {:aws-creds {:aws-region "us-east-1"
                                                            :aws-key    "EXAMPLE_KEY"
                                                            :aws-secret "EXAMPLE_SECRET"}
                                                :bucket    "reports"
                                                :key       "daily.csv"}}}}
  [{:keys [aws-creds bucket key]}]
  (with-client aws-creds
    (fn [client]
      (invoke! client :DeleteObject {:Bucket bucket :Key key})
      {:bucket bucket :key key})))


(doseq [type [::sink ::list ::read ::stat ::exists? ::copy ::move ::delete]]
  (defmethod action/prep type
    [spec]
    (assoc spec :collet/sensitive? true)))
