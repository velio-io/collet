(ns collet.actions.file-operations-test
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.test :refer [deftest is testing]]
            [collet.actions.file :as file]
            [collet.actions.http :as http]
            [collet.actions.mapper :as mapper]
            [collet.artifact :as artifact]
            [collet.core :as core]
            [collet.stream :as stream]
            [tech.v3.dataset :as ds]
            [tech.v3.libs.arrow :as arrow])
  (:import [java.io ByteArrayInputStream IOException InputStream RandomAccessFile]
           [java.nio.file AtomicMoveNotSupportedException FileAlreadyExistsException Files LinkOption Path]
           [java.nio.file.attribute FileAttribute FileTime PosixFilePermissions]
           [java.sql DriverManager]
           [java.time Instant LocalDate]
           [java.util Date UUID]
           [java.util.concurrent CyclicBarrier TimeUnit]
           [java.util.zip ZipEntry ZipException ZipOutputStream]
           [org.apache.commons.compress.archivers.zip Zip64Mode ZipArchiveEntry ZipArchiveOutputStream]))


(defmacro with-directory
  [[root] & body]
  `(let [~root (str (Files/createTempDirectory "collet-file-test-" (make-array FileAttribute 0)))]
     (try ~@body (finally (file/delete-file {:path ~root :recursive? true})))))


(deftest content-round-trips-and-read-modes
  (with-directory [root]
                  (doseq [[format input] [[:text "literal text with ü and a nonexistent/path"]
                                          [:bytes (byte-array [0 -1 1 2])]
                                          [:edn {:nested [1 "hello"]}]
                                          [:json [{:a 1} {:a 2}]]]]
                    (let [path (str root "/" (name format))]
                      (file/write-into-file {:file-name path :input input :format format})
                      (let [actual (file/read-file {:path path :format format})]
                        (is (= (if (bytes? input) (seq input) input)
                               (if (bytes? actual) (seq actual) actual))))
                      (when (#{:json :edn} format)
                        (when (= :json format)
                          (is (= [{:a 1} {:a 2}] (vec (ds/rows (file/read-file {:path path :as :dataset :format format})))))))))
                  (let [path (str root "/rows.csv")
                        rows [{:a 1 :b "ü"} {:a 2 :b "q"}]]
                    (file/write-into-file {:file-name path :input rows :format :csv :csv-header? true})
                    (is (= rows (vec (ds/rows (file/read-file {:path path :as :dataset})))))
                    (with-open [input ^InputStream (file/read-file {:path path :as :stream})]
                      (is (pos? (alength (.readAllBytes input)))))
                    (let [destination (str root "/copied.csv")]
                      (is (= (file/file-receipt destination)
                             (file/read-file {:path path :as :file :destination destination})))
                      (is (= (slurp path) (slurp destination)))
                      (is (thrown? Exception (file/read-file {:path path :as :file :destination destination})))))))


(deftest bounded-reads-close-input-and-preserve-existing-output
  (with-directory [root]
                  (doseq [as [:memory :dataset :file]]
                    (let [closed?     (atom false)
                          input       (proxy [ByteArrayInputStream] [(.getBytes "123456" "UTF-8")]
                                        (close [] (reset! closed? true)))
                          destination (str root "/output")]
                      (spit destination "keep")
                      (is (thrown-with-msg? Exception
                                            #"max-bytes"
                                            (file/read-content input {:as as :max-bytes 2 :destination destination :overwrite? true})))
                      (is @closed?)
                      (is (= "keep" (slurp destination)))))
                  (let [closed? (atom false)
                        input   (proxy [ByteArrayInputStream] [(byte-array [1])]
                                  (close [] (reset! closed? true)))]
                    (is (identical? input (file/read-content input {:as :stream})))
                    (is (false? @closed?))
                    (.close input)
                    (is @closed?))))


(deftest read-to-file-closes-source-before-publication
  (with-directory [root]
                  (let [path   (str root "/result")
                        closed (atom 0)
                        input  (proxy [ByteArrayInputStream] [(byte-array [1])]
                                 (close []
                                   (swap! closed inc)
                                   (throw (IOException. "close failed"))))]
                    (spit path "previous")
                    (is (thrown-with-msg? IOException
                                          #"close failed"
                                          (file/read-content input {:as :file :destination path :overwrite? true})))
                    (is (= 1 @closed))
                    (is (= "previous" (slurp path)))
                    (is (= ["result"] (vec (.list (io/file root))))))
                  (let [closed (atom 0)
                        input  (proxy [ByteArrayInputStream] [(byte-array [1])]
                                 (close [] (swap! closed inc)))]
                    (is (thrown-with-msg? Exception #"require :destination" (file/read-content input {:as :file})))
                    (is (= 1 @closed)))))


(deftest sink-publishes-with-ordinary-or-existing-permissions
  (with-directory [root]
                  (let [control (str root "/control")]
                    (spit control "ordinary file")
                    (let [ordinary (Files/getPosixFilePermissions (file/file-path control) file/no-links)
                          shared   (PosixFilePermissions/fromString "rw-r-----")]
                      (doseq [[format data] [[:text "incoming"] [:csv (ds/->dataset [{:id 1}])]]]
                        (let [path    (file/file-path (str root "/" (name format)))
                              options {:file-name (str path) :input data :format format}]
                          (file/write-into-file options)
                          (is (= ordinary (Files/getPosixFilePermissions path file/no-links)))
                          (Files/setPosixFilePermissions path shared)
                          (file/write-into-file options)
                          (is (= shared (Files/getPosixFilePermissions path file/no-links)))))))))


(deftest staged-publication-respects-overwrite
  (with-directory [root]
                  (let [path   (str root "/result")
                        gate   (CyclicBarrier. 2)
                        writer (fn [value]
                                 (future
                                  (let [input (proxy [ByteArrayInputStream] [(.getBytes ^String value "UTF-8")]
                                                (transferTo [output]
                                                  (let [n (proxy-super transferTo output)]
                                                    (.await gate 5 TimeUnit/SECONDS)
                                                    n)))]
                                    (try
                                      (file/read-content input {:as :file :destination path})
                                      value
                                      (catch FileAlreadyExistsException _ :collision)))))]
                    (let [attempts [(writer "first") (writer "second")]
                          results  (mapv #(deref % 10000 :timeout) attempts)]
                      (is (= 1 (count (filter #{:collision} results))))
                      (is (= [(slurp path)] (filterv string? results)))
                      (is (= ["result"] (mapv :file-name (ds/rows (file/list-files {:path root})))))))
                  (let [path (str root "/directory")]
                    (file/mkdir {:path path})
                    (is (thrown? IOException (file/write-into-file {:file-name path :input "value" :format :text})))
                    (is (= :directory (:type (file/stat-file {:path path})))))))


(deftest csv-encoding-and-in-place-file-input
  (with-directory [root]
                  (let [path (str root "/utf16.csv")]
                    (file/write-into-file {:file-name path :input "name\nü\n" :format :text :encoding "UTF-16"})
                    (is (= [{:name "ü"}] (vec (ds/rows (file/read-file {:path path :as :dataset :encoding "UTF-16"})))))
                    (let [before (seq (file/read-file {:path path}))]
                      (file/write-into-file {:file-name path :input path})
                      (is (= before (seq (file/read-file {:path path}))))))
                  (let [path (str root "/records.edn")]
                    (file/write-into-file {:file-name path :input (ds/->dataset [{:n 1}]) :format :edn})
                    (is (= [{:n 1}] (vec (ds/rows (file/read-file {:path path :as :dataset :format :edn}))))))
                  (spit (str root "/invalid.zip") "not a ZIP")
                  (is (thrown? Exception (file/unzip-file {:path (str root "/invalid.zip") :destination (str root "/invalid-output")})))))


(deftest failed-sinks-preserve-destination
  (with-directory [root]
                  (let [path   (str root "/out")
                        closed (atom 0)
                        source (proxy [InputStream] []
                                 (read
                                   ([] (throw (IOException. "interrupted copy")))
                                   ([buffer] (throw (IOException. "interrupted copy")))
                                   ([buffer offset length] (throw (IOException. "interrupted copy"))))
                                 (close [] (swap! closed inc)))]
                    (spit path "previous")
                    (is (thrown-with-msg? IOException
                                          #"interrupted copy"
                                          (file/write-into-file {:file-name path :input source})))
                    (binding [http/*transport*
                              (fn [_]
                                {:status 404
                                 :body   (proxy [ByteArrayInputStream] [(.getBytes "error body" "UTF-8")]
                                           (close [] (swap! closed inc)))})]
                      (is (thrown-with-msg? Exception
                                            #"HTTP download failed"
                                            (file/write-into-file {:file-name path :input "https://example.invalid/data"}))))
                    (is (= 2 @closed))
                    (is (= "previous" (slurp path)))
                    (is (= ["out"] (mapv :file-name (ds/rows (file/list-files {:path root}))))))))


(deftest copy-closes-source-on-staging-failure-and-before-publication
  (with-directory [root]
                  (let [path   (str root "/out")
                        closed (atom 0)
                        source (proxy [ByteArrayInputStream] [(byte-array [1])]
                                 (close [] (swap! closed inc)))]
                    (spit path "previous")
                    (is (thrown? IOException (file/write-into-file {:file-name (str path "/child") :input source})))
                    (is (= 1 @closed))
                    (let [source (proxy [ByteArrayInputStream] [(byte-array [1])]
                                   (close [] (throw (IOException. "close failed"))))]
                      (is (thrown-with-msg? IOException #"close failed" (file/write-into-file {:file-name path :input source}))))
                    (is (= "previous" (slurp path)))
                    (is (= ["out"] (mapv :file-name (ds/rows (file/list-files {:path root}))))))))


(deftest edn-streaming-and-strict-read
  (with-directory [root]
                  (let [path  (str root "/data.edn")
                        value {:uuid (UUID/randomUUID) :instant (Date. 0) :nested [1 :b #{'c} '(2 3)]}]
                    (binding [*print-length*   1
                              *print-level*    1
                              *print-meta*     true
                              *print-readably* false]
                      (file/write-into-file {:file-name path :input value :format :edn}))
                    (is (= value (file/read-file {:path path :format :edn})))
                    (file/write-into-file {:file-name path :input (java.sql.Timestamp. 13) :format :edn})
                    (is (= (Date. 13) (file/read-file {:path path :format :edn})))
                    (doseq [text ["" "[1] [2]" "#custom 3"]]
                      (is (thrown? Exception (file/read-file {:input (.getBytes ^String text "UTF-8") :format :edn}))))
                    (let [batches (mapv ds/->dataset [[{:n 1}] [{:n 2}]])]
                      (file/write-into-file {:file-name path :input batches :format :edn})
                      (is (= [{:n 1} {:n 2}] (vec (ds/rows (file/read-file {:path path :as :dataset}))))))
                    (let [before (slurp path)]
                      (is (thrown-with-msg? Exception
                                            #"Unsupported EDN value"
                                            (file/write-into-file {:file-name path :input [1 (Object.)] :format :edn})))
                      (is (= before (slurp path)))))))


(deftest batches-write-one-csv-header-and-sparse-json
  (with-directory [root]
                  (let [path        (str root "/data.csv")
                        first-batch (ds/->dataset (array-map :id [1] :label ["first"]))
                        reversed    (ds/->dataset (array-map :label ["second"] :id [2]))
                        opened      (atom 0)
                        batches     (stream/view #(do (swap! opened inc) [first-batch first-batch reversed]) {})
                        options     {:file-name path :format :csv :csv-header? true}]
                    (file/write-into-file (assoc options :input batches))
                    (is (= "id,label\n1,first\n1,first\n2,second\n" (slurp path)))
                    (is (= 1 @opened))
                    (is (thrown-with-msg? Exception
                                          #"matching columns"
                                          (file/write-into-file (assoc options :input [first-batch (ds/->dataset [{:id 3}])]))))
                    (is (= "id,label\n1,first\n1,first\n2,second\n" (slurp path)))
                    (file/write-into-file (assoc options :input (stream/view (constantly []) {})))
                    (is (= "" (slurp path))))
                  (let [path (str root "/mixed.JSON")]
                    (file/write-into-file {:file-name path :input [(ds/->dataset [{:a 1}]) (ds/->dataset [{:b 2}])] :format :json})
                    (is (= [{:a 1} {:b 2}] (vec (ds/rows (file/read-file {:path path :as :dataset}))))))))


(deftest dataset-format-inference-and-arrow-round-trip
  (with-directory [root]
                  (let [path    (str root "/data.ARROW")
                        batch   (ds/->dataset [{:id 1 :label "ü"} {:id 2 :label nil}])
                        options {:file-name path :format :arrow}]
                    (file/write-into-file (assoc options :input [batch batch]))
                    (let [size   (Files/size (file/file-path path))
                          result (file/read-file {:path path :as :dataset :max-bytes size})]
                      (is (= [{:id 1 :label "ü"} {:id 2} {:id 1 :label "ü"} {:id 2}] (vec (ds/rows result))))
                      (is (= [:int64 :string] (mapv #(-> % meta :datatype) (vals result))))
                      (is (= ["id" "label"] (vec (ds/column-names (file/read-file {:path path :as :dataset :keywordize false})))))
                      (is (thrown-with-msg? Exception #"max-bytes" (file/read-file {:path path :as :dataset :max-bytes (dec size)}))))
                    (is (thrown-with-msg? Exception
                                          #"matching column"
                                          (file/write-into-file (assoc options :input [batch (ds/->dataset [{:id "wrong" :label "s"}])]))))
                    (is (= 4 (ds/row-count (file/read-file {:path path :as :dataset}))))
                    (file/write-into-file (assoc options :input (ds/select-rows batch [])))
                    (let [empty (file/read-file {:path path :as :dataset})]
                      (is (= [:id :label] (vec (ds/column-names empty))))
                      (is (zero? (ds/row-count empty)))))
                  (let [data "id\n1\n"
                        path (str root "/mislabelled.json")]
                    (spit path data)
                    (is (= [{:id 1}] (vec (ds/rows (file/read-file {:path path :as :dataset :format :csv})))))
                    (is (= [{:id 1}] (vec (ds/rows (file/read-file {:input (.getBytes data "UTF-8") :as :dataset}))))))))


(deftest arrow-writes-batches-through-one-lazy-cursor
  (with-directory [root]
                  (let [first-batch     (ds/->dataset [{:id 1}])
                        last-batch      (ds/->dataset [{:id 2}])
                        opened          (atom 0)
                        tail-requested? (atom false)
                        batches         (stream/view #(do
                                                        (swap! opened inc)
                                                        (cons first-batch
                                                              (lazy-seq
                                                               (reset! tail-requested? true)
                                                               (list last-batch))))
                                                     {})]
                    (with-redefs [arrow/dataset-seq->stream! (fn [_ _ datasets]
                                                               (is (not (empty? datasets)))
                                                               (is (false? @tail-requested?))
                                                               (is (= [first-batch last-batch]
                                                                      (vec (iterator-seq (.iterator ^Iterable datasets))))))]
                      (file/write-into-file {:file-name (str root "/data.arrow") :format :arrow :input batches}))
                    (is (= 1 @opened)))))


(deftest parquet-preserves-order-types-and-byte-limits
  (with-directory [root]
                  (let [path    (str root "/data.PARQUET")
                        quoted  (str root "/owner's [data]")
                        day     (LocalDate/parse "2024-01-02")
                        rows    [{:id 1 :label "ü" :day day :value (float 1.5)}
                                 {:id 2 :label nil :day nil :value nil}]
                        batch   (ds/->dataset rows)
                        options {:file-name path :format :parquet}]
                    (file/write-into-file (assoc options :input [batch batch]))
                    (let [size   (Files/size (file/file-path path))
                          result (file/read-file {:path path :as :dataset})]
                      (is (= [(first rows) {:id 2}] (vec (take 2 (ds/rows result)))))
                      (is (= [1 2 1 2] (vec (:id result))))
                      (is (= [:int64 :string :packed-local-date :float32] (mapv #(-> % meta :datatype) (vals result))))
                      (is (= result (file/read-file {:path path :as :dataset :max-bytes size})))
                      (is (thrown-with-msg? Exception
                                            #"max-bytes"
                                            (file/read-file {:path path :as :dataset :max-bytes (dec size)}))))
                    (file/write-into-file (assoc options
                                            :file-name quoted
                                            :input (ds/select-rows batch [])))
                    (let [empty (file/read-file {:path quoted :as :dataset :format :parquet :keywordize false})]
                      (is (= ["id" "label" "day" "value"] (vec (ds/column-names empty))))
                      (is (= [:int64 :string :packed-local-date :float32] (mapv #(-> % meta :datatype) (vals empty))))
                      (is (zero? (ds/row-count empty))))
                    (is (thrown-with-msg? Exception
                                          #"matching column"
                                          (file/write-into-file (assoc options :input [batch (ds/->dataset [{:id 3}])]))))
                    (is (= [1 2 1 2] (vec (:id (file/read-file {:path path :as :dataset})))))
                    (is (= #{"data.PARQUET" "owner's [data]"}
                           (set (map :file-name (ds/rows (file/list-files {:path root})))))))))


(deftest parquet-batches-are-lazy-replayable-and-task-scoped
  (with-directory [root]
                  (let [path    (str root "/owner's.PARQUET")
                        n       (+ (* 2 256) 7)
                        options {:path path :as :batches}
                        opens   (atom [])
                        open    artifact/open-parquet-batches]
                    (file/write-into-file {:file-name path :format :parquet :input (ds/->dataset {:id (range n)})})
                    (with-redefs [artifact/open-parquet-batches (fn [path key-fn batch-size]
                                                                  (swap! opens conj (str path))
                                                                  (open path key-fn batch-size))]
                      (let [handle (stream/with-resources
                                    (let [batches (file/read-file options)]
                                      (is (:ds-seq (meta batches)))
                                      (is (empty? @opens))
                                      (is (= {:id 0} (:current (mapper/map-sequence {:sequence batches} nil))))
                                      (is (= [(.getCanonicalPath (io/file path))] @opens))
                                      (is (= [256 256 7] (mapv ds/row-count batches)))
                                      (is (= (range n) (map :id (stream/rows batches))))
                                      (is (= 3 (count @opens)))
                                      batches))]
                        (is (thrown-with-msg? Exception #"closed" (seq handle)))
                        (is (file/exists-file? {:path path}))))
                    (let [bytes (Files/readAllBytes (file/file-path path))]
                      (stream/with-resources
                       (let [batches (file/read-file {:input      bytes
                                                      :as         :batches
                                                      :format     :parquet
                                                      :batch-size 128
                                                      :keywordize false
                                                      :max-bytes  (alength bytes)})]
                         (is (= {"id" 0} (first (stream/rows batches))))
                         (is (= [128 128 128 128 7] (mapv ds/row-count batches)))))
                      (is (thrown-with-msg? Exception
                                            #"max-bytes"
                                            (file/read-file (assoc options :max-bytes (dec (alength bytes))))))
                      (is (thrown-with-msg? Exception #"Parquet" (file/read-file (assoc options :format :csv))))
                      (is (thrown-with-msg? Exception #"Parquet" (file/read-file {:input bytes :as :batches})))))))


(deftest parquet-batch-size-is-local-to-the-reader
  (with-directory [root]
                  (let [path    (str root "/sizes.parquet")
                        options {:path path :as :batches}
                        n       (+ stream/row-limit 7)]
                    (file/write-into-file {:file-name path :format :parquet :input (ds/->dataset {:id (range n)})})
                    (stream/with-resources
                     (let [large (file/read-file (assoc options :batch-size stream/row-limit))
                           small (file/read-file (assoc options :batch-size 97))]
                       (is (= [stream/row-limit 7] (mapv ds/row-count large)))
                       (is (= 97 (ds/row-count (first small))))
                       (is (= 256 (ds/row-count (first (file/read-file options)))))
                       (is (= (range n) (map :id (stream/rows small))))
                       (is (= [stream/row-limit 7] (mapv ds/row-count large)))))
                    (is (= n
                           (ds/row-count (file/read-file (assoc options
                                                           :as :dataset
                                                           :batch-size 1)))))
                    (doseq [size [nil 0 -1 1.5 "512" (inc stream/row-limit)]]
                      (is (thrown-with-msg? Exception #":batch-size" (file/read-file (assoc options :batch-size size))))))))


(deftest parquet-batches-preserve-empty-and-null-columns
  (with-directory [root]
                  (let [path         (str root "/orders.parquet")
                        source       (ds/->dataset {:id [1 2 3] :label [nil nil "end"]})
                        read-batches #(file/read-file {:path path :as :batches :batch-size 2 :keywordize false})]
                    (doseq [data [source (ds/select-rows source [])]]
                      (file/write-into-file {:file-name path :input data :format :parquet})
                      (stream/with-resources
                       (let [batches (read-batches)]
                         (is (= (if (zero? (ds/row-count data)) [0] [2 1]) (mapv ds/row-count batches)))
                         (doseq [batch batches]
                           (is (= ["id" "label"] (vec (ds/column-names batch))))
                           (is (= [:int64 :string] (mapv #(-> % meta :datatype) (vals batch)))))
                         (is (= (vec (:label data)) (vec (mapcat #(get % "label") batches))))))))))


(deftest wide-parquet-batches-split-without-overwriting-earlier-slices
  (with-directory [root]
                  (let [path   (str root "/data.parquet")
                        labels (mapv #(str % (apply str (repeat 1024 "x"))) (range 13))]
                    (file/write-into-file {:file-name path :input (ds/->dataset {:label labels}) :format :parquet})
                    (stream/with-resources
                     (with-redefs [stream/byte-target 2500]
                       (let [batches (vec (file/read-file {:path path :as :batches :batch-size 6}))]
                         (is (= [2 2 2 2 2 2 1] (mapv ds/row-count batches)))
                         (is (= labels (vec (mapcat :label batches))))))))))


(deftest ^:integration parquet-sink-writes-wide-batches-in-order
  (with-directory [root]
                  (let [source (str root "/wide.parquet")
                        target (str root "/output.parquet")]
                    ;; 8,192 rows with 16 KiB strings used to require one 128 MiB allocation
                    ;; just for a single column of the output row group.
                    (with-open [connection (DriverManager/getConnection "jdbc:duckdb:")
                                statement  (.prepareStatement connection
                                                              (str "COPY (SELECT i AS id, repeat(md5(i::varchar), 512) AS payload"
                                                                   " FROM range(8192) t(i)) TO ?"
                                                                   " (FORMAT PARQUET, COMPRESSION ZSTD, ROW_GROUP_SIZE 2048)"))]
                      (.setString statement 1 source)
                      (.execute statement))
                    (stream/with-resources
                     (file/write-into-file {:file-name target
                                            :format    :parquet
                                            :input     (file/read-file {:path source :as :batches})})
                     (let [rows (stream/rows (file/read-file {:path target :as :batches}))]
                       (is (= 8192
                              (reduce (fn [i {:keys [id payload]}]
                                        (if (and (= i id) (= 16384 (count payload))) (inc i) (reduced :mismatch)))
                                      0
                                      rows))))))))


(deftest parquet-batches-release-staging-on-errors-and-explicit-close
  (let [staged  (atom nil)
        write!  @#'file/write-stream!
        options {:as :batches :format :parquet :input (.getBytes "bad parquet" "UTF-8")}]
    (with-redefs-fn {#'file/write-stream! (fn [input path limit]
                                            (reset! staged path)
                                            (write! input path limit))}
      (fn []
        (is (thrown-with-msg? Exception #":batch-size" (file/read-file (assoc options :batch-size 0))))
        (is (nil? @staged))
        (is (thrown-with-msg? Exception #"max-bytes" (file/read-file (assoc options :max-bytes 1))))
        (is (not (file/exists-file? {:path @staged})))
        (is (thrown? java.sql.SQLException
                     (stream/with-resources (seq (file/read-file options)))))
        (is (not (file/exists-file? {:path @staged})))
        (let [handle (file/read-file options)
              close  (:collet/close (meta handle))]
          (is (file/exists-file? {:path @staged}))
          (close)
          (close)
          (is (not (file/exists-file? {:path @staged})))
          (is (thrown-with-msg? Exception #"closed" (seq handle))))))))


(deftest parquet-batches-through-mapper-and-sink
  (with-directory [root]
                  (let [path        (str root "/source.parquet")
                        target      (str root "/sink.parquet")
                        n           (+ stream/row-limit 17)
                        read-action {:name :load :type ::file/read :params {:path path :as :batches :batch-size 512}}
                        mapper-task {:name     :rows
                                     :setup    [read-action]
                                     :actions  [{:name      :item
                                                 :type      :mapper
                                                 :selectors {'rows [:state :load]}
                                                 :params    {:sequence 'rows}}]
                                     :iterator {:next [:true? [:$mapper/has-next-item]]}
                                     :return   [:state :item :current]}
                        sink        (fn [selector]
                                      {:name      :save
                                       :type      ::file/sink
                                       :selectors {'rows selector}
                                       :params    {:file-name target :format :parquet :input 'rows}})
                        save-task   {:name :save :inputs [:rows] :actions [(sink [:inputs :rows])]}
                        open        artifact/open-parquet-batches
                        ctx         (core/context {:data-dir (str root "/store")})]
                    (try
                      (file/write-into-file {:file-name path :format :parquet :input (ds/->dataset {:id (range n)})})
                      (doseq [tasks [[{:name :save :actions [read-action (sink [:state :load])]}]
                                     [{:name :rows :actions [read-action]} save-task]
                                     [mapper-task save-task]]]
                        (let [pipeline (core/compile-pipeline {:name :parquet-batches :tasks tasks})
                              sizes    (atom [])]
                          (with-redefs [artifact/open-parquet-batches (fn [path key-fn batch-size]
                                                                        (swap! sizes conj batch-size)
                                                                        (open path key-fn batch-size))]
                            (is (= :done (:run/status @(core/start ctx pipeline {}))))
                            (is (= [512] @sizes))
                            (is (= (range n) (vec (:id (file/read-file {:path target :as :dataset}))))))))
                      (finally (core/close ctx))))))


(defn- parquet-source! [path query]
  (with-open [c (DriverManager/getConnection "jdbc:duckdb:")
              s (.prepareStatement c (str "COPY (" query ") TO ? (FORMAT PARQUET)"))]
    (.setString s 1 path)
    (.execute s))
  path)


(defn- parquet-types [path]
  (with-open [c (DriverManager/getConnection "jdbc:duckdb:")
              s (.prepareStatement c "SELECT * FROM read_parquet(?) LIMIT 0")]
    (.setString s 1 path)
    (with-open [result (.executeQuery s)]
      (let [metadata (.getMetaData result)]
        (mapv #(.getColumnTypeName metadata %) (range 1 (inc (.getColumnCount metadata))))))))


(deftest parquet-batches-round-trip-logical-types
  (with-directory [root]
                  (doseq [columns ["uuid '12345678-1234-1234-1234-123456789abc' AS uid"
                                   "timestamptz '2024-01-02 12:34:56.123456+05:00' AS zoned"
                                   "timestamp '2024-01-02 12:34:56.123456' AS created"
                                   "timestamp_ns '2024-01-02 12:34:56.123456789' AS created"
                                   "[1, NULL, 3] AS ids, {'x': 3} AS info"
                                   "TRUE AS yes, FALSE AS no, 0::TINYINT AS tiny, [FALSE, TRUE, NULL] AS flags"
                                   "NULL::UUID AS uid, NULL::TIMESTAMP_NS AS ns WHERE FALSE"]]
                    (testing columns
                      (let [source (parquet-source! (str root "/source.parquet") (str "SELECT " columns))
                            target (str root "/copy.parquet")
                            rows   #(vec (ds/rows (file/read-file {:path % :as :dataset})))]
                        (when (is (stream/with-resources
                                   (file/write-into-file {:file-name target
                                                          :format    :parquet
                                                          :input     (file/read-file {:path source :as :batches})})))
                          (is (= (parquet-types source) (parquet-types target)))
                          (is (= (rows source) (rows target)))))))))


(deftest parquet-batches-reject-unsupported-map-writes
  (with-directory [root]
                  (let [path (parquet-source! (str root "/map.parquet")
                                              "SELECT map(['a'], [1]) AS lookup")]
                    (stream/with-resources
                     (let [input (file/read-file {:path path :as :batches})]
                       (is (= {"a" 1} (:lookup (first (stream/rows input)))))
                       (is (thrown-with-msg? Exception
                                             #"Arrow Map values"
                                             (file/write-into-file {:input     input
                                                                    :format    :parquet
                                                                    :file-name (str root "/target.parquet")}))))))))


(deftest parquet-batches-decode-nested-uuids
  (with-directory [root]
                  (let [path (parquet-source! (str root "/nested.parquet")
                                              (str "SELECT {'uid': uid, 'text': uid::VARCHAR, 'active': false} AS info, [uid, NULL] AS ids,"
                                                   " map(['user'], [uid]) AS lookup, [{'uid': uid}] AS users"
                                                   " FROM (SELECT uuid '12345678-1234-1234-1234-123456789abc' AS uid)"))]
                    (doseq [keywordize [false true]]
                      (let [options  {:path path :keywordize keywordize}
                            expected (vec (ds/rows (file/read-file (assoc options :as :dataset))))]
                        (stream/with-resources
                         (is (= expected (vec (stream/rows (file/read-file (assoc options :as :batches))))))))))))


(defn- export-batches! [ctx path target format mode]
  (let [read-action {:name :load :type ::file/read :params {:path path :as :batches :batch-size 64}}
        source      (if (not= :read mode)
                      {:name     :rows
                       :setup    [read-action]
                       :actions  [{:name      :item
                                   :type      :mapper
                                   :selectors {'rows [:state :load]}
                                   :params    {:sequence 'rows}}]
                       :iterator {:next [:true? [:$mapper/has-next-item]]}
                       :return   (cond-> [:state :item :current] (= mode :project) (conj :info))}
                      {:name :rows :actions [read-action]})
        sink        {:name    :save
                     :inputs  [:rows]
                     :actions [{:name      :write
                                :type      ::file/sink
                                :selectors {'rows [:inputs :rows]}
                                :params    {:file-name target :format format :csv-header? true :input 'rows}}]}
        pipeline    (core/compile-pipeline {:name :export :tasks [source sink]})
        run         (core/start ctx pipeline {})]
    (when (is (= :done (:run/status @run)) (str (core/pipe-error run)))
      (case format
        :csv (with-open [in (io/reader target)] (vec (line-seq in)))
        :parquet (parquet-types target)))))


(deftest parquet-handoff-preserves-schema
  (with-directory
   [root]
   (let [ctx (core/context {:data-dir (str root "/store")})]
     (try
       (doseq [mode [:read :identity]
               [description query header last-line n]
               [["late and all-null columns"
                 (str "SELECT i AS id, CASE WHEN i=200 THEN 'late' END AS label,"
                      " NULL::VARCHAR AS blank FROM range(201) t(i)")
                 "id,label,blank" "200,late," 201]
                ["empty relation" "SELECT 1 AS id, 'name' AS label WHERE FALSE"
                 "id,label" "id,label" 0]
                ["source column order" "SELECT 1 a, 2 b, 3 c, 4 d, 5 e, 6 f, 7 g, 8 h, 9 i"
                 "a,b,c,d,e,f,g,h,i" "1,2,3,4,5,6,7,8,9" 1]
                ["nanosecond timestamp" "SELECT timestamp_ns '2024-01-02 12:34:56.123456789' AS ns"
                 "ns" "2024-01-02T12:34:56.123456789" 1]]]
         (testing (str description " via " mode)
           (let [path  (parquet-source! (str root "/source.parquet") query)
                 lines (export-batches! ctx path (str root "/result.csv") :csv mode)]
             (is (= (inc n) (count lines)))
             (is (= header (first lines)))
             (is (= last-line (last lines))))))
       (testing "a binary column can first appear after the inference window"
         (let [path (parquet-source! (str root "/binary.parquet")
                                     (str "SELECT i id, CASE WHEN i=200 THEN blob 'abc' END AS payload"
                                          " FROM range(201) t(i)"))]
           (doseq [mode [:read :identity]]
             (let [target (str root "/binary-" (name mode) ".parquet")]
               (is (= ["BIGINT" "BLOB"] (export-batches! ctx path target :parquet mode)))
               (is (= [97 98 99] (vec (last (:payload (file/read-file {:path target :as :dataset}))))))))))
       (testing "a projection must infer its own columns"
         (let [path (parquet-source! (str root "/project.parquet") "SELECT 1 id, {'x': 42} AS info")]
           (is (= ["x" "42"] (export-batches! ctx path (str root "/project.csv") :csv :project)))))
       (doseq [mode   [:read :identity]
               empty? [true false]]
         (testing (str "typed Parquet via " mode " empty " empty?)
           (let [query  (str "SELECT uuid '12345678-1234-1234-1234-123456789abc' AS uid,"
                             "timestamp_ns '2024-01-02 12:34:56.123456789' AS ns,"
                             "NULL::BIGINT AS missing, 12.30::DECIMAL(10,2) AS amount,"
                             "[1, NULL] AS ids, {'x': 1, 'active': false} AS info,"
                             "TRUE AS yes, FALSE AS no, 0::TINYINT AS tiny"
                             (when empty? " WHERE FALSE"))
                 path   (parquet-source! (str root "/typed.parquet") query)
                 target (str root "/output.parquet")
                 rows   #(vec (ds/rows (file/read-file {:path % :as :dataset})))]
             (is (= (parquet-types path) (export-batches! ctx path target :parquet mode)))
             (is (= (rows path) (rows target))))))
       (finally (core/close ctx))))))


(deftest columnar-writes-validate-decimal-schema
  (with-directory [root]
                  (doseq [format [:arrow :parquet]]
                    (let [path    (str root "/data." (name format))
                          options {:file-name path :format format}
                          values  [12.30M 3.40M]
                          batches (fn [xs] (mapv #(ds/->dataset [{:amount %}]) xs))]
                      (file/write-into-file (assoc options :input (batches values)))
                      (doseq [mismatched [[1.2M 3.45M] [1.2M 999.4M]]]
                        (is (thrown-with-msg? Exception
                                              #"precision and scale"
                                              (file/write-into-file (assoc options :input (batches mismatched))))))
                      (is (= values (vec (:amount (file/read-file {:path path :as :dataset})))))))))


(deftest external-parquet-types
  (with-directory [root]
                  (let [path (str root "/external.parquet")]
                    (with-open [connection (DriverManager/getConnection "jdbc:duckdb:")
                                statement  (.prepareStatement connection
                                                              (str "COPY (SELECT 2.45::DECIMAL(14,2) AS rate, [1,2] AS ids,"
                                                                   " {'x': 3} AS info, blob 'example' AS data,"
                                                                   " map(['a'], [4]) AS lookup, 255::UTINYINT AS small,"
                                                                   " '12345678-1234-1234-1234-123456789abc'::UUID AS uid,"
                                                                   " timestamptz '2024-01-02 05:00:00+02:00' AS zoned)"
                                                                   " TO ? (FORMAT PARQUET)"))]
                      (.setString statement 1 path)
                      (.execute statement))
                    (let [result (file/read-file {:path path :as :dataset})
                          row    (first (ds/rows result))]
                      (is (= {:rate   2.45M
                              :ids    [1 2]
                              :info   {:x 3}
                              :zoned  (Instant/parse "2024-01-02T03:00:00Z")
                              :lookup {"a" 4}
                              :small  255
                              :uid    #uuid "12345678-1234-1234-1234-123456789abc"}
                             (dissoc row :data)))
                      (is (= "example" (String. ^bytes (:data row) "UTF-8")))
                      (stream/with-resources
                       (let [batch-row (first (stream/rows (file/read-file {:path path :as :batches})))]
                         (is (= (dissoc row :data) (dissoc batch-row :data)))
                         (is (= "example" (String. ^bytes (:data batch-row) "UTF-8")))))))))


(deftest listings-and-file-management
  (with-directory [root]
                  (file/mkdir {:path (str root "/sub")})
                  (doseq [[path text] [["a.txt" "hello"] ["b.json" "{}"] ["sub/c.TXT" "longer"]]]
                    (file/write-into-file {:file-name (str root "/" path) :format :text :input text}))
                  (is (= 2 (ds/row-count (file/list-files {:path root}))))
                  (is (= ["a.txt" "c.TXT"] (mapv :file-name (ds/rows (file/list-files {:path root :recursive? true :extensions ["txt"]})))))
                  (is (= ["c.TXT"] (mapv :file-name (ds/rows (file/list-files {:path root :recursive? true :prefix "sub/" :min-size 6 :max-size 6})))))
                  (is (= ["a.txt"] (mapv :file-name (ds/rows (file/list-files {:path root :glob "*.txt" :limit 1})))))
                  (is (= ["a.txt" "b.json"] (mapv :relative-path (ds/rows (file/list-files {:path root :recursive? true :limit 2})))))
                  (is (zero? (ds/row-count (file/list-files {:path root :modified-after "2099-01-01T00:00:00Z"}))))
                  (let [empty-listing (file/list-files {:path root :limit 0})]
                    (is (= file/listing-columns (vec (ds/column-names empty-listing))))
                    (is (= [:string :string :string :int64 :string] (mapv #(-> % meta :datatype) (vals empty-listing)))))
                  (let [source (str root "/a.txt")
                        target (str root "/copy.txt")
                        moved  (str root "/moved.txt")]
                    (is (= :file (:type (file/stat-file {:path source}))))
                    (is (= 5 (:size-bytes (file/stat-file {:path source}))))
                    (is (= "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"
                           (:checksum (file/checksum {:path source}))))
                    (file/copy-file {:path source :destination target})
                    (is (thrown? Exception (file/copy-file {:path source :destination target})))
                    (file/move-file {:path target :destination moved})
                    (is (not (file/exists-file? {:path target})))
                    (is (file/delete-file {:path moved}))
                    (is (false? (file/delete-file {:path moved}))))
                  (is (thrown? Exception (file/copy-file {:path (str root "/sub") :destination (str root "/sub-copy")})))
                  (file/copy-file {:path (str root "/sub") :destination (str root "/sub-copy") :recursive? true})
                  (is (file/exists-file? {:path (str root "/sub-copy/c.TXT")}))
                  (is (thrown? Exception (file/delete-file {:path (str root "/sub-copy")})))
                  (is (file/delete-file {:path (str root "/sub-copy") :recursive? true}))
                  (is (file/exists-file? {:path (:path (file/temp-file {:folder root}))}))
                  (is (= :directory (:type (file/stat-file {:path (:path (file/temp-dir {:folder root}))}))))))


(deftest parent-components-follow-filesystem-semantics
  (with-directory [root]
                  (let [subdir    (str root "/nested/child")
                        candidate (str root "/link/../sample")
                        lexical   (str root "/sample")
                        actual    (str root "/nested/sample")]
                    (file/mkdir {:path subdir})
                    (Files/createSymbolicLink (file/file-path (str root "/link"))
                                              (file/file-path subdir)
                                              (make-array FileAttribute 0))
                    (spit lexical "lexical")
                    (spit actual "actual")
                    (is (= "actual" (file/read-file {:path candidate :format :text})))
                    (is (Files/isSameFile (file/file-path actual)
                                          (file/file-path (:path (file/stat-file {:path candidate})))))
                    (is (file/delete-file {:path candidate}))
                    (is (= "lexical" (slurp lexical)))
                    (is (false? (file/exists-file? {:path actual}))))))


(deftest interrupted-copy-preserves-previous-file
  (with-directory [root]
                  (let [source (str root "/source")
                        target (str root "/target")]
                    (spit source "new")
                    (spit target "previous")
                    (with-redefs-fn {#'file/copy-entry-to-staging!
                                     (fn [_ staging]
                                       (spit (str staging) "partial")
                                       (throw (IOException. "interrupted copy")))}
                      #(is (thrown-with-msg? IOException
                                             #"interrupted copy"
                                             (file/copy-file {:path source :destination target :overwrite? true}))))
                    (is (= "previous" (slurp target)))
                    (is (= ["source" "target"] (mapv :file-name (ds/rows (file/list-files {:path root})))))
                    (file/copy-file {:path source :destination target :overwrite? true})
                    (is (= "new" (slurp target))))))


(deftest recursive-copy-rejects-invalid-entries-before-publication
  (doseq [kind [:symlink :fifo]]
    (testing (name kind)
      (with-directory [root]
                      (let [source  (str root "/source")
                            target  (str root "/target")
                            invalid (str source "/nested/invalid")
                            options {:path source :recursive? true}]
                        (file/mkdir {:path (str source "/nested")})
                        (file/mkdir {:path target})
                        (spit (str source "/data") "incoming")
                        (spit (str target "/data") "original")
                        (case kind
                          :symlink (Files/createSymbolicLink (file/file-path invalid)
                                                             (file/file-path (str source "/data"))
                                                             (make-array FileAttribute 0))
                          :fifo (let [{:keys [exit err]} (shell/sh "mkfifo" invalid)]
                                  (is (zero? exit) err)))
                        (is (thrown-with-msg? Exception
                                              #"symbolic link or special file"
                                              (file/copy-file (assoc options
                                                                :destination target
                                                                :overwrite? true))))
                        (is (= ["data"] (vec (.list (io/file target)))))
                        (is (= "original" (slurp (str target "/data"))))
                        (is (thrown-with-msg? Exception
                                              #"symbolic link or special file"
                                              (file/copy-file (assoc options :destination (str root "/absent/target")))))
                        (is (= #{"source" "target"} (set (.list (io/file root))))))))))


(deftest recursive-copy-walks-source-once-and-preserves-overwrite-rules
  (with-directory [root]
                  (let [source          (str root "/source")
                        target          (str root "/parent/target")
                        options         {:path source :destination target :recursive? true}
                        walks           (atom 0)
                        walk-tree!      @#'file/walk-tree!
                        atomic-replace! @#'file/atomic-replace!]
                    (file/mkdir {:path (str source "/empty")})
                    (spit (str source "/data") "original")
                    (with-redefs-fn {#'file/walk-tree!      (fn [path depth visitors]
                                                              (when (= source (str path)) (swap! walks inc))
                                                              (walk-tree! path depth visitors))
                                     #'file/atomic-replace! (fn [from to]
                                                              (if (= target (str to))
                                                                (throw (AtomicMoveNotSupportedException. (str from) (str to) "no directory rename"))
                                                                (atomic-replace! from to)))}
                      (fn []
                        (is (= target (:path (file/copy-file options))))
                        (is (= 1 @walks))
                        (is (Files/isDirectory (file/file-path (str target "/empty")) (make-array LinkOption 0)))
                        (spit (str target "/retained") "keep")
                        (spit (str source "/data") "new")
                        (is (thrown-with-msg? Exception #"Destination already exists" (file/copy-file options)))
                        (is (= "original" (slurp (str target "/data"))))
                        (is (= target (:path (file/copy-file (assoc options :overwrite? true)))))
                        (is (= 2 @walks))
                        (is (= "new" (slurp (str target "/data"))))
                        (is (= "keep" (slurp (str target "/retained")))))))))


(deftest recursive-copy-preserves-a-concurrently-created-destination
  (with-directory [root]
                  (let [source      (str root "/source")
                        target      (str root "/target")
                        stage-tree! @#'file/stage-tree!]
                    (file/mkdir {:path source})
                    (spit (str source "/incoming") "new")
                    (with-redefs-fn {#'file/stage-tree! (fn [from staging]
                                                          (stage-tree! from staging)
                                                          (file/mkdir {:path target})
                                                          (spit (str target "/retained") "keep"))}
                      #(is (thrown? FileAlreadyExistsException
                                    (file/copy-file {:path source :destination target :recursive? true}))))
                    (is (= ["retained"] (vec (.list (io/file target)))))
                    (is (= "keep" (slurp (str target "/retained"))))
                    (is (= #{"source" "target"} (set (.list (io/file root))))))))


(deftest recursive-copy-can-merge-under-a-read-only-parent
  (with-directory [root]
                  (let [source (str root "/source")
                        parent (file/file-path (str root "/parent"))
                        target (str parent "/target")]
                    (file/mkdir {:path source})
                    (file/mkdir {:path target})
                    (spit (str source "/data") "incoming")
                    (spit (str target "/data") "original")
                    (let [permissions (Files/getPosixFilePermissions parent (make-array LinkOption 0))]
                      (try
                        (Files/setPosixFilePermissions parent (PosixFilePermissions/fromString "r-x------"))
                        (file/copy-file {:path source :destination target :recursive? true :overwrite? true})
                        (is (= "incoming" (slurp (str target "/data"))))
                        (finally
                         (Files/setPosixFilePermissions parent permissions)))))))


(deftest recursive-copy-rejects-a-destination-ancestor
  (with-directory [root]
                  (let [source (str root "/export")
                        child  (str source "/export")]
                    (file/mkdir {:path child})
                    (spit (str source "/data.csv") "original")
                    (spit (str child "/data.csv") "nested")
                    (is (thrown-with-msg? Exception
                                          #"must not overlap"
                                          (file/copy-file {:path source :destination root :recursive? true :overwrite? true})))
                    (is (= "original" (slurp (str source "/data.csv"))))
                    (is (= "nested" (slurp (str child "/data.csv"))))
                    (is (not (file/exists-file? {:path (str root "/data.csv")}))))))


(deftest moves-preserve-a-concurrently-created-destination
  (with-directory [root]
                  (let [source         (str root "/source")
                        target         (str root "/target")
                        transfer-paths @#'file/transfer-paths
                        options        {:path source :destination target}]
                    (spit source "source")
                    (with-redefs-fn {#'file/transfer-paths (fn [params]
                                                             (let [paths (transfer-paths params)]
                                                               (spit target "concurrent writer")
                                                               paths))}
                      #(is (thrown? FileAlreadyExistsException (file/move-file options))))
                    (is (= "concurrent writer" (slurp target)))
                    (is (= "source" (slurp source))))))


(deftest cross-filesystem-move-publishes-only-after-copy-completes
  (with-directory [root]
                  (let [source          (str root "/source")
                        target          (str root "/target")
                        atomic-replace! @#'file/atomic-replace!
                        modified-at     (FileTime/fromMillis 1000000000)
                        options         {:path source :destination target :overwrite? true}]
                    (spit source "new")
                    (spit target "previous")
                    (Files/setLastModifiedTime (file/file-path source) modified-at)
                    (with-redefs-fn {#'file/atomic-replace! (fn [from to]
                                                              (if (= source (str from))
                                                                (throw (AtomicMoveNotSupportedException. (str from) (str to) "cross-filesystem move"))
                                                                (atomic-replace! from to)))}
                      (fn []
                        (with-redefs-fn {#'file/copy-path-to-staging! (fn [_ staging _]
                                                                        (spit (str staging) "partial")
                                                                        (throw (IOException. "interrupted move")))}
                          #(is (thrown-with-msg? IOException #"interrupted move" (file/move-file options))))
                        (is (= "new" (slurp source)))
                        (is (= "previous" (slurp target)))
                        (is (= ["source" "target"] (mapv :file-name (ds/rows (file/list-files {:path root})))))
                        (is (= target (:path (file/move-file options))))
                        (is (= "new" (slurp target)))
                        (is (= modified-at (Files/getLastModifiedTime (file/file-path target) (make-array LinkOption 0))))
                        (is (not (file/exists-file? {:path source}))))))))


(deftest cross-filesystem-directory-move-cleans-up-after-failed-copy
  (with-directory [root]
                  (let [source          (str root "/source")
                        source-path     (file/file-path source)
                        target          (str root "/target")
                        mode            (PosixFilePermissions/fromString "rwxr-x--x")
                        modified-at     (FileTime/fromMillis 1000000000)
                        atomic-replace! @#'file/atomic-replace!
                        options         {:path source :destination target :recursive? true}]
                    (file/mkdir {:path source})
                    (spit (str source "/entry") "data")
                    (Files/setPosixFilePermissions source-path mode)
                    (Files/setLastModifiedTime source-path modified-at)
                    (with-redefs-fn {#'file/atomic-replace! (fn [from to]
                                                              (if (= source (str from))
                                                                (throw (AtomicMoveNotSupportedException. (str from) (str to) "cross-filesystem move"))
                                                                (atomic-replace! from to)))}
                      (fn []
                        (with-redefs-fn {#'file/copy-entry-to-staging! (fn [_ _] (throw (IOException. "interrupted copy")))}
                          #(is (thrown-with-msg? IOException #"interrupted copy" (file/move-file options))))
                        (is (= ["source"] (vec (.list (io/file root)))))
                        (is (= "data" (slurp (str source "/entry"))))
                        (is (= target (:path (file/move-file options))))
                        (is (= ["target"] (vec (.list (io/file root)))))
                        (is (= mode (Files/getPosixFilePermissions (file/file-path target) file/no-links)))
                        (is (= modified-at (Files/getLastModifiedTime (file/file-path target) file/no-links)))
                        (is (= "data" (slurp (str target "/entry")))))))))


(deftest directory-move-claims-the-destination
  (with-directory [root]
                  (let [source  (str root "/source")
                        target  (str root "/target")
                        options {:path source :destination target :recursive? true}]
                    (file/mkdir {:path source})
                    (spit (str source "/entry") "data")
                    (is (= target (:path (file/move-file options))))
                    (is (= "data" (slurp (str target "/entry"))))
                    (is (not (file/exists-file? {:path source})))))
  (with-directory [root]
                  (let [source (str root "/source")
                        target (str root "/target")]
                    (file/mkdir {:path source})
                    (with-redefs-fn {#'file/atomic-replace! (fn [_ reserved]
                                                              (Files/delete reserved)
                                                              (spit (str reserved) "concurrent writer")
                                                              (throw (IOException. "interrupted move")))}
                      #(is (thrown-with-msg? IOException
                                             #"interrupted move"
                                             (file/move-file {:path source :destination target :recursive? true}))))
                    (is (= "concurrent writer" (slurp target)))
                    (is (= :directory (:type (file/stat-file {:path source})))))))


(deftest invalid-gzip-header-closes-the-source
  (let [closed? (atom false)
        input   (proxy [ByteArrayInputStream] [(byte-array [0 0])]
                  (close [] (reset! closed? true)))]
    (with-redefs [io/input-stream (constantly input)]
      (is (thrown? IOException (file/gunzip-file {:path "invalid.gz" :destination "unused"}))))
    (is @closed?)))


(deftest listings-never-follow-directory-links
  (with-directory [root]
                  (with-directory [outside]
                                  (spit (str outside "/secret.txt") "outside")
                                  (Files/createSymbolicLink (file/file-path (str root "/link")) (file/file-path outside) (make-array FileAttribute 0))
                                  (is (zero? (ds/row-count (file/list-files {:path root :recursive? true}))))
                                  (is (= :symlink (:type (file/stat-file {:path (str root "/link")})))))))


(defn make-zip [path entries]
  (with-open [output (ZipOutputStream. (io/output-stream path))]
    (doseq [[name text] entries]
      (.putNextEntry output (ZipEntry. name))
      (.write output (.getBytes ^String text "UTF-8"))
      (.closeEntry output))))


(deftest zip-directory-is-validated-before-extraction
  (with-directory [root]
                  (let [archive     (str root "/entries.zip")
                        destination (str root "/out")]
                    (make-zip archive [["one.txt" ""] ["two.txt" ""]])
                    (is (thrown-with-msg? Exception
                                          #":max-entries"
                                          (file/unzip-file {:path archive :destination destination :max-entries 1})))
                    (is (false? (file/exists-file? {:path destination})))
                    (with-open [zip (RandomAccessFile. archive "rw")]
                      (.setLength zip (- (.length zip) 22)))
                    (is (thrown-with-msg? ZipException
                                          #"Malformed ZIP central directory"
                                          (file/unzip-file {:path archive :destination destination})))
                    (is (false? (file/exists-file? {:path destination}))))))


(deftest zip64-directory-within-limits
  (with-directory [root]
                  (let [archive     (str root "/zip64.zip")
                        destination (str root "/out")]
                    (with-open [output (ZipArchiveOutputStream. (io/file archive))]
                      (.setUseZip64 output Zip64Mode/Always)
                      (.putArchiveEntry output (ZipArchiveEntry. "entry.txt"))
                      (.write output (.getBytes "value" "UTF-8"))
                      (.closeArchiveEntry output))
                    (file/unzip-file {:path archive :destination destination :max-entries 1 :max-bytes 5})
                    (is (= "value" (slurp (str destination "/entry.txt")))))))


(deftest archive-directory-entries-have-no-payload
  (with-directory [root]
                  (let [path        (str root "/directory.zip")
                        destination (str root "/out")]
                    (make-zip path [["dir/" "unexpected payload"]])
                    (is (thrown-with-msg? Exception
                                          #"directory entry contains data"
                                          (file/unzip-file {:path path :destination destination :max-bytes 0})))
                    (is (false? (file/exists-file? {:path (str destination "/dir")}))))))


(deftest archives-round-trip-and-enforce-boundaries
  (with-directory [root]
                  (let [source      (str root "/source")
                        archive     (str root "/files.zip")
                        destination (str root "/unpacked")]
                    (file/mkdir {:path (str source "/nested")})
                    (spit (str source "/nested/hello.txt") "hello")
                    (file/zip-file {:path source :destination archive})
                    (file/unzip-file {:path archive :destination destination})
                    (is (= "hello" (slurp (str destination "/nested/hello.txt"))))
                    (is (thrown? Exception (file/unzip-file {:path archive :destination destination})))
                    (is (thrown-with-msg? Exception
                                          #"max-bytes"
                                          (file/unzip-file {:path archive :destination (str root "/limited") :max-bytes 2})))
                    (is (thrown-with-msg? Exception
                                          #"max-entries"
                                          (file/unzip-file {:path archive :destination (str root "/limited-entries") :max-entries 1})))
                    (file/gzip-file {:path (str source "/nested/hello.txt") :destination (str root "/hello.gz")})
                    (file/gunzip-file {:path (str root "/hello.gz") :destination (str root "/hello.txt")})
                    (is (= "hello" (slurp (str root "/hello.txt"))))
                    (is (thrown? Exception (file/gunzip-file {:path (str root "/hello.gz") :destination (str root "/too-large") :max-bytes 1}))))
                  (doseq [entry ["../escaped" "/absolute" "nested/../../escaped" "C:\\escaped"]]
                    (make-zip (str root "/bad.zip") [[entry "bad"]])
                    (is (thrown-with-msg? Exception
                                          #"Unsafe archive"
                                          (file/unzip-file {:path (str root "/bad.zip") :destination (str root "/extract")}))))
                  (with-directory [outside]
                                  (file/mkdir {:path (str root "/links")})
                                  (Files/createSymbolicLink (file/file-path (str root "/links/nested")) (file/file-path outside) (make-array FileAttribute 0))
                                  (make-zip (str root "/link.zip") [["nested/escaped" "bad"]])
                                  (is (thrown-with-msg? Exception
                                                        #"symbolic link"
                                                        (file/unzip-file {:path (str root "/link.zip") :destination (str root "/links")})))
                                  (is (not (file/exists-file? {:path (str outside "/escaped")}))))))


(deftest inspect-image-bounds-decode-and-preserves-original-bytes
  (doseq [format ["png" "jpeg"]]
    (let [buffer  (java.io.ByteArrayOutputStream.)
          _ (javax.imageio.ImageIO/write (java.awt.image.BufferedImage. 5 3 java.awt.image.BufferedImage/TYPE_INT_RGB)
                                         format
                                         buffer)
          bytes   (.toByteArray buffer)
          closed? (atom false)
          input   (proxy [ByteArrayInputStream] [bytes] (close [] (reset! closed? true)))
          image   (file/inspect-image {:input input :base64? true})]
      (is @closed?)
      (is (= [5 3 format] [(:width image) (:height image) (name (:format image))]))
      (is (java.util.Arrays/equals bytes (file/decode-base64 {:input (:base64 image)})))
      (is (thrown-with-msg? Exception #"max-pixels" (file/inspect-image {:input bytes :max-pixels 14})))
      (is (thrown-with-msg? Exception #"max-bytes" (file/inspect-image {:input bytes :max-bytes 2})))))
  (is (thrown? Exception (file/inspect-image {:input (byte-array [1 2 3])}))))
