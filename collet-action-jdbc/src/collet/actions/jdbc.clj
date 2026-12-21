(ns collet.actions.jdbc
  (:require
   [charred.api :as charred]
   [clojure.java.io :as io]
   [collet.action :as action]
   [collet.arrow :as arrow]
   [collet.utils :as utils]
   [honey.sql :as sql]
   [next.jdbc :as jdbc]
   [next.jdbc.connection :as connection]
   [next.jdbc.date-time :as date-time]
   [next.jdbc.result-set :as rs]
   [tech.v3.dataset :as ds])
  (:import
   [clojure.lang ILookup]
   [java.io Closeable File Writer]
   [java.util Arrays Locale]
   [java.sql Array Clob Connection ResultSet ResultSetMetaData SQLFeatureNotSupportedException Time Types]
   [java.time Duration LocalDate LocalDateTime LocalTime]))


;; next.jdbc.types namespace exports the following functions to convert Clojure types to SQL types:
;; as-bit as-tinyint as-smallint as-integer as-bigint as-float as-real as-double
;; as-numeric as-decimal as-char as-varchar as-longvarchar as-date as-time as-timestamp
;; as-binary as-varbinary as-longvarbinary as-null as-other as-java-object as-distinct
;; as-struct as-array as-blob as-clob as-ref as-datalink as-boolean as-rowid as-nchar
;; as-nvarchar as-longnvarchar as-nclob as-sqlxml as-ref-cursor as-time-with-timezone
;; as-timestamp-with-timezone


;; convert SQL dates and timestamps to local time automatically
(date-time/read-as-local)


(extend-protocol rs/ReadableColumn
 Time
 (read-column-by-label [^Time v _]
   (.toLocalTime v))
 (read-column-by-index [^Time v _2 _3]
   (.toLocalTime v)))


(extend-protocol rs/ReadableColumn
 Array
 (read-column-by-label [^Array v _]
   (vec (.getArray v)))
 (read-column-by-index [^Array v _ _]
   (vec (.getArray v))))


(extend-protocol rs/ReadableColumn
 Clob
 (read-column-by-label [^Clob v _]
   (rs/clob->string v))
 (read-column-by-index [^Clob v _2 _3]
   (rs/clob->string v)))


(defn append-row-to-file
  "Append a row to a file as a JSON string."
  [^Writer writer row]
  (let [row-json ^String (charred/write-json-str row)]
    (.write writer row-json)
    (.write writer "\n")))


(defn ->rows-seq
  "Convert a sequence of JSON strings to a lazy sequence of maps.
   The cleanup function is called when the sequence is exhausted."
  [xs mapper cleanup]
  (lazy-seq
   (let [row (first xs)]
     (if row
       (cons (-> row (charred/read-json :key-fn keyword) (mapper))
             (->rows-seq (rest xs) mapper cleanup))
       (do (cleanup) nil)))))


(defn convert-values
  "Convert the values in a row to the appropriate types."
  [types row]
  (reduce-kv
   (fn [acc k v]
     (let [k-type (get types k)
           value  (condp = k-type
                    Types/DATE (LocalDate/parse v)
                    Types/TIME (LocalTime/parse v)
                    Types/TIME_WITH_TIMEZONE (LocalTime/parse v)
                    Types/TIMESTAMP (LocalDateTime/parse v)
                    Types/TIMESTAMP_WITH_TIMEZONE (LocalDateTime/parse v)
                    ;; Add Duration support
                    Types/OTHER (if (and (string? v) (.startsWith ^String v "P"))
                                  (try (Duration/parse v)
                                       (catch Exception _ v))
                                  v)
                    v)]
       (assoc acc k value)))
   {}
   row))


(defn get-columns-types
  "Returns a map of column names and their SQL types."
  [^ResultSet row prefix-table?]
  (let [^ResultSetMetaData md (rs/metadata row)]
    (->> (for [i    (range 1 (inc (.getColumnCount md)))
               :let [maybe-table-name (try (.getTableName md i)
                                           (catch SQLFeatureNotSupportedException _ nil))
                     table-name       (when (some? maybe-table-name)
                                        (.toLowerCase ^String maybe-table-name Locale/US))
                     column-name      (-> (.getColumnLabel md i) (.toLowerCase Locale/US))
                     full-name        (if (or (not prefix-table?) (nil? table-name))
                                        (keyword column-name)
                                        (keyword table-name column-name))
                     column-type      (.getColumnType md i)]]
           [full-name column-type])
         (into {}))))


(defn prep-connection
  "Prepare a connection for use in a query."
  [connection]
  (let [conn (cond (string? connection)
                   (jdbc/get-datasource {:jdbcUrl connection})

                   (map? connection)
                   (let [{:keys [user password auto-commit]
                          :or   {auto-commit false}} connection]
                     (-> {:jdbcUrl     (connection/jdbc-url connection)
                          :auto-commit auto-commit}
                         (utils/assoc-some :user user
                                           :password password)
                         (jdbc/get-datasource)))

                   :else connection)]
    (jdbc/get-connection conn)))


