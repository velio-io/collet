(ns collet.actions.jdbc
  (:require
   [charred.api :as charred]
   [clojure.java.io :as io]
   [collet.action :as action]
   [collet.arrow :as arrow]
   [collet.stream :as stream]
   [collet.utils :as utils]
   [honey.sql :as sql]
   [next.jdbc :as jdbc]
   [next.jdbc.connection :as connection]
   [next.jdbc.date-time :as date-time]
   [next.jdbc.result-set :as rs]
   [tech.v3.dataset :as ds])
  (:import
   [charred JSONWriter]
   [java.util Locale]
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
  "Append one JSON line through the spill's buffered encoder."
  [^JSONWriter writer row]
  (.writeObject writer row)
  (.write (.-w writer) "\n"))


(defn ->rows-seq
  "Decode JSON lines lazily. The optional cleanup runs on exhaustion, error or close."
  ([xs mapper]
   (map #(mapper (charred/read-json % :key-fn keyword)) xs))
  ([xs mapper cleanup]
   (stream/managed-seq #(->rows-seq xs mapper) {} cleanup)))


(defn convert-values
  "Convert the values in a row to the appropriate types."
  [types row]
  (reduce-kv
   (fn [acc k v]
     (let [k-type (when (some? v) (get types k))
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


(defn- open-query-spill [batch]
  (if-let [columns (arrow/get-columns batch)]
    (arrow/open-spill! "jdbc-query-data" columns true)
    (stream/open-spill! "jdbc-query-data"
                        ".json"
                        (charred/json-writer-fn {})
                        (fn [writer rows] (run! #(append-row-to-file writer %) rows)))))


(defn- json-rows [file column-types dispose]
  (let [mapper (if column-types (partial convert-values column-types) identity)]
    (stream/managed-seq
     (fn []
       (stream/open-resources
        (fn [own! close!]
          (let [reader (own! (io/reader file))]
            (with-meta (->rows-seq (line-seq reader) mapper) {:collet/close close!})))))
     {:collet.arrow/skip-conversion? true}
     dispose)))


(defn- query-result [{:keys [file schema] :as result} column-types]
  (if file
    (let [dispose #(stream/delete-file! file)]
      (if schema
        (arrow/read-dataset file schema dispose)
        (json-rows file column-types dispose)))
    (with-meta (lazy-seq (seq result))
               (if-let [columns (arrow/get-columns result)]
                 (stream/declared-meta columns)
                 {:collet.arrow/skip-conversion? true}))))


(defn- collect-query [connection query opts preserve-types? prefix-table?]
  (let [column-types (volatile! nil)
        fetch-size   (:fetch-size opts)
        limits       {:first-limit fetch-size :batch-limit (min fetch-size stream/row-limit) :eager? true}
        read-rows    (fn [conn append init]
                       (reduce (fn [rows record]
                                 (when (.isInterrupted (Thread/currentThread))
                                   (throw (InterruptedException. "JDBC query interrupted.")))
                                 (when (and preserve-types? (nil? @column-types))
                                   (vreset! column-types (get-columns-types record prefix-table?)))
                                 (append rows (stream/detach-row (record->map record))))
                               init
                               (jdbc/plan conn query opts)))
        consume      (fn [emit!]
                       (stream/call-with-close
                        (prep-connection connection)
                        #(stream/buffered-rows! emit! limits (partial read-rows %))))]
    (query-result (stream/collect! open-query-spill consume) @column-types)))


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
   [:fetch-size {:optional true} [:int {:min 1}]]
   [:timeout {:optional true} :int]
   [:concurrency {:optional true} :keyword]
   [:result-type {:optional true} :keyword]
   [:cursors {:optional true} :keyword]])


(defn make-query
  "Collect a query in memory, spilling to Arrow batches or lazy JSON rows.
   Close file-backed results after use outside a task resource scope.
   The query can be a HoneySQL query or a plain SQL string (wrapped in the vector)."
  ;; Checking every element would consume a lazy file-backed result.
  {:malli/schema [:=> [:cat query-params-spec] sequential?]}
  [{:keys [connection query options prefix-table? preserve-types?
           timeout concurrency result-type cursors fetch-size]
    :or   {options         {}
           prefix-table?   true
           preserve-types? false
           fetch-size      5000
           concurrency     :read-only
           cursors         :close
           result-type     :forward-only}}]
  (when-not (pos-int? fetch-size)
    (throw (ex-info "JDBC fetch size must be positive." {:fetch-size fetch-size})))
  (let [sql-params (if (map? query) (sql/format query options) query)
        opts       (utils/assoc-some
                    {:concurrency concurrency
                     :result-type result-type
                     :cursors     cursors
                     :fetch-size  fetch-size
                     :builder-fn  (if prefix-table? rs/as-lower-maps rs/as-unqualified-lower-maps)}
                    :timeout timeout)]
    (collect-query connection sql-params opts preserve-types? prefix-table?)))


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
                        [:fetch-size {:optional true} [:int {:min 1}]]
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
  "Expand HoneySQL map values lazily. Consume the rows in a resource
  scope when formatting may stop before exhausting a reader."
  [query-map]
  (update-vals query-map
               (fn [value]
                 (let [value (stream/writer-input value)]
                   (cond
                     (ds/dataset? value) (ds/rows value)
                     (utils/ds-seq? value) (stream/rows (stream/open-cursor value))
                     (map? value) (expand-datasets value)
                     :else value)))))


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
                         (stream/with-resources
                          (sql/format (expand-datasets statement) options))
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
