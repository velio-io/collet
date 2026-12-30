(ns collet.stream
  (:require
   [collet.schema :as schema]
   [tech.v3.dataset :as ds]
   [tech.v3.datatype :as dtype]
   [tech.v3.resource :as resource])
  (:import
   [clojure.lang Counted IHashEq IPersistentCollection IReduce IteratorSeq RT Seqable Sequential]
   [java.io Closeable File]
   [java.lang AutoCloseable]
   [java.lang.ref Reference]
   [java.nio.file FileVisitResult Files LinkOption Path SimpleFileVisitor]
   [java.util Collections IdentityHashMap Iterator Map NoSuchElementException]))


(def byte-target (* 8 1024 1024))


(def row-limit 4096)


(def ^:dynamic *resources* nil)


(def ^:dynamic ^:private *reader-owner* nil)


;; A traversal owns cells it starts reading. Independent outputs created
;; by a reducer or worker still belong to the enclosing task.
(def ^:dynamic ^:private *cell-owner* nil)


(defn- resource-scope
  ([]
   (atom (sorted-map)))
  ([closed-error]
   (if closed-error
     (atom (sorted-map) :meta {:closed-error closed-error})
     (resource-scope))))


(defn- close-error [^Throwable primary close]
  (try
    (close)
    primary
    (catch Throwable t
      (if primary
        (do (when-not (identical? primary t)
              (.addSuppressed primary t))
            primary)
        t))))


(defn- drain! [scope primary]
  ;; Detach first. A concurrent acquisition must either be in the snapshot
  ;; or notice the closed scope and clean up its own partial acquisition.
  (let [[entries _] (reset-vals! scope nil)]
    (when-let [error (reduce (fn [error entry]
                               (close-error error (val entry)))
                             primary
                             (some-> entries rseq))]
      (throw error))))


(defn- add-resource [entries close]
  (when entries
    (assoc entries (inc (long (or (ffirst (rseq entries)) 0))) close)))