(defn record->map
  [^ResultSet record]
  (let [row-keys (rs/column-names record)]
    (select-keys record row-keys)))


(defprotocol PRecordHandler
  (append [this record])
  (flush-batch [this batch]))


(deftype BatchResult
  [^Object/1 batch
   ^boolean prefix-table?
   ^:unsynchronized-mutable ^long size
   ^:unsynchronized-mutable arrow?
   ^:unsynchronized-mutable arrow-columns
   ^:unsynchronized-mutable writer
   ^:unsynchronized-mutable ^File file
   ^:unsynchronized-mutable column-types]

  PRecordHandler
  (append [this record]
    (when (nil? column-types)
      (set! column-types (get-columns-types record prefix-table?)))
    (aset batch size (record->map record))
    (set! size (inc size))
    ;; flush the batch if it's full
    (when (= (alength batch) size)
      (flush-batch this batch)))

  (flush-batch [this batch-out]
    ;; check if convertable to arrow
    (when (nil? arrow?) ;; we completed the first batch
      (if-let [batch-arrow-columns (arrow/get-columns batch-out)]
        ;; arrow pathway
        (do (set! arrow? true)
            (set! arrow-columns batch-arrow-columns)
            (set! file
                  (doto (File/createTempFile "jdbc-query-data" ".arrow")
                    (.deleteOnExit)))
            (set! writer (collet.arrow/make-writer file arrow-columns)))
        ;; json pathway
        (do (set! arrow? false)
            (set! file
                  (doto (File/createTempFile "jdbc-query-data" ".json")
                    (.deleteOnExit)))
            (set! writer (io/writer file :append true)))))
    ;; write to file (arrow or json) based on the previous check
    (if arrow?
      (collet.arrow/write writer batch-out)
      (doseq [record batch-out]
        (append-row-to-file writer record)))
    ;; clear the batch
    (set! size 0)
    (^[Object/1 Object] Arrays/fill batch nil))

  Closeable
  (close [this]
    (when (some? writer)
      (flush-batch this (take size batch))
      (.close ^Closeable writer)))

  ILookup
  (valAt [this k]
    (.valAt this k nil))

  (valAt [this k not-found]
    (case k
      :batch batch
      :size size
      :arrow? arrow?
      :arrow-columns arrow-columns
      :file file
      :column-types column-types
      not-found)))


(defn ->batch-result
  ^BatchResult [batch-size prefix-table?]
  (->BatchResult
   (object-array batch-size)
   prefix-table?
   0
   nil
   nil
   nil
   nil
   nil))


(def query-params-spec
  [:map
   [:connection
    [:or :string
     [:map
      [:dbtype {:optional true} :string]
      [:host {:optional true} :string]
      [:port {:optional true} :int]
      [:dbname {:optional true} :string]
      [:jdbc-url {:optional true} :string]
      [:user {:optional true} :string]
      [:password {:optional true} :string]
      [:auto-commit {:optional true :default false} :boolean]]]]
   [:query [:or map? [:cat :string [:* :any]]]]
   [:options {:optional true} map?]
   [:prefix-table? {:optional true} :boolean]
   [:preserve-types? {:optional true} :boolean]
   [:fetch-size {:optional true} :int]
   [:timeout {:optional true} :int]
   [:concurrency {:optional true} :keyword]
   [:result-type {:optional true} :keyword]
   [:cursors {:optional true} :keyword]])


