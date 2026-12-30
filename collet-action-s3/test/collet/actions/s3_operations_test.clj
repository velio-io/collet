(ns collet.actions.s3-operations-test
  (:require [clj-test-containers.core :as tc]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [cognitect.aws.client.api :as aws]
            [collet.action :as action]
            [collet.actions.file :as file]
            [collet.actions.s3 :as s3]
            [collet.actions.slicer :as slicer]
            [collet.core :as core]
            [collet.parquet :as parquet]
            [collet.stream :as stream]
            [collet.test-containers :as containers]
            [collet.test-fixtures :as tf]
            [tech.v3.dataset :as ds])
  (:import [com.sun.net.httpserver HttpHandler HttpServer]
           [java.io ByteArrayInputStream InputStream]
           [java.net InetSocketAddress]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.time Instant]))


(def creds {:aws-region "us-east-1" :aws-key "test" :aws-secret "test"})


(def location {:aws-creds creds :bucket "source" :key "a.csv"})


(defn missing []
  (throw (ex-info "Missing" {:response {:cognitect.anomalies/category :cognitect.anomalies/not-found}})))


(deftest pagination-filters-and-empty-schema
  (let [calls   (atom [])
        stopped (atom 0)
        object  (fn [key size] {:Key key :Size size :LastModified (java.util.Date/from (Instant/parse "2026-01-01T00:00:00Z")) :ETag "\"opaque\""})]
    (with-redefs [s3/make-client (constantly ::client)
                  aws/stop       (fn [_] (swap! stopped inc))
                  s3/invoke!     (fn [_ op request]
                                   (swap! calls conj [op request])
                                   (is (= :ListObjectsV2 op))
                                   (case (:ContinuationToken request)
                                     nil {:Contents [(object "prefix/a.txt" 1)] :IsTruncated true :NextContinuationToken "next"}
                                     "next" {:Contents [(object "prefix/b.csv" 2) (object "prefix/c.csv" 3)] :IsTruncated false}))]
      (let [rows (vec (ds/rows (s3/list-objects {:aws-creds creds :bucket "source" :prefix "prefix/" :extensions ["csv"] :page-size 1 :limit 1})))]
        (is (= ["prefix/b.csv"] (mapv :key rows)))
        (is (= "\"opaque\"" (:etag (first rows))))
        (is (= 2 (count @calls)))
        (is (every? #(= "prefix/" (get-in % [1 :Prefix])) @calls))
        (is (= 1 @stopped)))
      (let [empty (s3/list-objects {:aws-creds creds :bucket "source" :extensions ["png"]})]
        (is (zero? (ds/row-count empty)))
        (is (= s3/listing-columns (vec (ds/column-names empty)))))
      (is (zero? (ds/row-count (s3/list-objects {:aws-creds creds :bucket "source" :limit 0})))))))


(deftest read-modes-close-body-and-client
  (doseq [mode [:memory :dataset :file :stream]]
    (let [closed  (atom 0)
          stopped (atom 0)
          path    (str (Files/createTempDirectory "collet-s3-read-" (make-array FileAttribute 0)))
          input   (proxy [ByteArrayInputStream] [(.getBytes "a,b\n1,2\n" "UTF-8")]
                    (close [] (swap! closed inc)))]
      (try
        (with-redefs [s3/make-client (constantly ::client)
                      aws/stop       (fn [_] (swap! stopped inc))
                      s3/invoke!     (fn [_ op request]
                                       (is (= :GetObject op))
                                       (is (= {:Bucket "source" :Key "a.csv"} request))
                                       {:Body input})]
          (let [result (s3/read-object (assoc location
                                         :as mode
                                         :destination (str path "/copy.csv")))]
            (case mode
              :memory (is (= "a,b\n1,2\n" (String. ^bytes result "UTF-8")))
              :dataset (is (= [{:a 1 :b 2}] (vec (ds/rows result))))
              :file (is (= "a,b\n1,2\n" (slurp (:path result))))
              :stream (do (is (zero? @stopped))
                          (is (zero? @closed))
                          (.close ^InputStream result)
                          (.close ^InputStream result))))
          (is (= 1 @closed))
          (is (= 1 @stopped)))
        (finally (file/delete-file {:path path :recursive? true}))))))


(deftest bounded-and-failed-reads-release-resources
  (let [closed  (atom false)
        stopped (atom 0)]
    (with-redefs [s3/make-client (constantly ::client)
                  aws/stop       (fn [_] (swap! stopped inc))
                  s3/invoke!     (fn [_ _ _]
                                   {:Body (proxy [ByteArrayInputStream] [(byte-array [1 2 3])]
                                            (close [] (reset! closed true)))})]
      (is (thrown? Exception (s3/read-object (assoc location :max-bytes 1))))
      (is @closed)
      (is (= 1 @stopped)))
    (with-redefs [s3/make-client (constantly ::client)
                  aws/stop       (fn [_] (swap! stopped inc))
                  s3/invoke!     (fn [_ _ _] (missing))]
      (is (thrown? Exception (s3/read-object location)))
      (is (= 2 @stopped)))))


(deftest get-object-stream-is-available-before-the-full-response
  (let [server  (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        finish  (promise)
        options (-> location
                    (assoc :as :stream)
                    (assoc-in [:aws-creds :endpoint-override]
                              {:protocol :http :hostname "127.0.0.1" :port (.getPort (.getAddress server))}))]
    (.createContext server
                    "/"
                    (reify
                     HttpHandler
                     (handle [_ exchange]
                       (.sendResponseHeaders exchange 200 2)
                       (with-open [output (.getResponseBody exchange)]
                         (.write output 1)
                         (.flush output)
                         (deref finish 10000 nil)
                         (.write output 2)))))
    (.start server)
    (let [reading (future (s3/read-object options))]
      (try
        (let [result (deref reading 5000 ::timed-out)]
          (is (instance? InputStream result))
          (when (instance? InputStream result)
            (with-open [^InputStream input result]
              (is (= 1 (.read input)))
              (deliver finish true)
              (is (= 2 (.read input)))
              (is (= -1 (.read input))))))
        (finally
         (deliver finish true)
         (.stop server 0)
         (future-cancel reading))))))


(deftest s3-diagnostics-redact-credentials
  (doseq [type [::s3/sink ::s3/list ::s3/read ::s3/stat ::s3/exists? ::s3/copy ::s3/move ::s3/delete]]
    (is (true? (:collet/sensitive? (action/prep {:type type})))))
  (let [spec    (action/prep {:type      ::s3/stat
                              :name      :stat
                              :selectors {'credentials [:config :aws]}
                              :params    (assoc location :aws-creds 'credentials)})
        context {:config {:aws creds}}]
    (with-redefs [s3/stat-object (fn [params]
                                   (is (= creds (:aws-creds params)))
                                   {:size-bytes 10})]
      (let [[_ observation] ((core/compile-prepared-action nil spec) context)]
        (is (nil? (:params observation)))))
    (with-redefs [s3/stat-object (fn [_] (throw (ex-info "request failed" {:request {:key "a.csv"}})))]
      (let [failure (try ((core/compile-prepared-action nil spec) context)
                         (catch clojure.lang.ExceptionInfo error (ex-data error)))]
        (is (= {:action :stat} failure))))))


(deftest arrow-sink-and-dataset-read-through-s3
  (let [stored  (atom nil)
        closed  (atom 0)
        stopped (atom 0)
        batch   (ds/->dataset [{:id 1 :label "one"} {:id 2 :label nil}])
        object  (assoc location :key "report.ARROW")]
    (with-redefs [s3/make-client (constantly ::client)
                  aws/stop       (fn [_] (swap! stopped inc))
                  s3/invoke!     (fn [_ op request]
                                   (is (= "report.ARROW" (:Key request)))
                                   (case op
                                     :PutObject (do (reset! stored (.readAllBytes ^InputStream (:Body request)))
                                                    {:ETag "\"test\""})
                                     :GetObject {:Body (proxy [ByteArrayInputStream] [@stored]
                                                         (close [] (swap! closed inc)))}))]
      (is (= {:bucket "source" :key "report.ARROW" :etag "\"test\""}
             (s3/upload-file (assoc object
                               :file-name (:key object)
                               :input [batch batch]
                               :format :arrow))))
      (is (= [{:id 1 :label "one"} {:id 2} {:id 1 :label "one"} {:id 2}]
             (vec (ds/rows (s3/read-object (assoc object :as :dataset))))))
      (is (thrown-with-msg? Exception
                            #"max-bytes"
                            (s3/read-object (assoc object
                                              :as :dataset
                                              :format :arrow
                                              :max-bytes 1))))
      (is (= 2 @closed))
      (is (= 3 @stopped)))))


(deftest parquet-dataset-read-infers-the-key-and-closes-the-response
  (let [path    (Files/createTempFile "collet-s3-parquet-" ".part" (make-array FileAttribute 0))
        closed  (atom 0)
        stopped (atom 0)]
    (try
      (file/write-into-file {:file-name (str path) :format :parquet :input [{:id 1} {:id 2}]})
      (let [data   (Files/readAllBytes path)
            object (assoc location
                     :key "report.PARQUET"
                     :as :dataset)]
        (with-redefs [s3/make-client (constantly ::client)
                      aws/stop       (fn [_] (swap! stopped inc))
                      s3/invoke!     (fn [_ _ _]
                                       {:Body (proxy [ByteArrayInputStream] [data]
                                                (close [] (swap! closed inc)))})]
          (is (= [{:id 1} {:id 2}] (vec (ds/rows (s3/read-object object)))))
          (is (thrown-with-msg? Exception
                                #"max-bytes"
                                (s3/read-object (assoc object :max-bytes (dec (alength data))))))
          (is (= 2 @closed))
          (is (= 2 @stopped))))
      (finally (Files/deleteIfExists path)))))


(deftest parquet-batches-stage-once-and-clean-up-on-early-exit
  (let [source    (Files/createTempFile "collet-s3-source-" ".parquet" (make-array FileAttribute 0))
        get-count (atom 0)
        closed    (atom 0)
        stopped   (atom 0)
        staged    (atom [])
        open      parquet/open-batches]
    (try
      (file/write-into-file {:file-name (str source) :format :parquet :input (ds/->dataset {:id (range 5000)})})
      (with-redefs [s3/make-client       (constantly ::client)
                    aws/stop             (fn [_] (swap! stopped inc))
                    s3/invoke!           (fn [_ op _]
                                           (is (= :GetObject op))
                                           (swap! get-count inc)
                                           {:Body (proxy [ByteArrayInputStream] [(Files/readAllBytes source)]
                                                    (close [] (swap! closed inc)))})
                    parquet/open-batches (fn [path key-fn batch-size]
                                           (swap! staged conj path)
                                           (open path key-fn batch-size))]
        (let [options (assoc location
                        :key "report.PARQUET"
                        :as :batches
                        :batch-size 512
                        :keywordize false)]
          (stream/with-resources
           (let [batches (s3/read-object options)]
             (is (= [1 1 1] [@get-count @closed @stopped]))
             (is (empty? @staged))
             (let [batch (first batches)]
               (is (= 512 (ds/row-count batch)))
               (is (= {"id" 0} (first (ds/rows batch)))))
             (is (= (range 5000) (map #(get % "id") (stream/rows batches))))
             (is (= 1 @get-count))
             (is (= 2 (count @staged)))
             (is (apply = @staged))
             (is (file/exists-file? {:path (first @staged)}))))
          (is (not (file/exists-file? {:path (first @staged)})))
          (is (thrown-with-msg? Exception #":batch-size" (s3/read-object (assoc options :batch-size 0))))
          (is (= [1 1 1] [@get-count @closed @stopped]))
          (is (thrown-with-msg? Exception #"max-bytes" (s3/read-object (assoc options :max-bytes 1))))
          (is (thrown-with-msg? Exception #"Parquet" (s3/read-object (assoc options :format :csv))))
          (is (= [3 3 3] [@get-count @closed @stopped]))))
      (finally (Files/deleteIfExists source)))))


(deftest staged-parquet-batches-preserve-logical-types
  (let [source (Files/createTempFile "collet-s3-source-" ".parquet" (make-array FileAttribute 0))
        data   (atom nil)
        gets   (atom 0)]
    (try
      (with-open [c (java.sql.DriverManager/getConnection "jdbc:duckdb:")
                  s (.prepareStatement c
                                       (str "COPY (SELECT uuid '12345678-1234-1234-1234-123456789abc' AS uid,"
                                            " timestamptz '2024-01-02 05:00:00+02:00' AS zoned)"
                                            " TO ? (FORMAT PARQUET)"))]
        (.setString s 1 (str source))
        (.execute s))
      (with-redefs [s3/make-client (constantly ::client)
                    aws/stop       (fn [_])
                    s3/invoke!     (fn [_ op request]
                                     (case op
                                       :GetObject (do (swap! gets inc)
                                                      {:Body (ByteArrayInputStream. (Files/readAllBytes source))})
                                       :PutObject (do (reset! data (.readAllBytes ^InputStream (:Body request))) {})))]
        (stream/with-resources
         (let [batches (s3/read-object (assoc location
                                         :key "source.parquet"
                                         :as :batches))]
           (s3/upload-file (assoc location
                             :file-name "copy.parquet"
                             :format :parquet
                             :input batches))
           (is (= 1 @gets))
           (is (= [{:uid   #uuid "12345678-1234-1234-1234-123456789abc"
                    :zoned (Instant/parse "2024-01-02T03:00:00Z")}]
                  (vec (ds/rows (file/read-file {:input @data :as :dataset :format :parquet}))))))))
      (finally (Files/deleteIfExists source)))))


(deftest copy-and-move-preserve-source-on-failure
  (let [calls        (atom [])
        copy-result  (atom {:CopyObjectResult {:ETag "\"copy\""}})
        fail-delete? (atom false)
        size         (atom 5)]
    (with-redefs [s3/make-client (constantly ::client)
                  aws/stop       (fn [_])
                  s3/invoke!     (fn [_ op request]
                                   (swap! calls conj [op request])
                                   (case op
                                     :HeadObject (if (= "a.csv" (:Key request)) {:ContentLength @size :ETag "\"source\""} (missing))
                                     :CopyObject @copy-result
                                     :DeleteObject (if @fail-delete? (throw (ex-info "delete failed" {})) {})))]
      (is (= {:bucket "source" :key "b.csv" :etag "\"copy\""}
             (s3/copy-object (assoc location :destination-key "b.csv"))))
      (is (= "\"source\"" (get-in (last @calls) [1 :CopySourceIfMatch])))
      (reset! calls [])
      (reset! copy-result {:CopyObjectResult {}})
      (is (thrown-with-msg? Exception #"no destination ETag" (s3/move-object (assoc location :destination-key "b.csv"))))
      (is (not-any? #(= :DeleteObject (first %)) @calls))
      (reset! copy-result {:CopyObjectResult {:ETag "\"copy\""}})
      (reset! fail-delete? true)
      (let [failure (try (s3/move-object (assoc location :destination-key "b.csv")) (catch Exception e (ex-data e)))]
        (is (:source-retained failure))
        (is (= "b.csv" (get-in failure [:copied :key])))
        (is (= [:DeleteObject {:Bucket "source" :Key "a.csv" :IfMatch "\"source\""}] (last @calls))))
      (reset! calls [])
      (reset! size (inc s3/five-gb-in-bytes))
      (is (thrown-with-msg? Exception #"5 GB" (s3/copy-object (assoc location :destination-key "b.csv"))))
      (is (= [:HeadObject] (mapv first @calls)))
      (is (false? (s3/exists-object? (assoc location :key "missing")))))))


(deftest move-uses-the-original-etag-to-delete
  (let [old-etag            "\"original\""
        new-etag            "\"updated\""
        source-etag         (atom old-etag)
        copied-etag         (atom nil)
        replace-after-copy? (atom false)
        options             (assoc location :destination-key "b.csv")]
    (with-redefs [s3/make-client (constantly ::client)
                  aws/stop       (fn [_])
                  s3/invoke!     (fn [_ operation request]
                                   (case operation
                                     :HeadObject (if (= "a.csv" (:Key request))
                                                   {:ContentLength 5 :ETag @source-etag}
                                                   (missing))
                                     :CopyObject (do
                                                   (is (= old-etag (:CopySourceIfMatch request) @source-etag))
                                                   (reset! copied-etag @source-etag)
                                                   (when @replace-after-copy? (reset! source-etag new-etag))
                                                   {:CopyObjectResult {:ETag "\"copy\""}})
                                     :DeleteObject (let [condition (:IfMatch request)]
                                                     (is (= old-etag condition))
                                                     (if (or (nil? condition) (= condition @source-etag))
                                                       (do (reset! source-etag nil) {})
                                                       (throw (ex-info "Precondition failed"
                                                                       {:response {:cognitect.aws.http/status 412}}))))))]
      (is (= {:bucket "source" :key "b.csv" :etag "\"copy\""} (s3/move-object options)))
      (is (nil? @source-etag))
      (reset! source-etag old-etag)
      (reset! replace-after-copy? true)
      (let [failure (try (s3/move-object options) (catch clojure.lang.ExceptionInfo e e))]
        (is (:source-retained (ex-data failure)))
        (is (:source-changed? (ex-data failure)))
        (is (= "b.csv" (get-in (ex-data failure) [:copied :key]))))
      (is (= new-etag @source-etag))
      (is (= old-etag @copied-etag)))))


(deftest moves-require-a-valid-source-etag
  (let [calls   (atom [])
        options (assoc location :destination-key "b.csv")]
    (with-redefs [s3/make-client (constantly ::client)
                  aws/stop       (fn [_])
                  s3/invoke!     (fn [_ op _] (swap! calls conj op) {:ContentLength 5})]
      (is (thrown-with-msg? Exception #"requires the source object's ETag" (s3/move-object options)))
      (is (= [:HeadObject] @calls)))
    (with-redefs [s3/make-client (fn [& _] (throw (AssertionError. "R2 move must stop before contacting storage")))]
      (is (thrown-with-msg? Exception
                            #"requires conditional DeleteObject"
                            (s3/move-object (assoc-in options
                                             [:aws-creds :endpoint-override]
                                             {:protocol :https
                                              :hostname "example.r2.cloudflarestorage.com"
                                              :port     443})))))))


(deftest permission-errors-are-not-missing-objects
  (with-redefs [s3/make-client (constantly ::client)
                aws/stop       (fn [_])
                s3/invoke!     (fn [_ _ _] (throw (ex-info "Denied" {:response {:cognitect.anomalies/category :cognitect.anomalies/forbidden}})))]
    (is (thrown-with-msg? Exception #"Denied" (s3/exists-object? location)))))


(deftest upload-staging-preserves-input-and-cleans-up
  (let [path     (str (Files/createTempDirectory "collet-s3-upload-" (make-array FileAttribute 0)))
        source   (str path "/same-as-key.txt")
        staged   (atom nil)
        original file/write-into-file]
    (try
      (spit source "keep original")
      (with-redefs [s3/make-client       (constantly ::client)
                    aws/stop             (fn [_])
                    file/write-into-file (fn [options] (reset! staged (:file-name options)) (original options))
                    s3/invoke!           (fn [_ _ request]
                                           (is (= source (:Key request)))
                                           (is (= "keep original" (slurp (:Body request))))
                                           {:ETag "opaque"})]
        (s3/upload-file {:aws-creds creds :bucket "source" :file-name source :input source})
        (is (= "keep original" (slurp source)))
        (is (not (file/exists-file? {:path @staged}))))
      (let [fail-writer (fn [options]
                          (reset! staged (:file-name options))
                          (throw (ex-info "serialize failed" {})))]
        (with-redefs [file/write-into-file fail-writer]
          (is (thrown? Exception (s3/upload-file {:aws-creds creds :bucket "source" :file-name "x" :input []})))
          (is (not (file/exists-file? {:path @staged})))))
      (finally (file/delete-file {:path path :recursive? true})))))


(deftest staging-validates-before-opening-the-upload-client
  (let [stage file/write-into-file]
    (doseq [kind [:native :inferred :valid]]
      (stream/with-resources
       (let [events  (atom [])
             path    (atom nil)
             native? (= :native kind)
             batches (if native?
                       [(ds/new-dataset [(ds/new-column :id (long-array 0))]) (ds/->dataset {:id [1.5]})]
                       [(ds/->dataset {:id (range 200)}) (ds/->dataset {:id [200]})])
             columns {:version 1 :fields [{:key :id :name "id" :type :int64}]}
             source  (stream/view (tf/tracked-reader events batches)
                                  (if native? {} (stream/schema-meta {} columns)))
             input   (if native?
                       source
                       (slicer/do-map-with source
                                           {:with (fn [{:keys [id]}]
                                                    {:tags (tf/single-use-input
                                                            (if (and (= kind :inferred) (= 200 id))
                                                              ["x" 42]
                                                              ["x" "y"]))})}))
             upload  #(s3/upload-file {:bucket    "source"
                                       :aws-creds creds
                                       :file-name "items.parquet"
                                       :input     input
                                       :format    :parquet})]
         (with-redefs [file/write-into-file (fn [opts] (reset! path (:file-name opts)) (stage opts))
                       s3/make-client       (fn [& _] (swap! events conj :client) ::client)
                       aws/stop             (fn [_] (swap! events conj :stop))
                       s3/invoke!           (fn [_ op req]
                                              (swap! events conj op)
                                              (is (pos? (alength (.readAllBytes ^InputStream (:Body req)))))
                                              {:ETag "written"})]
           (case kind
             :native (is (thrown? clojure.lang.ExceptionInfo (upload)))
             :inferred (is (= [[:tags 1] :mixed-values]
                              (try (upload)
                                   (catch clojure.lang.ExceptionInfo e ((juxt :path :reason) (ex-data e))))))
             :valid (is (= "written" (:etag (upload)))))
           (is (= (cond-> [:open :read :read :close] (= :valid kind) (into [:client :PutObject :stop])) @events))
           (is (not (.exists (io/file @path))))))))))


(deftest multipart-batches-abort-on-part-failure
  (let [ops (atom [])]
    (with-redefs [s3/invoke! (fn [_ op request]
                               (swap! ops conj op)
                               (case op
                                 :CreateMultipartUpload {:UploadId "upload"}
                                 :UploadPart (throw (ex-info "part failed" {}))
                                 :AbortMultipartUpload (is (= "upload" (:UploadId request)))))]
      (is (thrown-with-msg? Exception
                            #"part failed"
                            (#'s3/upload-parts! ::client "bucket" "key" (ByteArrayInputStream. (byte-array 8)) 4)))
      (is (= [:CreateMultipartUpload :UploadPart :AbortMultipartUpload] @ops)))))


(deftest ^:integration localstack-object-toolkit
  (let [container   (containers/localstack)
        credentials (assoc creds :endpoint-override {:protocol :http :hostname "localhost" :port (get-in container [:mapped-ports 4566])})
        client      (s3/make-client :s3 credentials)
        base        {:aws-creds credentials :bucket "toolkit-test"}]
    (try
      (s3/invoke! client :CreateBucket {:Bucket "toolkit-test"})
      (doseq [key ["a.csv" "b.csv" "c.txt"]]
        (s3/upload-file (assoc base
                          :file-name key
                          :input "a,b\n1,2\n"
                          :format :text)))
      (is (= 2
             (ds/row-count (s3/list-objects (assoc base
                                              :extensions ["csv"]
                                              :page-size 1)))))
      (is (= [{:a 1 :b 2}]
             (vec (ds/rows (s3/read-object (assoc base
                                             :key "a.csv"
                                             :as :dataset))))))
      (is (= 8 (:size-bytes (s3/stat-object (assoc base :key "a.csv")))))
      (let [key  "data.PARQUET"
            rows [{:n 1 :label "ü"} {:n 2}]]
        (is (= key
               (:key (s3/upload-file (assoc base
                                       :file-name key
                                       :input rows
                                       :format :parquet)))))
        (is (= rows
               (vec (ds/rows (s3/read-object (assoc base
                                               :key key
                                               :as :dataset))))))
        (stream/with-resources
         (let [batches (s3/read-object (assoc base
                                         :key key
                                         :as :batches
                                         :batch-size 1))]
           (is (= [1 1] (mapv ds/row-count batches)))
           (is (= rows (vec (stream/rows batches))))
           (s3/upload-file (assoc base
                             :file-name "copy.parquet"
                             :input batches
                             :format :parquet))
           (is (= rows
                  (vec (ds/rows (s3/read-object (assoc base
                                                  :key "copy.parquet"
                                                  :as :dataset)))))))))
      (let [n       16385
            payload (.repeat "x" 1023)
            invoke  s3/invoke!
            parts   (atom [])]
        (s3/upload-file (assoc base
                          :file-name "large.parquet"
                          :format :parquet
                          :input (ds/->dataset {:value (repeat n payload)})))
        (stream/with-resources
         (let [batches (s3/read-object (assoc base
                                         :key "large.parquet"
                                         :as :batches))]
           (with-redefs [s3/invoke! (fn [client op request]
                                      (when (= op :UploadPart) (swap! parts conj (:PartNumber request)))
                                      (invoke client op request))]
             (s3/upload-file (assoc base
                               :file-name "large.csv"
                               :format :csv
                               :input batches)))))
        (is (= [1 2] @parts))
        (with-open [reader (io/reader (s3/read-object (assoc base
                                                        :key "large.csv"
                                                        :as :stream)))]
          (is (= n (reduce (fn [i row] (if (= payload row) (inc i) (reduced :mismatch))) 0 (line-seq reader))))))
      (s3/copy-object (assoc base
                        :key "a.csv"
                        :destination-key "copy.csv"))
      (is (thrown? Exception
                   (s3/copy-object (assoc base
                                     :key "a.csv"
                                     :destination-key "copy.csv"))))
      (let [failure (try (s3/move-object (assoc base
                                           :key "copy.csv"
                                           :destination-key "moved.csv"))
                         (catch clojure.lang.ExceptionInfo e e))]
        ;; The pinned LocalStack image rejects If-Match on DeleteObject.
        (is (:source-retained (ex-data failure)))
        (is (= "moved.csv" (get-in (ex-data failure) [:copied :key])))
        (is (= 501 (-> failure ex-cause ex-data :response :cognitect.aws.http/status)))
        (is (= "If-Match" (-> failure ex-cause ex-data :response :Error :Header))))
      (is (s3/exists-object? (assoc base :key "copy.csv")))
      (is (s3/exists-object? (assoc base :key "moved.csv")))
      (s3/delete-object (assoc base :key "moved.csv"))
      (is (not (s3/exists-object? (assoc base :key "moved.csv"))))
      (finally (aws/stop client) (tc/stop! container)))))
