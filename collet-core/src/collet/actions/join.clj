(ns collet.actions.join
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [collet.arrow :as arrow]
            [collet.artifact :as artifact]
            [collet.schema :as schema]
            [collet.select :as select]
            [collet.stream :as stream]
            [collet.utils :as utils]
            [tech.v3.dataset :as ds]
            [tech.v3.dataset.join :as ds.join]
            [tech.v3.dataset.utils :as ds.utils])
  (:import [clojure.lang RT]
           [java.io RandomAccessFile]
           [java.lang AutoCloseable]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.sql DriverManager ResultSet Statement]
           [java.util Properties]
           [org.duckdb DuckDBAppender DuckDBConnection]))


(defn- connection ^DuckDBConnection [dir]
  (let [c (DriverManager/getConnection (str "jdbc:duckdb:" (io/file dir "join.db"))
                                       (doto (Properties.) (.setProperty "jdbc_stream_results" "true")))]
    (stream/on-failure
     #(.close c)
     (fn []
       (with-open [s (.createStatement c)]
         (.execute s "SET threads=1")
         (.execute s "SET memory_limit='64MB'"))
       c))))


(defn- key-value [row path]
  (if (sequential? path) (select/select path row) (get row path)))


(defn- canonical [x]
  ;; Clojure map and set equality is independent of iteration order.
  (cond
    (map? x) [:map (sort-by pr-str (map (fn [[k v]] [(canonical k) (canonical v)]) x))]
    (set? x) [:set (sort-by pr-str (map canonical x))]
    (sequential? x) [:seq (mapv canonical x)]
    (integer? x) [:int (str x)]
    (decimal? x) [:decimal (.stripTrailingZeros ^java.math.BigDecimal x)]
    :else x))


