(ns collet.actions.jdbc-test
  (:require
   [charred.api :as charred]
   [clj-test-containers.core :as tc]
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [collet.actions.jdbc :as sut]
   [collet.arrow :as arrow]
   [collet.core :as collet]
   [collet.deps :as collet.deps]
   [collet.stream :as stream]
   [collet.test-containers :as containers]
   [collet.test-fixtures :as tf]
   [collet.utils :as utils]
   [honey.sql :as sql]
   [next.jdbc :as jdbc]
   [tech.v3.dataset :as ds])
  (:import
   [clojure.lang LazySeq]
   [java.io Closeable File]
   [java.sql Connection Types]
   [java.time LocalDate LocalDateTime LocalTime Duration]))


(use-fixtures :once (tf/instrument! 'collet.actions.jdbc))


(deftest expand-datasets-keeps-the-classifying-traversal
  (doseq [items [[{:id 2} {:id 1}]
                 [(ds/->dataset []) (ds/->dataset {:id [2 1]})]
                 []]]
    (let [opens    (atom 0)
          expanded (sut/expand-datasets {:nested {:values (tf/counted-input opens items)}})]
      (is (= (if (seq items) [{:id 2} {:id 1}] []) (vec (seq (get-in expanded [:nested :values])))))
      (is (= 1 @opens))))
  (let [events (atom [])
        input  (stream/view (tf/tracked-reader events [(ds/->dataset {:id [2 1]})]) {})
        values (:values (sut/expand-datasets {:values input}))]
    (is (empty? @events))
    (is (= [{:id 2} {:id 1}] (vec values) (vec values)))
    (is (= [:open :read :close] @events))))


(deftest jdbc-execution-scopes-readers-to-formatting
  (doseq [fail? [false true]]
    (let [events  (atom [])
          batches (mapv #(ds/->dataset {:id [%]}) (range 6))
          source  (stream/managed-view (tf/tracked-reader events batches) {} #(swap! events conj :dispose))
          db      (java.sql.DriverManager/getConnection "jdbc:duckdb:")
          execute #(sut/execute-statement {:connection "jdbc:duckdb:"
                                           :statement  {:insert-into :demo :columns [:id] :values source}})]
      (try
        (stream/with-resources
         (with-redefs [sut/prep-connection (constantly db)
                       jdbc/execute!       (fn [_ sql _] (swap! events conj :execute) sql)]
           (if fail?
             (with-redefs [sql/format (fn [statement _]
                                        (throw (ex-info "Format failed" {:row (first (:values statement))})))]
               (is (thrown-with-msg? Exception #"Format failed" (execute))))
             (is (= ["INSERT INTO demo (id) VALUES (?), (?), (?), (?), (?), (?)" 0 1 2 3 4 5]
                    (execute))))
           (is (= (if fail?
                    [:open :read :close]
                    [:open :read :read :read :read :read :read :close :execute])
                  @events))
           (is (.isClosed db))
           (is (= 6 (count source)))))
        (finally (.close db) (stream/close! source))))))


(defn- query-rows [rows options]
  ;; Substitute only the driver boundary. Keep conversion, collection and
  ;; file I/O in the action, with a connection that reports every close.
  (let [closes (atom 0)
        conn   (reify
                Connection
                (close [_] (swap! closes inc)))
        params (merge {:connection "jdbc:fixture" :query ["select"] :fetch-size 3} options)]
    (try
      (with-redefs [sut/prep-connection   (constantly conn)
                    jdbc/plan             (fn [c q opts]
                                            (is (identical? conn c))
                                            (is (= ["select"] q))
                                            (is (= (:fetch-size params) (:fetch-size opts)))
                                            rows)
                    sut/get-columns-types (fn [_ prefix?]
                                            (is (= (get params :prefix-table? true) prefix?))
                                            {:day Types/DATE})
                    sut/record->map       identity]
        (sut/make-query params))
      (finally (is (= 1 @closes))))))


(deftest jdbc-detaches-cells-before-advancing-the-result-set
  (doseq [n [1 2 3]]
    (let [values (mapv str (range 201))
          rows   (mapv (fn [id] {:id id :tags (tf/single-use-input values)}) (range n))]
      (stream/with-resources
       (let [output  (query-rows rows {:fetch-size 2})
             records (if (< n 2) output (stream/rows output))]
         (is (= (range n) (mapv :id records)))
         (is (= (repeat n values) (mapv #(vec (:tags %)) records)))
         (is (= (repeat n values) (mapv #(vec (:tags %)) records))))))))


(deftest jdbc-cell-failure-precedes-statement-and-connection-cleanup
  (let [events  (atom [])
        primary (ex-info "cell" {})
        cleanup (ex-info "connection" {})
        cell    (stream/managed-seq #(eduction (map (fn [_] (swap! events conj :read) (throw primary))) [1])
                                    {}
                                    #(swap! events conj :cell-close))
        conn    (reify
                 Connection
                 (close [_] (swap! events conj :connection-close) (throw cleanup)))
        plan    (reify
                 clojure.lang.IReduceInit
                 (reduce [_ f init]
                   (try (reduce f init [{:id 1 :tags ["ok"]} {:id 2 :tags cell}])
                        (finally (swap! events into [:result-close :statement-close])))))]
    (with-redefs [sut/prep-connection (constantly conn)
                  jdbc/plan           (constantly plan)
                  sut/record->map     identity]
      (let [params {:connection "jdbc:fixture" :query ["select"] :fetch-size 2 :preserve-types? false}
            error  (try (sut/make-query params)
                        (catch Throwable t t))]
        (is (identical? primary error))
        (is (= [cleanup] (vec (.getSuppressed ^Throwable error))))
        (is (= [:read :cell-close :result-close :statement-close :connection-close] @events))))))


(deftest jdbc-fetch-boundaries-and-arrow-file-lifetime
  (let [make-writer arrow/make-writer]
    (doseq [n [0 2 3 4 6 7]]
      (let [files (atom [])
            rows  (mapv #(hash-map :id %) (range n))]
        (with-redefs [arrow/make-writer (fn [file columns]
                                          (swap! files conj file)
                                          (make-writer file columns))]
          (let [result (stream/with-resources
                        (let [result (query-rows rows {})]
                          (if (< n 3)
                            (do (is (instance? LazySeq result))
                                (is (= rows (vec result)))
                                (is (empty? @files)))
                            (do (is (= 1 (count @files)))
                                (is (utils/ds-seq? result))
                                (is (= (mapv count (partition-all 3 rows)) (mapv ds/row-count result)))
                                (is (= (range n) (mapv :id (stream/rows result))))
                                (stream/with-cursor [cur result] (is (some? (first cur))))
                                (is (.exists ^File (first @files)))))
                          result))]
            (is (not-any? #(.exists ^File %) @files))
            (stream/close! result)))))))


(deftest jdbc-spill-honors-byte-budget-and-row-limit-independently-of-fetch-size
  (let [rows  (mapv #(hash-map :id % :text (if (= % 2) (apply str (repeat 100 "x")) "a")) (range 7))
        width (stream/estimated-bytes (first rows))]
    (doseq [[target limit sizes] [[(* 2 width) 10 [2 1 2 2]] [4096 2 [2 2 2 1]]]]
      (with-redefs [stream/byte-target target
                    stream/row-limit   limit]
        (stream/with-resources
         (let [batches (query-rows rows {:fetch-size 7 :prefix-table? false})]
           (is (= sizes (mapv ds/row-count batches)))
           (is (= (range 7) (mapv :id (stream/rows batches))))))))))


(deftest jdbc-failed-spill-closes-once-without-retrying-a-batch
  (doseq [cause [:open :write :tail :conversion :close]]
    (let [primary (ex-info "query failure" {})
          cleanup (ex-info "writer close failure" {})
          file    (atom nil)
          writes  (atom [])
          closes  (atom 0)
          rows    (eduction (map (fn [i]
                                   (when (and (= cause :conversion) (= i 3)) (throw primary))
                                   {:id i}))
                            (range 4))]
      (with-redefs [arrow/make-writer
                    (fn [target _]
                      (reset! file target)
                      (when (= cause :open) (throw primary))
                      (reify
                       arrow/PWriter
                       (write [_ batch]
                         (swap! writes conj (count batch))
                         (when (or (= cause :write) (and (= cause :tail) (= (count batch) 1)))
                           (throw primary)))

                       Closeable
                       (close [_]
                         (swap! closes inc)
                         (throw (if (= cause :close) primary cleanup)))))]
        (is (identical? primary (try (query-rows rows {}) (catch Throwable t t))) (name cause))
        (is (= (case cause
                 :open []
                 (:write :conversion) [3]
                 [3 1])
               @writes))
        (is (= (if (= :open cause) 0 1) @closes))
        (is (= (if (#{:open :close} cause) [] [cleanup]) (vec (.getSuppressed ^Throwable primary))))
        (is (some? @file))
        (when-let [^File target @file] (is (not (.exists target))))))))


(deftest jdbc-json-spill-closes-at-eof-on-error-and-on-abandonment
  (let [reader io/reader
        rows   (mapv #(hash-map :id % :nested {:v %} :day "2024-01-02") (range 5))]
    (doseq [mode [:eof :explicit :scope :error]]
      (let [file (atom nil)]
        (with-redefs [io/reader (fn [path & opts]
                                  (reset! file path)
                                  (apply reader path opts))]
          (let [result (stream/with-resources
                        (let [values (try (query-rows (if (= mode :error) (assoc-in rows [4 :day] "bad") rows)
                                                      {:preserve-types? true})
                                          (catch java.time.format.DateTimeParseException _ ::eager))]
                          (when (is (sequential? values))
                            (is (nil? @file) "Constructing a fallback result should not open a reader.")
                            (is (:collet.arrow/skip-conversion? (meta values)))
                            (is (= (LocalDate/parse "2024-01-02") (:day (first values))))
                            (case mode
                              :scope (is (.exists ^File @file))
                              :explicit (stream/close! values)
                              :error (is (thrown? java.time.format.DateTimeParseException (doall values)))
                              :eof (is (= (range 5) (mapv :id values))))
                            (when-not (= :scope mode) (is (not (.exists ^File @file)))))
                          values))]
            (is (not (.exists ^File @file)))
            (stream/close! result)))))))


(deftest jdbc-interrupted-query-releases-its-spill
  (let [make-writer arrow/make-writer
        target      (atom nil)
        rows        (eduction (map (fn [id]
                                     (when (= id 3) (.interrupt (Thread/currentThread)))
                                     {:id id}))
                              (range 6))]
    (with-redefs [arrow/make-writer (fn [file columns]
                                      (reset! target file)
                                      (make-writer file columns))]
      (try
        (is (thrown? InterruptedException (query-rows rows {})))
        (finally (Thread/interrupted))))
    (is (some? @target))
    (is (not (.exists ^File @target)))))


(deftest jdbc-json-spill-aborts-on-write-or-reader-open-failure
  (doseq [mode [:write :read]]
    (let [writer  io/writer
          append  sut/append-row-to-file
          failure (ex-info "JSON spill failed" {})
          file    (atom nil)
          out     (atom nil)]
      (with-redefs [io/writer              (fn [path & opts]
                                             (let [w (apply writer path opts)]
                                               (when (instance? File path)
                                                 (reset! file path)
                                                 (reset! out w))
                                               w))
                    io/reader              (fn [& _] (throw failure))
                    sut/append-row-to-file (fn [w row]
                                             (if (= mode :write) (throw failure) (append w row)))]
        (is (identical? failure
                        (try (first (query-rows (repeat 4 {:nested {:id 1}}) {}))
                             (catch Throwable t t))))
        (is (thrown? java.io.IOException (.write ^java.io.Writer @out "closed")))
        (is (not (.exists ^File @file)))))))


(deftest jdbc-json-reuses-one-writer-across-batches
  (let [rows      (mapv #(hash-map :id % :nested {:text "a\nb / ξ \"x\""}) (range 7))
        writer-fn charred/json-writer-fn
        opens     (atom 0)]
    (with-redefs [charred/json-writer-fn (fn [opts]
                                           (let [open (writer-fn opts)]
                                             (fn [out]
                                               (swap! opens inc)
                                               (open out))))]
      (stream/with-resources
       (is (= rows (vec (query-rows rows {})))))
      (is (= 1 @opens)))))


(deftest jdbc-json-restores-null-temporal-values
  (let [rows [{:day "2024-01-02" :nested {:v 1}} {:day nil} {:day "2024-01-03"}]]
    (stream/with-resources
     (is (= [(LocalDate/parse "2024-01-02") nil (LocalDate/parse "2024-01-03")]
            (mapv :day (query-rows rows {:preserve-types? true})))))))


(deftest ^:integration jdbc-make-query-test
  (let [pg             (containers/postgres)
        port           (get (:mapped-ports pg) 5432)
        connection-map {:dbtype   "postgresql"
                        :host     "localhost"
                        :port     port
                        :dbname   "test"
                        :user     "test"
                        :password "password"}]
    (collet.deps/add-dependencies
     {:coordinates '[[org.postgresql/postgresql "42.7.3"]]})

    (with-open [conn (jdbc/get-connection connection-map)]
      (containers/populate-users! conn))

    (testing "make query with HoneySQL syntax"
      (let [result (sut/make-query {:connection connection-map
                                    :query      {:select   [:user-name :age]
                                                 :from     :users
                                                 :order-by [:age]}})]
        (is (instance? LazySeq result))
        (is (= 3 (count result)))
        (is (= {:users/user_name "Alice" :users/age 30}
               (first result)))))

    (testing "make query with plain SQL string"
      (let [result (sut/make-query {:connection connection-map
                                    :query      ["SELECT * FROM users ORDER BY age"]})]
        (is (instance? LazySeq result))
        (is (= 3 (count result)))
        (is (= {:users/id 1 :users/user_name "Alice" :users/age 30}
               (first result)))))

    (testing "use parameters in SQL string"
      (let [result (sut/make-query {:connection connection-map
                                    :query      ["SELECT * FROM users WHERE user_name = ?" "Bob"]})]
        (is (= 1 (count result)))
        (is (= {:users/id 2 :users/user_name "Bob" :users/age 40}
               (first result)))))

    (testing "execute statement test"
      (let [result (sut/execute-statement
                    {:connection connection-map
                     :statement  ["INSERT INTO users (user_name, age) VALUES (?, ?)" "David" 60]})]
        (is (= 1 (-> result first :next.jdbc/update-count)))

        (let [result (sut/make-query {:connection connection-map
                                      :query      {:select   [:*]
                                                   :from     :users
                                                   :order-by [:age]}})]
          (is (= 4 (count result)))
          (is (= {:users/id 4 :users/user_name "David" :users/age 60}
                 (last result))))

        (sut/execute-statement
         {:connection connection-map
          :statement  {:insert-into :users
                       :columns     [:user_name :age]
                       :values      [["Eve" 70]
                                     ["Frank" 80]]}})

        (let [result (sut/make-query {:connection connection-map
                                      :query      {:select   [:*]
                                                   :from     :users
                                                   :order-by [:age]}})]
          (is (= 6 (count result)))
          (is (= {:users/id 6 :users/user_name "Frank" :users/age 80}
                 (last result))))

        (sut/execute-statement
         {:connection connection-map
          :statement  {:insert-into :users
                       :columns     [:user_name :age]
                       :values      (ds/->dataset
                                     [{:user_name "Grace" :age 90}
                                      {:user_name "Helen" :age 100}])}})

        (let [result (sut/make-query {:connection connection-map
                                      :query      {:select   [:*]
                                                   :from     :users
                                                   :order-by [:age]}})]
          (is (= 8 (count result)))
          (is (= {:users/id 8 :users/user_name "Helen" :users/age 100}
                 (last result))))))

    (tc/stop! pg)))


(deftest ^:integration jdbc-execute-action-test
  (let [pg             (containers/postgres)
        port           (get (:mapped-ports pg) 5432)
        connection-map {:dbtype   "postgresql"
                        :host     "localhost"
                        :port     port
                        :dbname   "test"
                        :user     "test"
                        :password "password"}]
    (collet.deps/add-dependencies
     {:coordinates '[[org.postgresql/postgresql "42.7.3"]]})

    (with-open [conn (jdbc/get-connection connection-map)]
      (containers/populate-users! conn)

      (testing "compile and execute action"
        (let [action  (collet/compile-action
                       (utils/eval-ctx)
                       {:name      :query-action
                        :type      :collet.actions.jdbc/query
                        :selectors {'connection [:config :connection]}
                        :params    {:connection 'connection
                                    :query      {:select   [:*]
                                                 :from     :users
                                                 :order-by [:age]}}
                        :return    [[:$/cat :users/user_name]]})
              context (action {:config {:connection connection-map}
                               :state  {}})
              result  (-> context :state :query-action)]
          (is (= 3 (count result)))
          (is (= '("Alice" "Bob" "Charlie") result))))

      (testing "pass parameters to query action"
        (let [action  (collet/compile-action
                       (utils/eval-ctx)
                       {:name      :query-action
                        :type      :collet.actions.jdbc/query
                        :selectors {'connection [:config :connection]
                                    'name       [:config :name]}
                        :params    {:connection    'connection
                                    :query         {:select [:*]
                                                    :from   :users
                                                    :where  [:= :user-name 'name]}
                                    :prefix-table? false}
                        :return    [[:$/op :first]]})
              context (action {:config {:connection connection-map
                                        :name       "Bob"}
                               :state  {}})
              result  (-> context :state :query-action)]
          (is (map? result))
          (is (= {:id 2 :user_name "Bob" :age 40} result)))))

    (tc/stop! pg)))


(defn populate-pg-data-types [conn]
  ;; create enum type
  (jdbc/execute! conn ["CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy')"])
  (jdbc/execute!
   conn
   ["CREATE TABLE data_types (id SERIAL PRIMARY KEY,
                                                 bool_col BOOLEAN,
                                                 int_col INT,
                                                 float_col FLOAT,
                                                 text_col TEXT,
                                                 date_col DATE,
                                                 time_col TIME,
                                                 timestamp_col TIMESTAMP,
                                                 json_col JSON,
                                                 jsonb_col JSONB,
                                                 interval_col INTERVAL,
                                                 mood_col mood)"])
  (jdbc/execute!
   conn
   ["INSERT INTO data_types (bool_col, int_col, float_col, text_col, date_col, time_col, timestamp_col, json_col, jsonb_col, interval_col, mood_col)
                        VALUES (true, 42, 3.14, 'text', '2024-04-22', '21:01:03', '2024-04-22 21:01:03', '{\"a\": 1}', '{\"b\": 2}', '1 day 2 hours 3 minutes 4 seconds', 'happy')"])
  (jdbc/execute!
   conn
   ["INSERT INTO data_types (bool_col, int_col, float_col, text_col, date_col, time_col, timestamp_col, json_col, jsonb_col, interval_col, mood_col)
                        VALUES (false, 43, 3.15, 'text2', '2024-04-23', '21:01:04', '2024-04-23 21:01:04', '{\"c\": 3}', '{\"d\": 4}', '2 days 3 hours 4 minutes 5 seconds', 'sad')"]))


(defn add-more-rows [conn]
  (dotimes [_i 20]
    (jdbc/execute!
     conn
     ["INSERT INTO data_types (bool_col, int_col, float_col, text_col, date_col, time_col, timestamp_col, json_col, jsonb_col, interval_col, mood_col)
                          VALUES (true, 42, 3.14, 'text', '2024-04-22', '21:01:03', '2024-04-22 21:01:03', '{\"a\": 1}', '{\"b\": 2}', '1 day 2 hours 3 minutes 4 seconds', 'happy')"])))


(deftest ^:integration postgres-various-data-types-query-test
  (let [pg             (containers/postgres)
        port           (get (:mapped-ports pg) 5432)
        connection-map {:dbtype   "postgresql"
                        :host     "localhost"
                        :port     port
                        :dbname   "test"
                        :user     "test"
                        :password "password"}]
    (with-open [conn (jdbc/get-connection connection-map)]
      (populate-pg-data-types conn))

    (testing "query various data types"
      (let [pipeline (collet/compile-pipeline
                      {:name  :data-types
                       :deps  {:coordinates '[[org.postgresql/postgresql "42.7.3"]]
                               :requires    '[[collet.actions.jdbc-pg :as jdbc-pg]]}
                       :tasks [{:name       :query
                                :keep-state false
                                :actions    [{:name      :query-action
                                              :type      :collet.actions.jdbc/query
                                              :selectors {'connection [:config :connection]}
                                              :params    {:connection 'connection
                                                          :query      {:select [:*]
                                                                       :from   :data-types}}}]}]})
            run      (tf/run-pipeline! pipeline {:connection connection-map})
            result   (:query run)]
        (is
         (= (list #:data_types{:bool_col      true
                               :date_col      (LocalDate/parse "2024-04-22")
                               :float_col     3.14
                               :id            1
                               :int_col       42
                               :interval_col  (Duration/parse "PT26H3M4S")
                               :json_col      {:a 1}
                               :jsonb_col     {:b 2}
                               :mood_col      "happy"
                               :text_col      "text"
                               :time_col      (LocalTime/parse "21:01:03")
                               :timestamp_col (LocalDateTime/parse "2024-04-22T21:01:03")}
                  #:data_types{:bool_col      false
                               :date_col      (LocalDate/parse "2024-04-23")
                               :float_col     3.15
                               :id            2
                               :int_col       43
                               :interval_col  (Duration/parse "PT51H4M5S")
                               :json_col      {:c 3}
                               :jsonb_col     {:d 4}
                               :mood_col      "sad"
                               :text_col      "text2"
                               :time_col      (LocalTime/parse "21:01:04")
                               :timestamp_col (LocalDateTime/parse "2024-04-23T21:01:04")})
            result)))

      (let [pipeline (collet/compile-pipeline
                      {:name  :data-types
                       :deps  {:coordinates '[[org.postgresql/postgresql "42.7.3"]]
                               :requires    '[[collet.actions.jdbc-pg :as jdbc-pg]
                                              [next.jdbc.types :as types]]}
                       :tasks [{:name       :query
                                :keep-state false
                                :actions    [{:name      :query-action
                                              :type      :collet.actions.jdbc/query
                                              :selectors '{connection [:config :connection]
                                                           mood       [:config :mood]}
                                              :params    '{:connection connection
                                                           :query      {:select [:*]
                                                                        :from   :data-types
                                                                        :where  [:= :mood_col (types/as-other mood)]}}}]}]})
            run      (tf/run-pipeline! pipeline
                                       {:connection connection-map
                                        :mood       "sad"})
            result   (:query run)]
        (is (= 1 (count result)))
        (is (= "sad" (-> result first :data_types/mood_col)))))

    (testing "preserve data types"
      (let [pipeline (collet/compile-pipeline
                      {:name  :data-types
                       :deps  {:coordinates '[[org.postgresql/postgresql "42.7.3"]]
                               :requires    '[[collet.actions.jdbc-pg :as jdbc-pg]]}
                       :tasks [{:name       :query
                                :keep-state false
                                :actions    [{:name      :query-action
                                              :type      :collet.actions.jdbc/query
                                              :selectors {'connection [:config :connection]}
                                              :params    {:connection    'connection
                                                          :prefix-table? false
                                                          :query         {:select [:*]
                                                                          :from   :data-types}}}]}]})
            run      (tf/run-pipeline! pipeline {:connection connection-map})
            result   (:query run)]
        (are [key expected] (= expected (-> result first key))
         :bool_col      true
         :mood_col      "happy"
         :interval_col  (Duration/parse "PT26H3M4S")
         :json_col      {:a 1}
         :jsonb_col     {:b 2}
         :date_col      (LocalDate/parse "2024-04-22")
         :time_col      (LocalTime/parse "21:01:03")
         :timestamp_col (LocalDateTime/parse "2024-04-22T21:01:03"))

        (are [key expected] (= expected (-> result second key))
         :bool_col      false
         :mood_col      "sad"
         :interval_col  (Duration/parse "PT51H4M5S")
         :json_col      {:c 3}
         :jsonb_col     {:d 4}
         :date_col      (LocalDate/parse "2024-04-23")
         :time_col      (LocalTime/parse "21:01:04")
         :timestamp_col (LocalDateTime/parse "2024-04-23T21:01:04"))))

    ;; add 20 more records to the table
    (with-open [conn (jdbc/get-connection connection-map)]
      (add-more-rows conn))

    (testing "writing results into arrow"
      (let [pipeline (collet/compile-pipeline
                      {:name  :arrow-results
                       :deps  {:coordinates '[[org.postgresql/postgresql "42.7.3"]]
                               :requires    '[[collet.actions.jdbc-pg :as jdbc-pg]]}
                       :tasks [{:name       :query
                                :keep-state true
                                :actions    [{:name      :query-action
                                              :type      :collet.actions.jdbc/query
                                              :selectors '{connection [:config :connection]}
                                              :params    '{:connection    connection
                                                           :fetch-size    10
                                                           :prefix-table? false
                                                           :query         {:select [:id :bool_col
                                                                                    :mood_col :interval_col
                                                                                    :date_col :time_col :timestamp_col]
                                                                           :from   :data-types}}}]}]})
            run      (tf/run-pipeline! pipeline {:connection connection-map})
            datasets (:query run)
            columns  (stream/schema datasets)]
        (is (= :done (:run/status run)) (pr-str (:run/error run)))
        (is (= 1 (count datasets)))
        (is (utils/ds-seq? datasets))
        (is (= [22] (map ds/row-count datasets)))
        (is (= {:id            1
                :bool_col      true
                :mood_col      "happy"
                :interval_col  (Duration/parse "PT26H3M4S")
                :date_col      (LocalDate/parse "2024-04-22")
                :time_col      (LocalTime/parse "21:01:03")
                :timestamp_col (LocalDateTime/parse "2024-04-22T21:01:03")}
               (-> (first datasets)
                   (ds/row-at 0)
                   (arrow/prep-record columns))))))

    (testing "writing results into json"
      (let [pipeline (collet/compile-pipeline
                      {:name  :arrow-results
                       :deps  {:coordinates '[[org.postgresql/postgresql "42.7.3"]]
                               :requires    '[[collet.actions.jdbc-pg :as jdbc-pg]]}
                       :tasks [{:name       :query
                                :keep-state false
                                :actions    [{:name      :query-action
                                              :type      :collet.actions.jdbc/query
                                              :selectors '{connection [:config :connection]}
                                              :params    '{:connection    connection
                                                           :fetch-size    10
                                                           :prefix-table? false
                                                           :query         {:select [:id :bool_col
                                                                                    ;; json columns couldn't be converted to arrow
                                                                                    :json_col :jsonb_col
                                                                                    :mood_col :interval_col
                                                                                    :date_col :time_col :timestamp_col]
                                                                           :from   :data-types}}}]}]})
            run      (tf/run-pipeline! pipeline {:connection connection-map})
            result   (:query run)]
        (is (sequential? result))
        (is (stream/managed? result))
        (is (= 22 (count result)))
        (is (= {:id            1
                :bool_col      true
                :mood_col      "happy"
                :interval_col  "PT26H3M4S"
                :json_col      {:a 1}
                :jsonb_col     {:b 2}
                :date_col      "2024-04-22"
                :time_col      "21:01:03"
                :timestamp_col "2024-04-22T21:01:03"}
               (first result)))))

    (testing "writing results into json with preserving data types"
      (let [pipeline (collet/compile-pipeline
                      {:name  :arrow-results
                       :deps  {:coordinates '[[org.postgresql/postgresql "42.7.3"]]
                               :requires    '[[collet.actions.jdbc-pg :as jdbc-pg]]}
                       :tasks [{:name       :query
                                :keep-state false
                                :actions    [{:name      :query-action
                                              :type      :collet.actions.jdbc/query
                                              :selectors '{connection [:config :connection]}
                                              :params    '{:connection      connection
                                                           :fetch-size      10
                                                           :prefix-table?   false
                                                           :preserve-types? true
                                                           :query           {:select [:id :bool_col
                                                                                      ;; json columns couldn't be converted to arrow
                                                                                      :json_col :jsonb_col
                                                                                      :mood_col :interval_col
                                                                                      :date_col :time_col :timestamp_col]
                                                                             :from   :data-types}}}]}]})
            run      (tf/run-pipeline! pipeline {:connection connection-map})
            result   (:query run)]
        (is (sequential? result))
        (is (stream/managed? result))
        (is (= 22 (count result)))
        (is (= {:id            1
                :bool_col      true
                :mood_col      "happy"
                :json_col      {:a 1}
                :jsonb_col     {:b 2}
                :interval_col  (Duration/parse "PT26H3M4S")
                :date_col      (LocalDate/parse "2024-04-22")
                :time_col      (LocalTime/parse "21:01:03")
                :timestamp_col (LocalDateTime/parse "2024-04-22T21:01:03")}
               (first result)))))

    (tc/stop! pg)))


(deftest ^:integration execute-pipeline-with-jdbc-action
  (let [mysql          (containers/mysql)
        port           (get (:mapped-ports mysql) 3306)
        connection-map {:dbtype   "mysql"
                        :host     "localhost"
                        :port     port
                        :dbname   "test"
                        :user     "test-user"
                        :password "test-pass"}]

    (testing "execute pipeline with jdbc action"
      (let [pipeline (collet/compile-pipeline
                      {:name  :employees
                       :deps  {:coordinates '[[com.mysql/mysql-connector-j "9.7.0"]]}
                       :tasks [{:name       :query
                                :keep-state true
                                :actions    [{:name      :query-action
                                              :type      :collet.actions.jdbc/query
                                              :selectors {'connection [:config :connection]}
                                              :params    {:connection 'connection
                                                          :query      {:select   [:*]
                                                                       :from     :employees
                                                                       :order-by [:id]}}
                                              :return    [[:$/cat :employees/user_name]]}]}]})
            _ (with-open [conn (jdbc/get-connection connection-map)]
                (containers/populate-employees! conn))
            run      (tf/run-pipeline! pipeline {:connection connection-map})
            result   (:query run)]
        (is (= 5 (count result)))
        (is (= '("Alice" "Bob" "Charlie" "David" "Eve") result))))

    (tc/stop! mysql)))


(defn create-tables [conn]
  (jdbc/execute! conn ["CREATE TABLE Users (
      user_id INT AUTO_INCREMENT PRIMARY KEY,
      username VARCHAR(50) NOT NULL,
      email VARCHAR(100),
      created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
      );"])
  (jdbc/execute! conn ["CREATE TABLE Products (
      product_id INT AUTO_INCREMENT PRIMARY KEY,
      product_name VARCHAR(100) NOT NULL,
      price DECIMAL(10,2),
      description TEXT
      );"])
  (jdbc/execute! conn ["CREATE TABLE Orders (
      order_id INT AUTO_INCREMENT PRIMARY KEY,
      user_id INT,
      order_date DATE,
      total_amount DECIMAL(10,2)
      );"])
  (jdbc/execute! conn ["CREATE TABLE OrderItems (
      order_item_id INT AUTO_INCREMENT PRIMARY KEY,
      order_id INT,
      product_id INT,
      quantity INT,
      price DECIMAL(10,2)
      );"]))


(defn populate-orders-data [conn]
  (jdbc/execute! conn ["INSERT INTO Users (username, email) VALUES ('Alice', 'alice@gmail.com')"])
  (jdbc/execute! conn ["INSERT INTO Users (username, email) VALUES ('Bob', 'bob@gmail.com')"])
  (jdbc/execute! conn ["INSERT INTO Users (username, email) VALUES ('Rocky', 'balboa@gmail.com')"])
  (jdbc/execute! conn ["INSERT INTO Products (product_name, price, description) VALUES ('Laptop', 1000.00, 'A laptop')"])
  (jdbc/execute! conn ["INSERT INTO Products (product_name, price, description) VALUES ('Mouse', 20.00, 'A mouse')"])
  (jdbc/execute! conn ["INSERT INTO Products (product_name, price, description) VALUES ('Keyboard', 30.00, 'A keyboard')"])
  (jdbc/execute! conn ["INSERT INTO Products (product_name, price, description) VALUES ('Monitor', 200.00, 'A monitor')"])
  (jdbc/execute! conn ["INSERT INTO Orders (user_id, order_date, total_amount) VALUES (1, '2024-04-22', 1050.00)"])
  (jdbc/execute! conn ["INSERT INTO Orders (user_id, order_date, total_amount) VALUES (2, '2024-04-23', 20.00)"])
  (jdbc/execute! conn ["INSERT INTO OrderItems (order_id, product_id, quantity, price) VALUES (1, 1, 1, 1000.00)"])
  (jdbc/execute! conn ["INSERT INTO OrderItems (order_id, product_id, quantity, price) VALUES (1, 2, 1, 20.00)"])
  (jdbc/execute! conn ["INSERT INTO OrderItems (order_id, product_id, quantity, price) VALUES (1, 3, 1, 30.00)"])
  (jdbc/execute! conn ["INSERT INTO OrderItems (order_id, product_id, quantity, price) VALUES (2, 2, 1, 20.00)"]))


(deftest ^:integration join-tables-query-test
  (let [mysql          (containers/mysql)
        port           (get (:mapped-ports mysql) 3306)
        connection-map {:dbtype   "mysql"
                        :host     "localhost"
                        :port     port
                        :dbname   "test"
                        :user     "test-user"
                        :password "test-pass"}]

    (testing "query with join tables"
      (let [pipeline (collet/compile-pipeline
                      {:name      :products-bought-by-users
                       :deps      {:coordinates '[[com.mysql/mysql-connector-j "9.7.0"]]}
                       :use-arrow false
                       :tasks     [{:name       :query
                                    :keep-state false
                                    :actions    [{:name      :query-action
                                                  :type      :collet.actions.jdbc/query
                                                  :selectors {'connection [:config :connection]}
                                                  :params    {:connection 'connection
                                                              :query      {:select   [:u/username
                                                                                      :p/product_name
                                                                                      [[:sum :oi/quantity] :total-quantity]
                                                                                      [[:sum [:* :oi/price :oi/quantity]] :total-amount]]
                                                                           :from     [[:Users :u]]
                                                                           :join     [[:Orders :o] [:= :u.user_id :o.user_id]
                                                                                      [:OrderItems :oi] [:= :o.order_id :oi.order_id]
                                                                                      [:Products :p] [:= :oi.product_id :p.product_id]]
                                                                           :group-by [:u.username :p/product_name]
                                                                           :order-by [:u.username :p.product_name]}
                                                              :options    {:dialect :mysql
                                                                           :quoted  false}}}]}]})
            _ (with-open [conn (jdbc/get-connection connection-map)]
                (create-tables conn)
                (populate-orders-data conn))
            run      (tf/run-pipeline! pipeline {:connection connection-map})
            result   (:query run)]
        (is (instance? LazySeq result))
        (is (= 4 (count result)))
        (is (= '({:users/username "Alice" :products/product_name "Keyboard" :total_quantity 1M :total_amount 30.00M}
                 {:users/username "Alice" :products/product_name "Laptop" :total_quantity 1M :total_amount 1000.00M}
                 {:users/username "Alice" :products/product_name "Mouse" :total_quantity 1M :total_amount 20.00M}
                 {:users/username "Bob" :products/product_name "Mouse" :total_quantity 1M :total_amount 20.00M})
               result))))

    (tc/stop! mysql)))


(deftest jdbc-inferred-spill-rejects-loss-after-the-first-fetch
  (doseq [[row reason] [[{:id 4 :text "a" :late 42} :unexpected-field]
                        [{:id 4 :text 1} :mixed-values]]]
    (stream/with-resources
     (is (= reason
            (try (query-rows (conj (vec (repeat 3 {:id 1 :text "a"})) row) {})
                 :published
                 (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))))))
