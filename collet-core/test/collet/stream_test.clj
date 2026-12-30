(ns collet.stream-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [collet.actions.slicer :as slicer]
            [collet.stream :as stream]
            [tech.v3.dataset :as ds]))


(defn- caught [f]
  (try (f) nil (catch Throwable t t)))


;; Hold the fake readers' lifetime anchors through each test. Release is
;; asserted deterministically, independently of GC timing.
(def ^:dynamic *anchors* nil)


(use-fixtures :each (fn [test] (binding [*anchors* (atom [])] (test))))


(defn- acquire! [release]
  (let [[anchor close] (stream/owned release)]
    (swap! *anchors* conj anchor)
    close))


(defn- record! [events tag]
  (acquire! #(swap! events conj tag)))


(deftest scopes-unwind-every-acquisition
  (let [events  (atom [])
        body    (ex-info "body" {})
        failure (caught
                 #(stream/with-resources
                   (doseq [i (range 16)]
                     (acquire! (fn []
                                 (swap! events conj i)
                                 (when (#{3 12} i) (throw (ex-info (str i) {}))))))
                   (throw body)))]
    (is (identical? body failure))
    (is (= ["12" "3"] (mapv ex-message (.getSuppressed ^Throwable failure))))
    (is (= (reverse (range 16)) @events))))


(deftest failed-open-releases-partially-acquired-readers
  (let [events (atom [])
        source (stream/managed-view
                #(do (record! events :first)
                     (record! events :second)
                     (throw (ex-info "open failed" {})))
                {}
                #(swap! events conj :dispose))]
    (is (thrown-with-msg? Exception #"open failed" (seq source)))
    (is (= [:second :first] @events))
    ((:collet/close (meta source)))
    (is (= [:second :first :dispose] @events))))


(deftest borrowed-traversals-keep-cells-readable-until-scope-exit
  (doseq [source-kind [:view :managed :nested]
          method      [:seq :iterator :reduce :reduce-init :into :eduction :early]]
    (let [events (atom [])
          cell   (eduction (map (fn [_] (if (some #{:close} @events) :expired :read))) [1])
          batch  (ds/->dataset [{:tags cell}])
          open   (fn [] (swap! events conj :open) [batch])
          close  #(swap! events conj :close)
          source (case source-kind
                   :view (stream/view #(with-meta (open) {:collet/close close}) {})
                   :managed (stream/managed-seq open {:ds-seq true} close)
                   :nested (stream/view #(stream/managed-seq open {} close) {}))]
      (stream/with-cursor [cur source]
        (let [item (case method
                     :seq (first (doall (seq cur)))
                     :iterator (first (doall (iterator-seq cur)))
                     :reduce (reduce (fn [_ v] v) cur)
                     :reduce-init (reduce (fn [_ v] v) nil cur)
                     :into (first (into [] cur))
                     :eduction (first (into [] (eduction (map identity) cur)))
                     :early (reduce (fn [_ v] (reduced v)) nil cur))]
          (swap! events conj (first (:tags (first (ds/rows item)))))))
      (is (= [:open :read :close] @events) [source-kind method]))))


(deftest borrowing-an-open-cursor-does-not-transfer-ownership
  (let [events (atom [])
        source (stream/view #(with-meta [1 2 3] {:collet/close (fn [] (swap! events conj :close))}) {})]
    (stream/with-cursor [cur source]
      (is (= 1 (stream/reduce-batches (fn [_ x] (reduced x)) nil cur)))
      (is (= 2 (stream/with-cursor [child cur] (first child))))
      (is (= [3] (into [] cur)))
      (is (empty? @events)))
    (is (= [:close] @events))))


(deftest consuming-an-input-does-not-acquire-its-output
  (doseq [consume [(fn [f] (stream/with-cursor [cur [1]] (f (first cur))))
                   (fn [f] (stream/collect! nil (fn [_] (f 1))))]]
    (let [events (atom [])]
      (stream/with-resources
       (let [result (consume #(stream/managed-seq (constantly [%]) {} (fn [] (swap! events conj :close))))]
         (is (empty? @events))
         (is (= 1 (first result)))))
      (is (= [:close] @events)))))


(deftest managed-values-register-on-consumption-and-unregister-on-close
  (let [closed     (atom 0)
        make-input #(stream/managed-seq (constantly [1 2]) {} (fn [] (swap! closed inc)))
        inputs     (vec (repeatedly 33 make-input))]
    (try
      (stream/with-resources
       (doseq [xs (rest inputs)]
         (is (= [1 2] (vec (seq xs))))
         (is (empty? @stream/*resources*)))
       (is (= 1 (first (first inputs))))
       (is (= 1 (count @stream/*resources*)))
       (is (= 32 @closed)))
      (is (= 33 @closed))
      (finally (run! stream/close! inputs)))))


(deftest managed-reductions-own-each-traversal
  (let [events (atom [])
        source (stream/managed-view
                #(do (swap! events conj :open)
                     (record! events :reader)
                     (list :first :second))
                {}
                #(swap! events conj :dispose))]
    (is (= :first (reduce (fn [_ x] (reduced x)) nil source)))
    (is (= [:open :reader] @events))
    (is (thrown-with-msg? Exception #"consumer" (reduce (fn [_ _] (throw (ex-info "consumer" {}))) nil source)))
    (is (= [:open :reader :open :reader] @events))
    (is (= 2 (count source)))
    (is (= [:open :reader :open :reader :open :reader] @events))
    (dotimes [_ 2] ((:collet/close (meta source))))
    (is (= [:open :reader :open :reader :open :reader :dispose] @events))))


(deftest lazy-acquisitions-use-the-traversal-scope
  (let [events (atom [])
        source (stream/managed-view
                #(lazy-seq
                  (record! events :first)
                  (cons 1 (lazy-seq (record! events :second) (list 2))))
                {}
                #(swap! events conj :dispose))]
    (is (= [1 2] (vec source)))
    (is (= [:second :first] @events))
    ((:collet/close (meta source)))
    (is (= [:second :first :dispose] @events))))


(deftest managed-close-unregisters-and-keeps-going-on-error
  (let [events (atom [])
        error  (ex-info "close failed" {})]
    (stream/with-resources
     (let [source (stream/managed-view
                   #(do (record! events :reader)
                        (acquire! (fn [] (swap! events conj :failure) (throw error)))
                        (list 1 2))
                   {}
                   #(swap! events conj :dispose))
           close  (:collet/close (meta source))]
       (is (= 1 (first source)))
       (is (identical? error (caught close)))
       (is (= [:failure :reader :dispose] @events))
       (is (empty? @stream/*resources*))
       (close)))))


(def description {:version 1 :fields [{:key :id :name "id" :type :int64}]})


(defn- typed [ids]
  (vary-meta (ds/->dataset {:id ids}) assoc :collet.schema/schema description))


(deftest cursor-discovers-and-replays-one-pending-batch
  (let [empty-batch (ds/select-rows (typed [1]) [])
        events      (atom [])
        source      (stream/managed-view
                     #(do (swap! events conj :open)
                          (record! events :reader)
                          (lazy-seq
                           (swap! events conj :one)
                           (cons empty-batch (lazy-seq (swap! events conj :two) (list (typed [2]))))))
                     {})]
    (is (nil? (stream/schema source)))
    (is (string? (pr-str source)))
    (is (empty? @events))
    (stream/with-cursor [cur source]
      (is (empty? @events))
      (is (= description (stream/schema cur) (stream/schema cur)))
      (is (= [:open :one] @events))
      (is (= [0 1] (stream/reduce-batches (fn [acc batch] (conj acc (ds/row-count batch))) [] cur)))
      (is (= [:open :one :two] @events)))
    (is (= [:open :one :two :reader] @events))
    (stream/close! source)))


(deftest known-empty-single-and-iterable-inputs
  (let [calls  (atom 0)
        source (stream/managed-view #(do (swap! calls inc) []) (stream/declared-meta description))
        batch  (typed [1 2])]
    (stream/with-cursor [cur source]
      (is (= description (stream/schema cur)))
      (is (zero? @calls))
      (is (= [] (stream/reduce-batches conj [] cur))))
    (is (= 1 @calls))
    (stream/close! source)
    (doseq [input [batch [batch] (list batch) (.iterator ^Iterable [batch])]]
      (is (= [batch] (stream/reduce-batches conj [] input))))
    (let [opens  (atom 0)
          single (reify
                  Iterable
                  (iterator [_]
                    (when (> (swap! opens inc) 1) (throw (ex-info "reopened" {})))
                    (.iterator ^Iterable [batch batch])))]
      (stream/with-cursor [cur single]
        (is (= description (stream/schema cur)))
        (is (= [batch batch] (stream/reduce-batches conj [] cur))))
      (is (= 1 @opens)))))


(deftest derived-pulls-own-resources-even-on-a-materialized-parent
  (stream/with-resources
   (let [events  (atom [])
         source  [(typed [1]) (typed [2])]
         derived (stream/derive-batches
                  source
                  identity
                  (fn [_]
                    (fn [batch]
                      (let [id (first (:id batch))]
                        (record! events id)
                        (when (= 2 id) (throw (ex-info "transform" {})))
                        batch))))]
     (is (empty? @events))
     (is (= (first source) (reduce (fn [_ batch] (reduced batch)) nil derived)))
     (is (= [1] @events))
     (is (thrown-with-msg? Exception #"transform" (into [] derived)))
     (is (= [1 2 1] @events))
     (stream/close! derived)
     (is (= [1 2 1] @events)))))


(deftest borrowed-source-and-surviving-tails
  (let [events (atom [])
        source (stream/managed-view
                #(do (record! events :reader) (list (typed [1]) (typed [2]) (typed [3])))
                {:rows-count 3}
                #(swap! events conj :dispose))
        child  (stream/derive-batches source #(dissoc % :rows-count) (constantly identity))
        tail   (rest source)
        cur    (.iterator ^Iterable child)]
    (is (nil? (:rows-count (meta child))))
    (is (= description (stream/schema cur)))
    (is (= [1] (vec (:id (.next cur)))))
    (stream/close! child)
    (is (= [:reader] @events))
    (is (false? (.hasNext cur)))
    (is (thrown-with-msg? Exception #"closed" (seq child)))
    (is (= [2 3] (mapv :id (stream/rows tail))))
    (is (= [:reader :reader] @events))
    (is (= 3 (count source)))
    (stream/close! source)
    (stream/close! source)
    (is (= [:reader :reader :reader :dispose] @events))))


(deftest failures-and-scope-exit-close-readers
  (let [events (atom [])
        source (stream/managed-view
                #(do (record! events :reader) (list (typed [1]) (typed [2])))
                {}
                #(swap! events conj :dispose))
        mapped (stream/derive-batches source identity (constantly (fn [_] (throw (ex-info "transform" {})))))]
    (is (thrown-with-msg? Exception #"transform" (first mapped)))
    (is (= [:reader] @events))
    (stream/with-resources (first source))
    (is (= [:reader :reader] @events))
    (stream/with-cursor [cur source]
      (is (.hasNext ^java.util.Iterator cur)))
    (is (= [:reader :reader :reader] @events))
    (stream/close! mapped)
    (stream/close! source)
    (is (= :dispose (last @events)))))


(deftest close-waits-for-open-and-refuses-new-traversals
  (let [events  (atom [])
        opening (promise)
        proceed (promise)
        source  (stream/managed-view
                 #(do (deliver opening true)
                      (deref proceed 5000 nil)
                      (record! events :reader)
                      (list 1))
                 {}
                 #(swap! events conj :dispose))
        worker  (future (first source))]
    (try
      (is (= true (deref opening 3000 ::timeout)))
      (let [closing  (future (stream/close! source))
            rejected (future (loop []
                               (if (caught (fn [] (stream/close! (stream/open-cursor source))))
                                 :closed
                                 (do (Thread/sleep 1) (recur)))))]
        (try
          (is (= :closed (deref rejected 3000 ::timeout)))
          (is (not (realized? closing)))
          (is (empty? @events))
          (finally (deliver proceed true) (future-cancel rejected)))
        (is (not= ::timeout (deref closing 3000 ::timeout)))
        (is (= 1 (deref worker 3000 ::timeout)))
        (is (= [:reader :dispose] @events)))
      (finally (deliver proceed true) (stream/close! source)))))


(deftest reader-metadata-needs-no-batch-read
  (let [events (atom [])
        batch  (typed [1 2])
        source (stream/managed-view
                #(with-meta
                   (reify
                    Iterable
                    (iterator [_]
                      (swap! events conj :iterator)
                      (.iterator ^Iterable [batch])))
                   {:collet.schema/schema description
                    :collet/close         (fn [] (swap! events conj :closed))})
                {})]
    (stream/with-cursor [cur source]
      (is (= description (stream/schema cur)))
      (is (empty? @events))
      (is (= [1 2] (mapv :id (stream/rows cur)))))
    (is (= [:iterator :closed] @events))
    (stream/close! source)))


(deftest reduction-without-initial-value-closes-early
  (let [events (atom [])
        source (stream/managed-view
                #(do (record! events :reader) [1 2 3])
                {})]
    (is (= 3 (reduce (fn [a b] (reduced (+ a b))) source)))
    (is (= [:reader] @events))
    (stream/close! source)))


(deftest processing-failure-keeps-cleanup-as-suppressed
  (let [primary (ex-info "processing" {})
        cleanup (ex-info "cleanup" {})
        source  (stream/managed-view
                 #(with-meta [1 2] {:collet/close (fn [] (throw cleanup))})
                 {})
        error   (caught #(stream/reduce-batches (fn [_ _] (throw primary)) nil source))]
    (is (identical? primary error))
    (is (= [cleanup] (vec (.getSuppressed ^Throwable error))))
    (stream/close! source)))


(deftest interrupted-traversal-unwinds-before-disposal
  (let [events (atom [])
        source (stream/managed-view #(do (record! events :closed) [1 2 3])
                                    {}
                                    #(swap! events conj :disposed))
        worker (future
                (try (caught #(stream/reduce-batches
                               (fn [_ batch]
                                 (swap! events conj batch)
                                 (.interrupt (Thread/currentThread)))
                               nil
                               source))
                     (finally (Thread/interrupted))))]
    (is (instance? InterruptedException (deref worker 3000 ::timeout)))
    (is (= [1 :closed] @events))
    (stream/close! source)
    (is (= [1 :closed :disposed] @events))))


(deftest derived-batches-propagate-only-the-new-shape
  (let [input   (vary-meta (typed [1]) assoc :rows-count 1 :name :input)
        source  (stream/managed-view #(list input) (stream/declared-meta description))
        changed (slicer/do-select source {:columns [:id] :rows [0]})
        unknown (slicer/do-map-with source {:with (fn [_] {:other 2})})]
    (is (= description (stream/schema changed)))
    (is (nil? (stream/schema unknown)))
    (stream/with-resources
     (let [batch (first changed)]
       (is (= description (stream/schema batch)))
       (is (= :input (:name (meta batch))))
       (is (nil? (:rows-count (meta batch)))))
     (is (= [:id :other] (mapv :key (:fields (stream/schema (first unknown)))))))
    (run! stream/close! [changed unknown source])))


(deftest raw-cursor-reduction-and-late-reader-failure
  (let [events (atom [])
        source (stream/managed-view
                #(do (record! events :reader)
                     (lazy-seq
                      (cons :first (lazy-seq (throw (ex-info "late read" {}))))))
                {})]
    (is (= :first (reduce (fn [_ x] (reduced x)) nil (stream/open-cursor source))))
    (is (= [:reader] @events))
    (is (thrown-with-msg? Exception #"late read" (doall (seq source))))
    (is (= [:reader :reader] @events))
    (stream/close! source)))


(deftest opened-reader-is-registered-before-iterator-creation
  (let [events (atom [])
        source (stream/managed-view
                #(with-meta
                   (reify
                    Iterable
                    (iterator [_] (throw (ex-info "iterator" {}))))
                   {:collet/close (fn [] (swap! events conj :reader))})
                {})]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"iterator" (seq source)))
    (is (= [:reader] @events))
    (stream/close! source)))


(deftest late-registration-cannot-escape-a-finished-task
  (let [scope  (stream/with-resources stream/*resources*)
        events (atom [])]
    (binding [stream/*resources* scope]
      (is (thrown-with-msg? Exception #"closed" (record! events :released))))
    (is (= [:released] @events))
    (is (empty? @scope))))


(deftest mapped-cursors-inherit-schema-from-the-open-reader
  (doseq [batches [[] [(ds/->dataset {:id [1]})]]]
    (let [events (atom [])
          source (stream/managed-view
                  (fn []
                    (swap! events conj :open)
                    (with-meta batches
                               (assoc (stream/declared-meta description)
                                 :collet/close #(swap! events conj :close))))
                  {})
          child  (slicer/do-select source {:columns [:id]})]
      (try
        (is (nil? (stream/schema child)))
        (is (empty? @events))
        (stream/with-cursor [cur child]
          (is (= description (stream/schema cur) (stream/schema cur)))
          (is (= [:open] @events))
          (is (= (mapv (constantly description) batches)
                 (stream/reduce-batches (fn [seen b] (conj seen (stream/schema b))) [] cur))))
        (is (= [:open :close] @events))
        (finally (stream/close! child) (stream/close! source))))))


(deftest schema-lookup-never-scans-past-an-untyped-batch
  (let [seen    (atom [])
        batches (lazy-seq
                 (swap! seen conj 1)
                 (cons (ds/->dataset {:id [1]})
                       (lazy-seq (swap! seen conj 2) (list (typed [2])))))]
    (stream/with-cursor [cur batches]
      (is (nil? (stream/schema cur)))
      (is (= [1] (vec (:id (.next cur)))))
      (is (nil? (stream/schema cur)))
      (is (= [1] @seen))
      (is (= [2] (vec (:id (.next cur)))))
      (is (= description (stream/schema cur))))))


(deftest registration-racing-task-close-releases-every-resource-once
  (let [events  (atom [])
        start   (promise)
        workers (stream/with-resources
                 (let [workers (mapv (fn [id]
                                       (future
                                        (deref start 3000 nil)
                                        (try (record! events id)
                                             (catch clojure.lang.ExceptionInfo e
                                               (when-not (= "Dataset handle is closed." (ex-message e))
                                                 (throw e))))))
                                     (range 16))]
                   (deliver start true)
                   workers))]
    (doseq [worker workers]
      (is (not= ::timeout (deref worker 3000 ::timeout))))
    (is (= (range 16) (sort @events)))))


(deftest managed-count-does-not-open-a-reader-or-propagate-to-other-views
  (doseq [n [0 3]]
    (stream/with-resources
     (let [opens  (atom 0)
           source (stream/managed-view #(do (swap! opens inc) (mapv (fn [id] (typed [id])) (range n)))
                                       {}
                                       nil
                                       {:batch-count n})
           child  (stream/derive-batches source identity (constantly identity))]
       (is (= n (count source)))
       (is (zero? @opens))
       (is (= n (count child)))
       (is (= 1 @opens))
       (stream/close! source)
       (is (= n (count source)))
       (is (thrown-with-msg? Exception #"closed" (stream/open-cursor source)))))))


(deftest reader-stack-unwinds-on-setup-and-release-failures
  (let [events   (atom [])
        primary  (ex-info "open" {})
        failure  (ex-info "close" {})
        resource (fn [id]
                   (reify
                    java.io.Closeable
                    (close [_]
                      (swap! events conj id)
                      (when (= id :second) (throw failure)))))
        build    (fn [own! close!]
                   (own! (resource :first))
                   (own! (resource :second))
                   (own! (resource :last))
                   close!)]
    (is (identical? primary
                    (caught #(stream/open-resources
                              (fn [own! close!]
                                (build own! close!)
                                (throw primary))))))
    (is (= [:last :second :first] @events))
    (is (= [failure] (vec (.getSuppressed ^Throwable primary))))
    (reset! events [])
    (let [close! (stream/open-resources build)]
      (is (identical? failure (caught close!)))
      (is (nil? (close!)))
      (is (= [:last :second :first] @events)))))


(deftest discovery-skips-absent-and-shapeless-prefixes-once
  (let [events (atom [])
        head   (with-meta (ds/->dataset {:id [1]}) (stream/declared-meta description))
        source (stream/view #(with-meta
                               (concat [nil [] (eduction identity []) (ds/->dataset [])
                                        (ds/new-dataset [(ds/new-column :id (long-array 0))]) head]
                                       (lazy-seq (swap! events conj :tail) [head]))
                               {:collet/close (fn [] (swap! events conj :close))})
                            {})]
    (stream/with-cursor [cur source]
      (let [{:keys [columns physical? batches]} (stream/discover-batches cur)]
        (is (= description columns))
        (is physical?)
        (is (empty? @events))
        (is (= [1 1] (mapv :id (stream/rows batches))))))
    (is (= [:tail :close] @events))))


(deftest discovery-keeps-source-count-and-reader-schema-together
  (doseq [[outer inner] [[{:rows-count 7} (stream/declared-meta description)]
                         [(stream/declared-meta description) {:rows-count 7}]
                         [{:rows-count 7} {:rows-count 99}]]]
    (stream/with-cursor [cur (stream/view #(with-meta [] inner) outer)]
      (let [{:keys [columns physical? rows-count]} (stream/discover-batches cur)]
        (is (= 7 rows-count))
        (when (or (:collet.schema/schema outer) (:collet.schema/schema inner))
          (is (= description columns))
          (is physical?))))))


(deftest single-use-readers-open-on-demand-and-own-their-close
  (doseq [mode [:unopened :early :throw :eof]]
    (let [events (atom [])
          input  (stream/managed-seq
                  #(do (swap! events conj :open)
                       (with-meta [1 2] {:collet/close (fn [] (swap! events conj :reader))}))
                  {:source :test}
                  #(swap! events conj :storage))]
      (try
        (is (= :test (:source (meta input))))
        (is (empty? @events))
        (case mode
          :unopened (stream/close! (stream/open-cursor input))
          :early (is (= 1 (stream/reduce-batches (fn [_ x] (reduced x)) nil input)))
          :throw (is (thrown-with-msg? Exception
                                       #"stop"
                                       (stream/reduce-batches (fn [_ _] (throw (ex-info "stop" {}))) nil input)))
          :eof (is (= [1 2] (stream/reduce-batches conj [] input))))
        (is (= (if (= mode :unopened) [:storage] [:open :reader :storage]) @events) (name mode))
        (finally (stream/close! input))))))


(deftest raw-closeable-cursors-own-the-reader-before-first-pull
  (doseq [mode [:unopened :interrupted :early :eof]]
    (let [events (atom [])
          it     (.iterator [1 2])
          input  (reify
                  java.util.Iterator
                  (hasNext [_] (.hasNext it))
                  (next [_] (swap! events conj :pull) (.next it))

                  java.io.Closeable
                  (close [_] (swap! events conj :close)))
          cur    (stream/open-cursor input)]
      (try
        (case mode
          :unopened nil
          :interrupted (try (.interrupt (Thread/currentThread))
                            (is (thrown? InterruptedException (.hasNext cur)))
                            (finally (Thread/interrupted)))
          :early (is (= 1 (.next cur)))
          :eof (is (= [1 2] (reduce conj [] cur))))
        (finally (stream/close! cur) (stream/close! cur)))
      (is (= (case mode
               :early [:pull :close]
               :eof [:pull :pull :close]
               [:close])
             @events)
          (name mode)))))


(deftest managed-reduce-closes-on-short-circuit-and-failure
  (doseq [init? [true false]
          fail? [true false]]
    (let [events  (atom [])
          primary (ex-info "consumer" {})
          cleanup (ex-info "cleanup" {})
          rows    (stream/managed-seq
                   #(with-meta [1 2 3] {:collet/close (fn [] (swap! events conj :reader))})
                   {}
                   #(do (swap! events conj :storage) (when fail? (throw cleanup))))
          f       (fn [_ x] (if fail? (throw primary) (reduced x)))
          run     #(if init? (reduce f nil rows) (reduce f (with-meta rows {})))]
      (try
        (if fail?
          (do (is (identical? primary (caught run)))
              (is (= [cleanup] (vec (.getSuppressed primary)))))
          (is (= (if init? 1 2) (run))))
        (is (= [:reader :storage] @events))
        (finally (caught #(stream/close! rows)))))))


(deftest managed-java-equality-is-symmetric
  (let [opens  (atom 0)
        rows   (stream/managed-seq #(do (swap! opens inc) [1 2]) {} (fn []))
        items  (java.util.ArrayList. [1 2])
        ed     (eduction (map identity) [1 2])
        lookup (fn [k query] (.get (doto (java.util.HashMap.) (.put k :value)) query))]
    (try
      (is (false? (.equals items rows)))
      (is (false? (.equals rows items)))
      (is (false? (.equals ed rows)))
      (is (false? (.equals rows ed)))
      (is (zero? @opens))
      (is (= (lookup rows items) (lookup items rows) nil))
      (is (= :value (lookup '(1 2) rows) (lookup rows '(1 2))))
      (is (= :value (lookup [1 2] rows) (lookup rows [1 2])))
      (finally (stream/close! rows)))))


(deftest managed-values-preserve-nils-and-scoped-batches-defer-close
  (let [closes (atom 0)
        input  (with-meta [1 nil 2] {:collet/close #(swap! closes inc)})]
    (is (= [1 nil 2] (vec (stream/managed-seq (constantly input) {} nil))))
    (is (= 1 @closes))
    (is (= [1 2] (vec (seq (stream/open-cursor input)))))
    (is (= 2 @closes))
    (stream/with-cursor [cur input]
      (is (= [1 2] (vec (seq cur))))
      (is (= 2 @closes)))
    (is (= 3 @closes))))


(deftest managed-sequential-equality-agrees-with-hashing
  (let [opens (atom 0)
        rows  (stream/managed-seq #(do (swap! opens inc) [1 2]) {} (fn []))
        copy  (vary-meta rows assoc :source :test)]
    (is (.equals rows rows))
    (is (zero? @opens))
    (is (= rows [1 2] copy))
    (is (.equals rows [1 2]))
    (is (= (hash [1 2]) (hash rows)))
    (is (= (.hashCode [1 2]) (.hashCode rows)))
    (is (= :found (get (hash-map rows :found) [1 2])))
    (is (contains? #{[1 2]} rows))
    (is (= 3 (reduce + rows) (reduce + 0 copy)))
    (is (= 1 @opens))))


(deftest raw-close-hooks-run-once-and-preserve-the-primary-error
  (let [primary (ex-info "transform" {})
        cleanup (ex-info "cleanup" {})
        calls   (atom 0)
        source  (with-meta [1 2] {:collet/close #(do (swap! calls inc) (throw cleanup))})]
    (is (identical? primary (caught #(stream/reduce-batches (fn [_ _] (throw primary)) nil source))))
    (is (= [cleanup] (vec (.getSuppressed ^Throwable primary))))
    (is (= 1 @calls))))