(defn make-query
  "Execute a query and write the results to a temporary file.
   Return a lazy sequence of maps representing the rows in the result set.
   The query can be a HoneySQL query or a plain SQL string (wrapped in the vector)."
  {:malli/schema [:=> [:cat query-params-spec]
                  [:sequential :any]]}
  [{:keys [connection query options prefix-table? preserve-types?
           timeout concurrency result-type cursors fetch-size]
    :or   {options         {}
           prefix-table?   true
           preserve-types? false
           fetch-size      5000
           concurrency     :read-only
           cursors         :close
           result-type     :forward-only}}]
  (let [batch (->batch-result fetch-size prefix-table?)]
    (with-open [conn ^Connection (prep-connection connection)]
      (let [query-string (if (map? query)
                           (sql/format query options)
                           query)
            options      (utils/assoc-some
                          {:concurrency concurrency
                           :result-type result-type
                           :cursors     cursors
                           :fetch-size  fetch-size
                           :builder-fn  (if (not prefix-table?)
                                          rs/as-unqualified-lower-maps
                                          rs/as-lower-maps)}
                          :timeout timeout)]
        (->> (jdbc/plan conn query-string options)
             (run! #(append batch %)))))

    ;; cleanup batch resources
    (.close batch)

    (cond
      ;; no files were written, return the result set as a sequence of maps
      (nil? (:file batch))
      (let [records (take (:size batch) (:batch batch))]
        (if-let [columns (arrow/get-columns records)]
          (with-meta records {:arrow-columns columns})
          ;; Dynamic JSON values remain on the action's existing fallback path.
          (with-meta records {:collet.arrow/skip-conversion? true})))

      (:arrow? batch)
      (collet.arrow/read-dataset (:file batch) (:arrow-columns batch))

      :otherwise
      (let [reader         (io/reader (:file batch))
            lines          (line-seq reader)
            row-mapping-fn (if preserve-types?
                             (partial convert-values (:column-types batch))
                             identity)
            cleanup-fn     #(do (.close reader)
                                (.delete ^File (:file batch)))]
        ;; Do not reinterpret a deliberate JDBC JSON fallback as a core schema error.
        (with-meta
          (->rows-seq lines row-mapping-fn cleanup-fn)
          {:collet.arrow/skip-conversion? true})))))


(action/defaction query
  "Read SQL rows"
  {::action/catalogue {:params-schema
                       [:map
                        [:connection
                         [:or
                          :string
                          [:map
                           [:dbtype {:optional true} :string]
                           [:host {:optional true} :string]
                           [:port {:optional true} :int]
                           [:dbname {:optional true} :string]
                           [:jdbc-url {:optional true} :string]
                           [:user {:optional true} :string]
                           [:password {:optional true} :string]
                           [:auto-commit {:optional true} :boolean]]]]
                        [:query [:or :map [:vector :any]]]
                        [:options {:optional true} :map]
                        [:prefix-table? {:optional true} :boolean]
                        [:timeout {:optional true} :int]
                        [:fetch-size {:optional true} :int]
                        [:preserve-types? {:optional true} :boolean]
                        [:concurrency {:optional true} :keyword]
                        [:result-type {:optional true} :keyword]
                        [:cursors {:optional true} :keyword]]
                       :effects "database access; SQL may write"
                       :notes
                       "Queries and statements execute real SQL. Returning a bounded sample does not bound database work."
                       :example
                       {:name      :query
                        :selectors {db [:config :database]}
                        :params    {:connection db :query ["SELECT * FROM orders LIMIT 20"]}}}}
  [params]
  (make-query params))


(defn expand-datasets
  [query-map]
  (into {}
        (map (fn [[key value]]
               (let [value' (cond
                              (ds/dataset? value) (ds/rows value)
                              (utils/ds-seq? value) (mapcat ds/rows value)
                              (map? value) (expand-datasets value)
                              :otherwise value)]
                 [key value'])))
        query-map))


(def execute-params-spec
  [:map
   [:connection
    [:or :string
     [:map
      [:dbtype {:optional true} :string]
      [:host {:optional true} :string]
      [:port {:optional true} :int]
      [:dbname {:optional true} :string]
      [:jdbc-url {:optional true} :string]
      [:user {:optional true} :string]
      [:password {:optional true} :string]
      [:auto-commit {:optional true :default false} :boolean]]]]
   [:statement [:or map? [:cat :string [:* :any]]]]
   [:options {:optional true} map?]
   [:prefix-table? {:optional true} :boolean]
   [:timeout {:optional true} :int]])


(defn execute-statement
  "Execute a query and return the result set as a sequence of maps."
  {:malli/schema [:=> [:cat execute-params-spec]
                  [:sequential :any]]}
  [{:keys [connection statement options prefix-table? timeout]
    :or   {options       {}
           prefix-table? true}}]
  (with-open [conn ^Connection (prep-connection connection)]
    (let [query-string (if (map? statement)
                         (-> (expand-datasets statement)
                             (sql/format options))
                         statement)
          options      (utils/assoc-some
                        {:builder-fn (if (not prefix-table?)
                                       rs/as-unqualified-lower-maps
                                       rs/as-lower-maps)}
                        :timeout timeout)]
      (jdbc/execute! conn query-string options))))


(action/defaction execute
  "Execute a SQL statement or HoneySQL map"
  {::action/catalogue {:params-schema
                       [:map
                        [:connection
                         [:or
                          :string
                          [:map
                           [:dbtype {:optional true} :string]
                           [:host {:optional true} :string]
                           [:port {:optional true} :int]
                           [:dbname {:optional true} :string]
                           [:jdbc-url {:optional true} :string]
                           [:user {:optional true} :string]
                           [:password {:optional true} :string]
                           [:auto-commit {:optional true} :boolean]]]]
                        [:statement [:or :map [:vector :any]]]
                        [:options {:optional true} :map]
                        [:prefix-table? {:optional true} :boolean]
                        [:timeout {:optional true} :int]]
                       :effects "database access; SQL may write"
                       :notes
                       "Queries and statements execute real SQL. Returning a bounded sample does not bound database work."
                       :example
                       {:name :execute
                        :selectors {db [:config :database]}
                        :params
                        {:connection db
                         :statement
                         ["INSERT INTO totals(day, currency, total) VALUES (?, ?, ?)" "2026-01-01" "EUR" 10]}}}}
  [params]
  (execute-statement params))