(defn- stage-row! [^RandomAccessFile out ^DuckDBAppender app key-path hash-path row]
  ;; A deferred key is read by both the row serializer and the join index.
  (let [row    (if (or (sequential? key-path) (stream/deferred? (get row key-path)))
                 (stream/detach-row row)
                 row)
        k      (key-value row key-path)
        digest (when hash-path (key-value row hash-path))]
    (when (and hash-path (not (every? #(and (string? %) (not (str/blank? %))) [k digest])))
      (throw (ex-info "Join row is missing an identity or content hash." {})))
    (let [pos   (.getFilePointer out)
          bytes (.getBytes ^String (artifact/encode-row row) StandardCharsets/UTF_8)]
      (.writeInt out (alength bytes))
      (.write out bytes)
      (doto app (.beginRow) (.append pos) (.append ^String (artifact/encode-row (canonical k))))
      (if hash-path (.append app ^String digest) (.appendNull app))
      (.endRow app))))


(defn- collect-fields [state batch]
  ;; A mapped column can change in any batch. A key-only hint wins over
  ;; an earlier type and stays unresolved until the output writer.
  (reduce (fn [[order fields] {:keys [key type] :as field}]
            (if (contains? fields key)
              [order (if type fields (assoc fields key field))]
              [(conj order key) (assoc fields key field)]))
          state
          (or (:fields (stream/schema batch)) (map #(hash-map :key %) (ds/column-names batch)))))


(defn- stage! [^DuckDBConnection c dir table input key-path hash-path]
  (with-open [stmt (.createStatement c)]
    (.execute stmt (str "CREATE TABLE " table " (pos BIGINT, k VARCHAR, digest VARCHAR)")))
  (stream/with-cursor [cursor input]
    (let [{:keys [columns physical? batches]} (stream/discover-batches cursor)
          declared (schema/complete columns)
          decode   (arrow/input-decoder declared physical?)]
      (with-open [out (RandomAccessFile. (io/file dir table) "rw")
                  app (.createAppender c "main" table)]
        (let [[order fields] (reduce (fn [state batch]
                                       (doseq [row (ds/rows batch)]
                                         (stage-row! out app key-path hash-path (if decode (decode row) row)))
                                       (if declared state (collect-fields state batch)))
                                     [[] {}]
                                     batches)]
          (or (:fields declared) (mapv fields order)))))))


(defn- validate! [^DuckDBConnection c]
  (with-open [s (.createStatement c)]
    (doseq [[sql message]
            [["SELECT k FROM lhs GROUP BY k HAVING count(*)>1 LIMIT 1" "Duplicate identity in join input."]
             ["SELECT k FROM rhs GROUP BY k HAVING count(*)>1 LIMIT 1" "Duplicate identity in join input."]
             ["SELECT 1 FROM lhs FULL JOIN rhs USING(k) WHERE lhs.pos IS NULL OR rhs.pos IS NULL LIMIT 1"
              "Join inputs have different identities."]
             ["SELECT 1 FROM lhs JOIN rhs USING(k) WHERE lhs.digest<>rhs.digest LIMIT 1"
              "Content hashes differ for a matched join identity."]]]
      (with-open [rs (.executeQuery s sql)]
        (when (.next rs) (throw (ex-info message {})))))))


(defn- read-row [^RandomAccessFile file pos]
  (.seek file pos)
  (let [buf (byte-array (.readInt file))]
    (.readFully file buf)
    (artifact/decode-row (String. buf StandardCharsets/UTF_8))))


(defn- unique-right-name [used candidate]
  ;; TMD's first choice can itself be a column on the left.
  (loop [k candidate]
    (if (contains? used k)
      (let [prefixed (str "right." (ds.utils/column-safe-name k))]
        (recur (if (keyword? k) (keyword prefixed) prefixed)))
      k)))


(defn- field-name [{:keys [name key]}]
  (or name (ds.utils/column-safe-name key)))


(defn- join-layout [left right]
  ;; Ask TMD for its collision policy using only one schema row.
  (let [sample     (fn [fields] (ds/->dataset [(zipmap (conj (mapv :key fields) ::key) (repeat 1))]))
        joined     (ds.join/left-join ::key (sample left) (sample right))
        right-keys (:right-column-names (meta joined))
        append     (fn [[fields used names] {:keys [key type] :as field}]
                     (let [k            (unique-right-name used (right-keys key))
                           default-name (ds.utils/column-safe-name k)
                           physical     (unique-right-name names (if (= k key) (field-name field) default-name))
                           output       (cond-> (assoc field :key k)
                                          type (assoc :nullable? true)
                                          (or type (not= physical default-name)) (assoc :name physical))]
                       [(conj fields output) (conj used k) (conj names physical)]))
        [fields]   (reduce append [left (set (map :key left)) (set (map field-name left))] right)
        columns    (mapv :key fields)]
    {:names   (zipmap (map :key right) (drop (count left) columns))
     :columns columns
     :schema  (when (some :type fields)
                (cond-> {:version schema/schema-version :fields fields}
                  (not-every? :type fields) (assoc ::schema/mapped? true)))}))


(defn- joined-dataset [columns schema rows]
  (let [batch   (ds/->dataset rows)
        missing (remove (set (ds/column-names batch)) columns)]
    (-> (reduce (fn [ds k] (assoc ds k (repeat (count rows) nil))) batch missing)
        (ds/select-columns columns)
        (vary-meta stream/schema-meta schema))))


(defn- joined-batches [dir {:keys [names columns schema]}]
  (stream/open-resources
   (fn [own! close!]
     (let [^DuckDBConnection c (own! (connection dir))
           ^Statement s        (own! (.createStatement c))
           ^ResultSet rs       (own! (.executeQuery s "SELECT l.pos,r.pos FROM lhs l LEFT JOIN rhs r USING(k) ORDER BY l.pos,r.pos"))
           left                (own! (RandomAccessFile. (io/file dir "lhs") "r"))
           right               (own! (RandomAccessFile. (io/file dir "rhs") "r"))
           step                (fn step []
                                 (lazy-seq
                                  (when (.next rs)
                                    (let [row (read-row left (.getLong rs 1))
                                          pos (.getLong rs 2)]
                                      (cons (if (.wasNull rs)
                                              row
                                              (reduce-kv (fn [m k v] (assoc m (get names k k) v)) row (read-row right pos)))
                                            (step))))))]
       (reify
        Iterable
        (iterator [_]
          (RT/iter (map #(joined-dataset columns schema %)
                        (stream/chunks (RT/iter (step)) stream/row-limit))))

        AutoCloseable
        (close [_] (close!)))))))


(defn join [left {:keys [with source target strict cat?]}]
  (when (and strict (not (every? #(some? (get strict %)) [:source-hash :target-hash])))
    (throw (ex-info "A strict join requires both content hash selectors." {:path [:strict]})))
  (let [path    (Files/createTempDirectory "collet-join-" (make-array FileAttribute 0))
        dir     (.toFile path)
        dispose #(stream/delete-tree! path)
        layout  (stream/on-failure
                 dispose
                 #(with-open [db (connection dir)]
                    (let [lhs (stage! db dir "lhs" left source (:source-hash strict))
                          rhs (stage! db dir "rhs" (utils/make-dataset with {:cat? cat?}) target (:target-hash strict))]
                      (when strict (validate! db))
                      (join-layout lhs rhs))))]
    (stream/managed-view #(joined-batches dir layout)
                         (stream/schema-meta {} (:schema layout))
                         dispose
                         {:closed-error #(ex-info "Join handle is closed." {})})))