(defn- register! [scope close]
  ;; The result of swap! is our committed snapshot, even if a close races us.
  (if-let [entries (swap! scope add-resource close)]
    (let [id (ffirst (rseq entries))]
      (fn []
        (swap! scope #(when % (dissoc % id)))))
    (throw (if-let [error (:closed-error (meta scope))]
             (error)
             (ex-info "Dataset handle is closed." {})))))


(defn- cleanup [gate scopes dispose]
  ;; The same gate serializes a cursor's reads and its release. Register
  ;; under the gate so a racing close sees all removal callbacks.
  (let [removers (volatile! [])
        close    (fn []
                   (locking gate
                     (when-let [fs @removers]
                       (vreset! removers nil)
                       (try (dispose)
                            (finally
                              (run! #(%) fs))))))]
    (locking gate
      (try
        (doseq [scope scopes
                :when scope]
          (vswap! removers conj (register! scope close)))
        (catch Throwable t
          (throw (close-error t close)))))
    close))


(defn- track [close]
  (resource/track (Object.) {:track-type :gc :dispose-fn close}))


(defn owned
  "Create a cleanup function and a separate lifetime anchor. The cleanup never captures its owner."
  [dispose]
  (let [close (cleanup (Object.) [*resources* *reader-owner*] dispose)]
    [(track close) close]))


(defn on-failure
  "Run f, releasing a partial acquisition if it throws. Success transfers ownership to the caller."
  [dispose f]
  (try (f) (catch Throwable t (throw (close-error t dispose)))))


(defn open-resources
  "Build a reader or writer with (build own! close!). Register each AutoCloseable
  with own! as it opens. The result takes close! on success. A failed
  open releases every acquisition in reverse order before rethrowing."
  [build]
  (let [scope (resource-scope)
        own!  (fn [^AutoCloseable resource]
                (register! scope #(.close resource))
                resource)]
    (try (build own! #(drain! scope nil))
         (catch Throwable t (drain! scope t)))))


(defn- call-with-scope [f]
  (let [scope  (resource-scope)
        result (try (f scope) (catch Throwable t (drain! scope t)))]
    (drain! scope nil)
    result))


(defn call-with-resources [f]
  (call-with-scope
   (fn [scope]
     (binding [*resources* scope *cell-owner* nil]
       (f)))))


(defmacro with-resources
  [& body]
  `(call-with-resources (fn [] ~@body)))


(defn reader-factory
  "Return a closeable opener for a longer-lived owner such as scratch output.
  Readers acquired via owned unregister on close. Drain the remaining readers
  before disposing of their storage, even if a reader fails to close."
  [open dispose]
  (let [readers (resource-scope)]
    (register! readers dispose)
    (with-meta
     (fn []
       (when-not @readers
         (throw (IllegalStateException. "Reader factory is closed.")))
       (binding [*reader-owner* readers]
         (open)))
     {:collet/close #(drain! readers nil)})))


;; nil is the cursor's EOF signal. Managed values can themselves be nil.
(def ^:private nil-value (Object.))


(defn- cursor-seq [pull]
  (lazy-seq
   (when-some [batch (pull :take)]
     (cons (when-not (identical? batch nil-value)
             batch)
           (cursor-seq pull)))))


(declare reduce-cursor call-with-close)


(deftype ^:private BatchCursor [pull finish scope]
  Iterator
  (hasNext [_]
    (some? (pull :peek)))
  (next [_]
    (if-some [batch (pull :take)]
      batch
      (throw (NoSuchElementException.))))

  Seqable
  (seq [_]
    (seq (cursor-seq pull)))

  IReduce
  (reduce [this f]
    (if scope
      (reduce-cursor f this)
      (call-with-close this #(reduce-cursor f %))))
  (reduce [this f init]
    (if scope
      (reduce-cursor f init this)
      (call-with-close this #(reduce-cursor f init %))))

  Closeable
  (close [_]
    (finish)))


(defn batch-source?
  "Test the batch marker without asking for a sequence or opening a reader."
  [value]
  (boolean (:ds-seq (meta value))))


(defn managed?
  "Does this value carry a Collet release hook?"
  [value]
  (some? (:collet/close (meta value))))


(defn- deferred-list? [value]
  ;; A LazySeq or managed sequence is also an IPersistentCollection.
  (and (sequential? value)
       (not (or (vector? value)
                (list? value)))))


(defn deferred?
  "Observation must not open streams or traverse unknown sequences."
  [value]
  (or (batch-source? value)
      (deferred-list? value)))


(defn metadata-schema
  "Resolve a declaration on a metadata map, including a mapped schema that is still being inferred."
  [metadata]
  (let [columns (::schema/schema metadata)]
    (if (volatile? columns) @columns columns)))


(defn schema
  "Read metadata without opening a source. A cursor can discover its
  schema from its reader or one pending batch."
  [source]
  (if (instance? BatchCursor source)
    ((.-pull ^BatchCursor source) :schema)
    (metadata-schema (meta source))))


(defn reader-meta
  "Open the cursor's reader without requesting a batch. Prefer a schema
  declared on the source to metadata discovered by the reader."
  [^BatchCursor cur]
  (let [m ((.-pull cur) :reader-meta)]
    (cond-> m
      (volatile? (::schema/schema m))
      (assoc ::schema/schema (metadata-schema m)))))


(defn physical?
  "Physical rows require key and value restoration before logical use."
  [source]
  (= :physical (::encoding (meta source))))


(defn without-schema [metadata]
  (dissoc metadata ::schema/schema ::encoding))


(defn schema-meta [metadata columns]
  (if columns
    (cond-> (assoc metadata ::schema/schema columns)
      (nil? (::encoding metadata)) (assoc ::encoding :logical))
    (without-schema metadata)))


(defn declared-meta [columns]
  {::schema/schema columns ::encoding :physical})


(defprotocol ^:private CursorSource
  (-open-cursor [source mode]))


(defn close!
  "Close a cursor or release a source, including handles with a Collet close hook."
  [value]
  (if-let [close (:collet/close (meta value))]
    (close)
    (when (instance? AutoCloseable value)
      (.close ^AutoCloseable value))))


(defn- as-iterator ^Iterator [input]
  (cond
    (instance? Iterator input) input
    (ds/dataset? input) (.iterator (Collections/singleton input))
    :else (RT/iter input)))


(defn- claim-reader! [input]
  ;; A one-shot reader can be wrapped or have its first row inspected
  ;; before acquisition. Its close hook travels with that same traversal.
  (when-let [close (:collet/close (meta input))]
    (when-let [borrowed? (::borrowed? (meta close))]
      (vreset! borrowed? true))
    close))


(defn- reader-close [input]
  (or (claim-reader! input)
      (when (instance? AutoCloseable input)
        #(.close ^AutoCloseable input))))


(defn- reader-opener [open dispose]
  (fn [scope]
    (let [input (open)]
      (when-let [close (reader-close input)]
        (when-not (identical? close dispose)
          (register! scope close)))
      input)))


(defn- reader-iterator [scope input]
  (delay
   (let [it (as-iterator input)]
     (when (and (not (identical? it input))
                (instance? AutoCloseable it))
       (register! scope #(.close ^AutoCloseable it)))
     it)))


(defn- open-reader! [scope open metadata]
  (let [input  (open scope)
        items  (reader-iterator scope input)
        reader (meta input)
        ;; Schema and encoding are a pair. An exact count can come from either level.
        shape  (if (metadata-schema metadata) metadata reader)
        total  (or (:rows-count metadata) (:rows-count reader))]
    {:items         items
     :materialized? (or (vector? input) (ds/dataset? input))
     :metadata      (if (and total (not= total (:rows-count shape)))
                      (assoc shape :rows-count total)
                      shape)}))


(defn- cursor
  "The shared gate protects reads against release. Opening the reader
  and requesting its iterator are separate, lazy operations."
  [open metadata readers owner dispose mode]
  (let [scope     (resource-scope)
        _         (when dispose (register! scope dispose))
        gate      (Object.)
        parent    *resources*
        release   (cleanup gate [readers parent] #(drain! scope nil))
        anchor    (track release)
        scoped?   (= mode :scoped)
        borrowed? (when (= mode :values) (volatile! false))
        ;; After a managed sequence reaches EOF, the writer may hold only
        ;; its close hook. Keep the GC anchor alive through that final close.
        finish    (if borrowed?
                    (with-meta (fn [] (try (release) (finally (Reference/reachabilityFence anchor))))
                               {::borrowed? borrowed?})
                    release)
        reader    (delay (open-reader! scope open metadata))
        ;; nil means we saw an untyped batch. A lookup must not scan ahead.
        known     (volatile! (or (metadata-schema metadata) ::unseen))
        pending   (volatile! nil)]
    (letfn [(read-batch! [^Iterator it op]
              (loop []
                (if (.hasNext it)
                  (if-some [batch (.next it)]
                    (do
                      (when-not @known (vreset! known (schema batch)))
                      (when-not (= op :take) (vreset! pending batch))
                      batch)
                    (if (= mode :values) nil-value (recur)))
                  ;; A scoped consumer may still have buffered cells backed by
                  ;; this reader. The enclosing scope owns the final close.
                  (when-not (or scoped? (and borrowed? @borrowed?))
                    (finish)))))

            (advance! [op]
              (let [{:keys [items metadata]} @reader]
                (if (= op :reader-meta)
                  metadata
                  (do
                    (when (= ::unseen @known)
                      (vreset! known (metadata-schema metadata)))
                    (when-not (and (= op :schema) @known)
                      (read-batch! @items op))))))

            (pull! [op]
              (locking gate
                (cond
                  (and (= op :schema)
                       (not= ::unseen @known))
                  @known

                  @scope
                  (try
                    (when (.isInterrupted (Thread/currentThread))
                      (throw (InterruptedException. "Batch traversal interrupted.")))
                    (let [result (cond
                                   (and @pending (not= op :reader-meta))
                                   (let [batch @pending]
                                     (when (= op :take) (vreset! pending nil))
                                     batch)

                                   (and (realized? reader)
                                        (:materialized? @reader))
                                   (advance! op)

                                   :else
                                   (do
                                     ;; A managed cell may have been created before its
                                     ;; consuming task. Unregister it as soon as it closes.
                                     (when (and borrowed? (not (realized? reader)) (not @borrowed?))
                                       (when-let [consumer (or *cell-owner* *resources*)]
                                         (when-not (identical? parent consumer)
                                           (register! scope (register! consumer finish)))))
                                     (binding [*resources* scope]
                                       (advance! op))))]
                      (if (= op :schema)
                        @known
                        result))
                    (catch Throwable t
                      ;; Submitted work may still depend on earlier batches.
                      (throw (if (or scoped? (and borrowed? @borrowed?)) t (close-error t finish))))
                    (finally
                      (Reference/reachabilityFence anchor)
                      (Reference/reachabilityFence owner)))

                  ;; A parent may revoke a lazy tail between pulls. Keep
                  ;; hasNext false, but don't report a truncated page as EOF.
                  (and (= op :take) readers (nil? @readers))
                  (when-let [error (:closed-error (meta readers))]
                    (throw (error))))))]
      (BatchCursor. pull! finish (when scoped? scope)))))


(defn- take-batch! [^BatchCursor cur]
  ((.-pull cur) :take))


(defn- traversal
  "Keep the traversal used to classify untagged sequences as rows or
  batches. Tagged views must stay unopened until the consumer owns a cursor."
  [source]
  (if (and (sequential? source)
           (not (batch-source? source))
           (not (or (seq? source) (vector? source))))
    (with-meta (or (seq source) ()) (meta source))
    source))


(defn- classify-prefix [items metadata limit]
  ;; A nil run is ambiguous until a batch or a scalar follows. Retain its
  ;; length, not the head of a possibly very long lazy input.
  (loop [indexed (when (vector? items) items)
         tail    items
         left    (long limit)
         absent  0
         prefix  []]
    (let [items (when (pos? left) (seq tail))
          item  (first items)]
      (if (and items (nil? item))
        (recur indexed (rest items) (dec left) (inc absent) prefix)
        (let [batch   (traversal item)
              nested? (sequential? batch)
              ;; Preserve vector shape for EDN and counted inputs. Only a
              ;; nested one-shot traversal requires replacing a slot.
              indexed (if (and indexed (not (identical? item batch)))
                        (assoc indexed (- (long limit) left) batch)
                        indexed)
              prefix  (if (and (nil? indexed) (pos? absent)) (conj prefix (repeat absent nil)) prefix)]
          (cond
            (or (ds/dataset? batch)
                (and nested?
                     (or (schema batch)
                         (when-let [rows (seq batch)]
                           (let [row (first rows)] (or (nil? row) (map? row)))))))
            {:shape :batches
             :data  (if (and indexed nested?)
                      indexed
                      (with-meta (cons batch (rest items)) metadata))}

            (and nested? (empty? batch))
            (recur indexed (rest items) (dec left) 0 (if indexed prefix (conj prefix [batch])))

            :else
            (let [tail (if (identical? item batch) tail (cons batch (rest items)))]
              {:shape (if (or (map? item) (metadata-schema metadata)) :rows :value)
               :data  (or indexed (with-meta (concat (mapcat identity prefix) tail) metadata))})))))))


(defn- inspect-input [input limit]
  (cond
    (or (batch-source? input) (ds/dataset? input)) {:shape :batches :data input}
    (not (sequential? input)) {:shape :value :data input}
    :else
    (let [data (traversal input)
          head (first data)]
      (cond
        (ds/dataset? head) {:shape :batches :data data}
        (map? head) {:shape :rows :data data}
        (or (sequential? head) (and (nil? head) (seq data)))
        ;; Compute the limit before passing data on. A final conditional
        ;; reference to data can pin the lazy head throughout discovery.
        (let [n (if (vector? data) (count data) limit)]
          (classify-prefix data (meta data) n))
        :else {:shape (if (schema data) :rows :value) :data data}))))


(defn classify-input
  "Return the observed shape and the same traversal. A raw reader owns
  its lookahead until it can transfer the close hook to the consumer.
  Tagged views stay unopened. At a finite limit preserve ambiguous values."
  ([input]
   (classify-input input Long/MAX_VALUE))
  ([input limit]
   ;; Keep the hook alone. Capturing input in a cleanup closure pins it.
   (let [close (when-not (batch-source? input) (:collet/close (meta input)))]
     (try (inspect-input input limit)
          (catch Throwable t
            (throw (if close (close-error t close) t)))))))


(defn writer-input
  "Prepare one traversal before dispatching to a dataset or value consumer."
  ([source]
   (writer-input source Long/MAX_VALUE))
  ([source limit]
   (:data (classify-input source limit))))


(defn discover-batches
  "Resolve handle, reader, then batch metadata on one traversal. A codec
  may supply a checked traversal of the cursor to observe native columns
  before untyped empty batches are skipped."
  ([cursor]
   (discover-batches cursor cursor))
  ([cursor batches]
   (let [reader (if (instance? BatchCursor cursor) (reader-meta cursor) (meta cursor))
         total  (:rows-count reader)]
     (if-let [declared (schema/complete (metadata-schema reader))]
       {:columns    declared
        :physical?  (= :physical (::encoding reader))
        :batches    batches
        :rows-count total}
       (loop [tail          (seq batches)
              empty-dataset nil]
         (if tail
           (let [head     (first tail)
                 batch    (cond
                            (or (coll? head) (sequential? head)) (traversal head)
                            ;; Keep the iterator used for empty lookahead.
                            (or (instance? Iterable head) (instance? Iterator head))
                            (with-meta (or (IteratorSeq/create (as-iterator head)) ()) (meta head))
                            :else head)
                 columns  (schema batch)
                 dataset? (ds/dataset? batch)]
             (if (and (nil? columns) (if dataset? (zero? (ds/row-count batch)) (and (seqable? batch) (empty? batch))))
               (recur (next tail) (if (and dataset? (seq batch)) batch empty-dataset))
               {:columns    columns
                :physical?  (physical? batch)
                :rows-count total
                :batches    (if (identical? batch head) tail (cons batch (rest tail)))}))
           {:columns    nil
            :physical?  false
            :rows-count total
            :batches    (when empty-dataset [empty-dataset])}))))))


(defn- acquire-cursor [source mode]
  (cond
    (instance? BatchCursor source) source
    ;; Only batch-view implements this private protocol. Avoid walking the
    ;; class hierarchy of every ordinary vector, dataset or iterator.
    (instance? collet.stream.CursorSource source) (-open-cursor source mode)
    ;; An already acquired reader belongs to the cursor even before the
    ;; first pull. A replayable view above owns its storage independently.
    :else
    (cursor (fn [_] source) (meta source) nil nil (reader-close source) mode)))


(defn open-cursor
  "Open one traversal that releases its reader on exhaustion or close."
  ^Iterator [source]
  (acquire-cursor source :batches))


(defn open-scoped-cursor
  "Keep the reader alive through replay. The consumer must close this
  cursor or register it in an enclosing reader scope."
  ^Iterator [source]
  (acquire-cursor source :scoped))


(defn close-and-rethrow!
  "Release a traversal without masking the error that stopped it."
  [value cause]
  (throw (close-error cause #(close! value))))


(defn call-with-close
  "Consume a resource, preserving the original error if closing fails too."
  [resource f]
  (claim-reader! resource)
  (let [result (try (f resource)
                    (catch Throwable t
                      (close-and-rethrow! resource t)))]
    (close! resource)
    result))


(defn managed-seq
  "A single lazy traversal with an explicit close hook. Release its reader
  before the backing storage on exhaustion, error, close or task exit."
  [open metadata dispose]
  ;; LazySeq.withMeta forces the first element. Attach metadata to the
  ;; collection instead and share one memoized traversal across seq calls.
  (let [^BatchCursor cur (cursor (reader-opener open dispose) metadata nil nil dispose :values)
        finish           (.-finish cur)
        rows             (cursor-seq (.-pull cur))]
    (with-meta
     (reify
       Sequential
       IPersistentCollection
       (seq [_] (seq rows))
       (count [_] (count rows))
       (cons [_ x] (cons x rows))
       (empty [_] ())
       (equiv [_ other] (= rows other))

       IReduce
       (reduce [this f] (call-with-close this (fn [_] (reduce f rows))))
       (reduce [this f init] (call-with-close this (fn [_] (reduce f init rows))))

       Closeable
       (close [_] (finish))

       IHashEq
       (hasheq [_] (hash rows))

       Object
       ;; This wrapper is Sequential, but not a java.util.List.
       (equals [this other]
         (or (identical? this other)
             (and (sequential? other) (instance? IPersistentCollection other) (.equals ^Object rows other))))
       (hashCode [_] (.hashCode ^Object rows))

       Iterable
       (iterator [_] (RT/iter rows)))
     (assoc metadata :collet/close finish))))


(defn call-with-cursor [source f]
  (let [^BatchCursor cur (open-scoped-cursor source)
        scope            (.-scope cur)]
    ;; Deferred cells can first open in the consumer, outside the reader's pull.
    (binding [*cell-owner* (or scope *cell-owner*)]
      (if (and scope (identical? source cur))
        (f cur)
        (call-with-close cur f)))))


(defmacro with-cursor
  "Scope a batch traversal. Consume any lazy values inside the body."
  [[cur source] & body]
  `(call-with-cursor ~source (fn [~cur] ~@body)))


(defn- reduce-cursor
  ([f cur]
   (if-some [head (take-batch! cur)]
     (reduce-cursor f head cur)
     (f)))
  ([f init cur]
   (loop [acc init]
     (if-some [batch (take-batch! cur)]
       (let [result (f acc batch)]
         (if (reduced? result)
           @result
           (recur result)))
       acc))))


(defn reduce-batches
  "Release a traversal acquired here. Borrow an already scoped cursor."
  ([f source]
   (with-cursor [cur source]
     (reduce-cursor f cur)))
  ([f init source]
   (with-cursor [cur source]
     (reduce-cursor f init cur))))


(defn- batch-view [open metadata readers owner batch-count]
  (let [close   (:collet/close metadata)
        acquire (reader-opener open nil)]
    (with-meta
     (reify
       CursorSource
       (-open-cursor [this mode] (cursor acquire (meta this) readers (or owner this) nil mode))

       Sequential
       Seqable
       (seq [this] (seq (open-cursor this)))

       Counted
       (count [this] (or batch-count (reduce-batches (fn [n _] (inc n)) 0 this)))

       Iterable
       (iterator [this] (open-cursor this))

       IReduce
       (reduce [this f] (reduce-batches f this))
       (reduce [this f init] (reduce-batches f init this))

       Closeable
       (close [_] (when close (close))))
     (assoc metadata :ds-seq true))))


(defn view
  "A batch handle without owned storage. Open a fresh cursor per traversal."
  [open metadata]
  (batch-view open metadata nil nil nil))


(defn rows
  "Flatten datasets without prefetching other batches or deferred cells."
  ([batches]
   (rows batches ds/rows))
  ([batches batch-rows]
   (letfn [(step [tail items]
             (lazy-seq
              (loop [tail            tail
                     ^Iterator items items]
                (if (and items (.hasNext items))
                  (cons (.next items) (step tail items))
                  (when-let [b (seq tail)]
                    (recur (rest b) (RT/iter (batch-rows (first b)))))))))]
     (step batches nil))))


(defn- detach-value [v]
  (if (deferred-list? v) (vec v) v))


(defn- detach-cell [row k v]
  (let [stable (detach-value v)]
    (if (identical? v stable) row (assoc row k stable))))


(defn detach-row
  "Finish deferred cells before advancing a reader that can invalidate
  the current row. Reuse an ordinary row and its stored vectors."
  [row]
  (reduce-kv detach-cell row row))


(deftype ^:private ListSample [^long width tail])


(defn estimated-bytes [v]
  (cond
    (string? v) (loop [i 0
                       n 8]
                  (if (< i (.length ^String v))
                    (let [c (int (.charAt ^String v i))]
                      (recur (inc i)
                             (+ n
                                (long (cond (< c 128) 1
                                            (< c 2048) 2
                                            :else 3)))))
                    n))
    (bytes? v) (+ 8 (alength ^bytes v))
    (map? v) (reduce-kv (fn [n _ x] (+ n 8 (estimated-bytes x))) 8 v)
    (and (coll? v) (not (deferred-list? v))) (reduce (fn [n x] (+ n (estimated-bytes x))) 8 v)
    :else 16))


(defn- field-bytes [^IdentityHashMap samples value]
  (if-let [^ListSample sample (when (vector? value) (.get samples value))]
    (.-width sample)
    (estimated-bytes value)))


(defn- row-bytes [tails row]
  (if (and tails (realized? tails) (map? row))
    (let [samples @tails]
      (reduce-kv (fn [n _ x] (+ n 8 (field-bytes samples x))) 8 row))
    (estimated-bytes row)))


(defn- over-budget? [^long bytes ^long width]
  (> (+ bytes width) byte-target))


(def ^:dynamic ^:private *writer-tails* nil)


(defn list-samples
  "One traversal's sampled widths and pending reads. Scalar inputs need no table."
  []
  (delay (IdentityHashMap.)))


(defn call-with-writer-samples
  "Keep incomplete list samples private to this write. Prefix vectors are
  distinct even for equal contents. Only the encoder consumes their tails."
  [f]
  (let [tails (list-samples)]
    (binding [*writer-tails* tails]
      (f tails))))


(defn- take-tail! [tails value]
  (when (and tails (realized? tails))
    (when-let [^ListSample sample (.remove ^IdentityHashMap @tails value)]
      (.-tail sample))))


(defn replacement-schema
  "Only a late replacement changes the checks for one batch."
  [batch]
  (let [columns (schema/complete (schema batch))]
    (when (some schema/replacement? (:fields columns))
      columns)))


(defn list-iterator ^Iterator [value]
  (if-let [^Iterator items (take-tail! *writer-tails* value)]
    (let [prefix (RT/iter value)]
      (reify
        Iterator
        (hasNext [_] (or (.hasNext prefix) (.hasNext items)))
        (next [_] (if (.hasNext prefix) (.next prefix) (.next items)))))
    (RT/iter value)))


(defn detach-list
  "Finish a one-shot cell as it enters a group. Keep the result in that
  group alone, so the input batch never caches completed groups."
  [tails value]
  (if-let [items (take-tail! tails value)]
    (if (seq? items)
      (doall items)
      (into value (IteratorSeq/create items)))
    ;; A memoized seq can still need its reader to realize the tail.
    (if (seq? value) (doall value) (detach-value value))))


(defn detach-replacement
  "A group loses the input batch boundary. Check the replacement while
  draining the same iterator, including any pending sampled prefix."
  [tails field value]
  (if (and (sequential? value) (= :list (:type field)))
    (let [items  (take-tail! tails value)
          values (cond
                   (seq? items) items
                   items (concat value (IteratorSeq/create items))
                   :else value)]
      (if (vector? values)
        (do (reduce-kv (fn [_ i x] (schema/check-string! field i x)) nil values) values)
        (into [] (map-indexed #(schema/check-string! field %1 %2)) values)))
    (schema/check-string! field nil value)))


(defn deferred-cells?
  "A materialized dataset can still contain reader-dependent object cells."
  [dataset]
  (some (fn [column]
          (and (= :object (dtype/elemwise-datatype column))
               (some deferred-list? column)))
        (.values ^Map dataset)))


(defn- detach-column [column replacement]
  ;; Copy references only on the first change. A reader overlay here would
  ;; keep the old column and all the consumed source cells alive.
  (let [n (count column)]
    (loop [i    0
           copy nil]
      (if (< i n)
        (let [v (nth column i)
              x (if replacement
                  (detach-replacement nil replacement v)
                  (detach-value v))]
          (if (identical? x v)
            (recur (inc i) copy)
            (let [a (or copy (object-array column))]
              (aset ^objects a i x)
              (recur (inc i) a))))
        (when copy
          (ds/new-column
           #:tech.v3.dataset{:name            (:name (meta column))
                             :data            copy
                             :metadata        (meta column)
                             :missing         (ds/missing column)
                             :force-datatype? true}))))))


(defn detach-batch
  "Finish dependent cells and check local replacements before an eager
  operation drops the reader and the batch boundary."
  [batch]
  (let [late (some-> (replacement-schema batch)
                     schema/index)]
    ;; TMD exposes the existing column storage through Map.values.
    ;; Leave names and metadata alone on the ordinary scalar path.
    (reduce (fn [out column]
              (let [field (when late (get late (:name (meta column))))
                    check (when (schema/replacement? field) field)]
                (if-let [stable (when (or check (= :object (dtype/elemwise-datatype column)))
                                  (detach-column column check))]
                  (assoc out (:name (meta column)) stable)
                  out)))
            batch
            (.values ^Map batch))))


(defn- sample-list [value budget tails]
  (let [items (RT/iter value)]
    (loop [head  (transient [])
           width 8]
      (let [full? (or (= schema/sample-limit (count head))
                      (and (pos? (count head))
                           (>= width budget)))]
        (if (and (not full?) (.hasNext items))
          (let [item (.next items)]
            (recur (conj! head item)
                   (+ width (long (estimated-bytes item)))))
          ;; Discovery and the write buffer size the same prefix. Keep the
          ;; measurement with its reader until consumption, never on the value.
          (let [prefix (persistent! head)
                tail   (when full?
                         (if (and (seq? value)
                                  (not (identical? tails *writer-tails*)))
                           value
                           items))]
            (when (pos? (count prefix))
              (.put ^IdentityHashMap @tails prefix (ListSample. width tail)))
            prefix))))))


(defn- prepare-sample-row
  "Inference sees only immutable prefixes. The traversal owns any unread items."
  [row remaining tails]
  (if-let [ks (when (map? row)
                (seq (reduce-kv (fn [ks k v] (if (deferred-list? v) (conj ks k) ks)) [] row)))]
    (loop [out  row
           keys ks
           left (- remaining (long (estimated-bytes row)))]
      (let [k      (first keys)
            prefix (sample-list (get row k) left tails)
            out    (assoc out k prefix)]
        (if-let [more (next keys)]
          (recur out more (- left (long (field-bytes @tails prefix))))
          out)))
    row))


(defn- replay-row [original evidence tails]
  ;; Keep memoized cells and stable columns. For single-use cells expose a
  ;; regular persistent sequence that shares its realized tail across reads.
  (reduce-kv (fn [row k prefix]
               (let [value (get original k)]
                 (if (and (vector? prefix)
                          (not (identical? value prefix))
                          (not (or (seq? value) (managed? value))))
                   (assoc row
                     k (if-let [items (take-tail! tails prefix)]
                         (lazy-cat prefix (IteratorSeq/create items))
                         prefix))
                   row)))
             original
             evidence))


(defn- replace-cells [batch changes]
  ;; A sampled batch may have millions of rows. Overlay only the changed
  ;; cells and reuse the original columns, including their missing values.
  (reduce-kv
   (fn [ds k cells]
     (let [column (get batch k)
           data   (dtype/make-reader :object
                                     (count column)
                                     (or (get cells idx) (nth column idx)))]
       ;; Without force-datatype? TMD scans the entire column and opens
       ;; deferred cells belonging to groups the caller may never read.
       (assoc ds
         k (ds/new-column #:tech.v3.dataset{:name            k
                                            :data            data
                                            :metadata        (meta column)
                                            :missing         (ds/missing column)
                                            :force-datatype? true}))))
   batch
   changes))


(defn- changed-cells [changes index original row]
  (reduce-kv (fn [out k v]
               (if (and (sequential? v) (not (identical? v (get original k))))
                 (assoc-in out [k index] v)
                 out))
             changes
             row))


(defn- sample-batch [batch records remaining tails consuming?]
  (let [dataset? (ds/dataset? batch)
        rows     (cond
                   dataset? (ds/rows batch)
                   (coll? batch) batch
                   :else (IteratorSeq/create (RT/iter batch)))
        start    (count records)]
    (loop [rows      rows
           records   records
           remaining remaining
           replay    (cond dataset? {}
                           (vector? batch) batch
                           :else [])]
      (if-let [s (when (and (pos? remaining)
                            (< (count records) schema/sample-limit))
                   (seq rows))]
        (let [original (first s)
              evidence (prepare-sample-row original remaining tails)
              row      (if (or consuming? (identical? original evidence))
                         evidence
                         (replay-row original evidence tails))
              left     (- remaining (long (row-bytes tails evidence)))
              index    (- (count records) start)
              pending? (and (neg? left) (seq records))
              replay   (cond
                         (not (or dataset? (vector? batch))) (conj replay row)
                         (identical? original row) replay
                         dataset? (changed-cells replay index original row)
                         :else (assoc replay index row))]
          (recur (rest s) (if pending? records (conj records evidence)) left replay))
        [records remaining
         (when (or (neg? remaining) (< start (count records)))
           (cond
             dataset? (replace-cells batch replay)
             (vector? batch) replay
             :else (concat replay rows)))]))))


(defn sample-batches
  "Return bounded evidence and replay. A writer or partition reader may
  take ownership of pending cells to drain them once at the destination."
  ([batches]
   (sample-batches batches nil))
  ([batches samples]
   (let [tails (or samples (list-samples))]
     (loop [tail      batches
            records   []
            remaining byte-target
            prepared  []]
       (if-let [s (when (and (pos? remaining) (< (count records) schema/sample-limit)) (seq tail))]
         (let [[sample left batch] (sample-batch (first s) records remaining tails (some? samples))]
           (recur (rest s) sample left (cond-> prepared batch (conj batch))))
         {:records records :batches (concat prepared tail)})))))


(defn buffered-rows!
  "Push bounded vectors to emit! and return the final unflushed rows.
  The first limit may differ from normal batches. Eager flush spills at
  the exact threshold. Otherwise wait for the next row before flushing.
  The optional sample? predicate enables list replay for inferred rows."
  [emit! {:keys [first-limit batch-limit eager? sample?] :or {batch-limit row-limit}} reduce-rows]
  (let [tails  (when sample? (or *writer-tails* (list-samples)))
        limit  (volatile! first-limit)
        bytes  (volatile! 0)
        flush! (fn [rows]
                 (emit! (persistent! rows))
                 (vreset! limit nil)
                 (vreset! bytes 0)
                 (transient []))
        append (fn
                 ([rows] (if (pos? (count rows)) (flush! rows) rows))
                 ([rows row]
                  (let [evidence (if (and @limit sample? (< (count rows) @limit) (< @bytes byte-target) (sample?))
                                   (prepare-sample-row row (- byte-target @bytes) tails)
                                   row)
                        width    (long (row-bytes tails evidence))
                        row      (if (or (identical? evidence row) *writer-tails*)
                                   evidence
                                   (replay-row row evidence tails))
                        rows     (if (and (pos? (count rows))
                                          (or (>= (count rows) (or @limit batch-limit)) (over-budget? @bytes width)))
                                   (flush! rows)
                                   rows)
                        rows     (conj! rows row)]
                    (vswap! bytes + width)
                    (if (and eager? (or (>= (count rows) (or @limit batch-limit)) (> @bytes byte-target)))
                      (flush! rows)
                      rows))))]
    (persistent! (reduce-rows append (transient [])))))


(defn delete-file! [^File file]
  (Files/deleteIfExists (.toPath file)))


(defn open-spill!
  "Create a private file and acquire its writer. collect! owns both until finish."
  [prefix suffix open write!]
  (let [file (File/createTempFile prefix suffix)]
    (on-failure #(delete-file! file)
                #(hash-map :file file :writer (open file) :write! write!))))


(defn collect!
  "Let consume push batches into a lazily opened spill. A first empty batch
  can establish a typed empty file. Return the in-memory result if nothing
  was emitted. Otherwise write any pending rows returned by consume,
  close the writer and transfer the file and its description."
  [open consume]
  (let [opened (volatile! nil)
        emit!  (fn [batch]
                 (let [{:keys [writer write!]} (or @opened (vreset! opened (open batch)))]
                   (when (seq batch)
                     (if (> (count batch) row-limit)
                       (run! #(write! writer %) (partitionv-all row-limit batch))
                       (write! writer batch)))
                   nil))]
    (try
      (let [value (try (call-with-scope
                        (fn [scope]
                          (binding [*cell-owner* scope]
                            (let [pending (consume emit!)]
                              (when (and @opened (seq pending)) (emit! pending))
                              pending))))
                       (catch Throwable t (close-and-rethrow! (:writer @opened) t)))]
        (if-let [spill @opened]
          (do (close! (:writer spill))
              (dissoc spill :writer :write!))
          value))
      (catch Throwable t
        (when-let [file (:file @opened)]
          (throw (close-error t #(delete-file! file))))
        (throw t)))))


(defn chunks
  "Pull bounded vectors from one cursor. A single wide row gets its own batch."
  [^Iterator cursor max-rows]
  (let [tails *writer-tails*]
    (letfn [(step [pending]
              (lazy-seq
               (loop [items   (transient [])
                      n       0
                      bytes   0
                      pending pending]
                 (if (or (= n max-rows)
                         (and (nil? pending)
                              (not (.hasNext cursor))))
                   (when (pos? n)
                     (cons (persistent! items) (step pending)))
                   (let [[row width] (or pending
                                         (let [row (.next cursor)]
                                           [row (row-bytes tails row)]))]
                     (if (and (pos? n)
                              (over-budget? bytes width))
                       (cons (persistent! items) (step [row width]))
                       (recur (conj! items row) (inc n) (+ bytes (long width)) nil)))))))]
      (step nil))))


(defn delete-tree!
  "Remove an owned directory and its contents without following symbolic links."
  [^Path path]
  (when (Files/exists path (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
    (let [visitor (proxy [SimpleFileVisitor] []
                    (visitFile [file _]
                      (Files/deleteIfExists file)
                      FileVisitResult/CONTINUE)
                    (postVisitDirectory [directory error]
                      (when error (throw error))
                      (Files/deleteIfExists directory)
                      FileVisitResult/CONTINUE))]
      (Files/walkFileTree path visitor))))


(defn managed-view
  "Open a fresh reader per traversal. Close readers before releasing owned storage.
  :batch-count is a known count for this handle alone. :closed-error constructs
  a source-specific exception when a new traversal is rejected."
  ([open metadata]
   (managed-view open metadata nil))

  ([open metadata dispose]
   (managed-view open metadata dispose nil))

  ([open metadata dispose {:keys [batch-count closed-error]}]
   (let [readers (resource-scope closed-error)
         _       (when dispose
                   (register! readers dispose))
         [owner close] (owned #(drain! readers nil))]
     (batch-view open (assoc metadata :collet/close close) readers owner batch-count))))


(defn derive-batches
  "Borrow one parent cursor per traversal. Describe projects metadata
  without reading a batch. Prepare builds a batch function for this reader.
  A ::finish function on its metadata runs when the input is exhausted, but
  not when the consumer stops early."
  [source describe prepare]
  (let [project #(describe (dissoc % :collet/close))]
    (managed-view
     (fn []
       (let [^BatchCursor cur (open-scoped-cursor source)
             metadata         (reader-meta cur)
             transform        (prepare metadata)
             finish           (::finish (meta transform))]
         (with-meta
          (reify
            Iterator
            (hasNext [_]
              (or (.hasNext cur)
                  (do (when finish (finish)) false)))
            (next [_] (transform (.next cur)))

            Closeable
            (close [_] (close! cur)))
          (project metadata))))
     (project (meta source)))))
