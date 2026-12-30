(ns collet.actions.queue-test
  (:require
   [clojure.test :refer :all]
   [collet.actions.queue :as sut]
   [collet.arrow :as arrow]
   [collet.core :as collet]
   [collet.stream :as stream]
   [collet.test-fixtures :as tf]
   [cues.queue :as q]
   [tech.v3.dataset :as ds]))


(use-fixtures :once (tf/instrument! 'collet.actions.queue))


(deftest managed-rows-close-on-append-failure
  (let [events (atom [])
        error  (ex-info "append failed" {})
        input  (stream/managed-seq (tf/tracked-reader events [{:id 1} {:id 2}]) {} nil)]
    (try
      (with-redefs [q/write (fn [_ _] (throw error))]
        (is (identical? error
                        (try (sut/write-into-queue {:input input :queue-name :review})
                             (catch Throwable t t))))
        (is (= [:open :read :close] @events)))
      (finally (stream/close! input)))))


(deftest write-into-queue-test
  (testing "writing into a queue"
    (let [input    [{:a 1 :b 2} {:a 3 :b 4}]
          queue    (q/queue :write-test
                            {:queue-path "./tmp/queues"
                             :roll-cycle :fast-daily})
          appender (q/appender queue)
          tailer   (q/tailer queue)]

      (sut/write-into-queue
       {:input         input
        :queue-name    :write-test
        ::sut/appender appender})

      (is (= {:a 1 :b 2} (q/read tailer)))
      (is (= {:a 3 :b 4} (q/read tailer)))
      (is (nil? (q/read tailer)))

      (sut/write-into-queue
       {:input         (ds/->dataset [{:a 5 :b 6} {:a 7 :b 8}])
        :queue-name    :write-test
        ::sut/appender appender})

      (is (= {:a 5 :b 6} (q/read tailer)))
      (is (= {:a 7 :b 8} (q/read tailer)))

      (sut/write-into-queue
       {:input         (seq [(ds/->dataset [{:a 9 :b 10} {:a 11 :b 12}])
                             (ds/->dataset [{:a 13 :b 14} {:a 15 :b 16}])])
        :queue-name    :write-test
        ::sut/appender appender})

      (is (= {:a 9 :b 10} (q/read tailer)))
      (is (= {:a 11 :b 12} (q/read tailer)))
      (is (= {:a 13 :b 14} (q/read tailer)))
      (is (= {:a 15 :b 16} (q/read tailer)))
      (is (nil? (q/read tailer)))

      (q/delete-queue! queue true))))


(deftest pipeline-queue-action
  (testing "pipeline queue action. writing multiple messages"
    (let [pipeline (collet/compile-pipeline
                    {:name  :queue-sink-test
                     :tasks [{:name    :write-messages
                              :actions [{:name   :queue-action
                                         :type   :collet.actions.queue/enqueue
                                         :params {:input      [{:a 1 :b 2} {:a 3 :b 4} {:a 5 :b 6}]
                                                  :queue-name :pipeline-queue-test}}]}]})]

      (tf/run-pipeline! pipeline {})

      (let [queue  (q/queue :pipeline-queue-test {:queue-path "tmp/queues" :roll-cycle :fast-daily})
            tailer (q/tailer queue)]

        (is (= {:a 1 :b 2} (q/read tailer)))
        (is (= {:a 3 :b 4} (q/read tailer)))
        (is (= {:a 5 :b 6} (q/read tailer)))
        (is (nil? (q/read tailer)))

        (q/delete-queue! queue true))))

  (testing "pipeline queue action. writing a single message"
    (let [pipeline (collet/compile-pipeline
                    {:name  :queue-sink-test
                     :tasks [{:name    :write-messages
                              :actions [{:name   :queue-action
                                         :type   :collet.actions.queue/enqueue
                                         :params {:input      {:a 1 :b 2}
                                                  :queue-name :pipeline-queue-test}}]}]})]

      (tf/run-pipeline! pipeline {})

      (let [queue  (q/queue :pipeline-queue-test {:queue-path "tmp/queues" :roll-cycle :fast-daily})
            tailer (q/tailer queue)]

        (is (= {:a 1 :b 2} (q/read tailer)))
        (is (nil? (q/read tailer)))

        (q/delete-queue! queue true)))))


(deftest queue-visits-messages-once
  (doseq [items [[{:id 2} {:id 1}]
                 [(ds/->dataset []) (ds/->dataset {:id [2 1]})]
                 []]]
    (let [opens    (atom 0)
          messages (atom [])]
      (with-redefs [q/write (fn [_ message] (swap! messages conj message))]
        (sut/write-into-queue {:input (tf/counted-input opens items) :queue-name :sink}))
      (is (= (if (seq items) [{:id 2} {:id 1}] []) @messages))
      (is (= 1 @opens)))))


(deftest queue-borrows-one-reader-and-stops-at-first-failed-write
  (doseq [fail? [false true]]
    (stream/with-resources
     (let [events  (atom [])
           batches (mapv #(ds/->dataset {:id [%]}) (range 6))
           input   (stream/managed-view (tf/tracked-reader events batches) {} #(swap! events conj :dispose))
           enqueue #(sut/write-into-queue {:input input :queue-name :sink})]
       (with-redefs [q/write (fn [_ message]
                               (swap! events conj (:id message))
                               (when fail? (throw (ex-info "Write failed" {}))))]
         (if fail?
           (is (thrown-with-msg? Exception #"Write failed" (enqueue)))
           (enqueue)))
       (is (= (if fail?
                [:open :read 0 :close]
                [:open :read 0 :read 1 :read 2 :read 3 :read 4 :read 5 :close])
              @events))
       (is (= 6 (count input)))))))


(deftest queue-rejects-non-map-messages
  (with-redefs [q/write (fn [_ _] (is false "Invalid message was published"))]
    (is (thrown? Exception (sut/write-into-queue {:input [42] :queue-name :sink})))))


(deftest queue-stops-at-a-late-failure-across-absent-batches
  (let [events (atom [])
        input  (stream/view (tf/tracked-reader events
                                               [nil (ds/->dataset {:id [1 2]}) nil
                                                (ds/->dataset {:id [3 4]}) (ds/->dataset {:id [5]})])
                            {})]
    (with-redefs [q/write (fn [_ {:keys [id]}]
                            (swap! events conj id)
                            (when (= id 3) (throw (ex-info "full" {}))))]
      (is (thrown-with-msg? Exception #"full" (sut/write-into-queue {:input input :queue-name :sink})))
      (is (= [:open :read :read 1 2 :read :read 3 :close] @events)))))


(deftest stored-batches-reach-the-queue-as-logical-messages
  (let [file    (java.io.File/createTempFile "queue-stored-" ".arrow")
        columns {:version 1
                 :fields  [{:key :user/id :name "user_id" :type :int64}
                           {:key :label :name "label" :type :string}
                           {:key :uid :name "uid" :type :uuid}
                           {:key :at :name "at" :type :local-date-time}
                           {:key :took :name "took" :type :duration}]}
        rows    [{:user/id 1
                  :label   "ada"
                  :uid     (random-uuid)
                  :at      (java.time.LocalDateTime/parse "2024-01-01T10:00:00")
                  :took    (java.time.Duration/ofSeconds 5)}
                 {:user/id 2 :label nil :uid nil :at nil :took nil}]
        queue   (q/queue :stored-test {:queue-path "./tmp/queues" :roll-cycle :fast-daily})
        tailer  (q/tailer queue)
        clean   (fn [row] (into {} (filter (comp some? val)) row))]
    (try
      (with-open [writer ^java.io.Closeable (arrow/make-writer file columns)]
        (run! #(arrow/write writer [%]) rows))
      (sut/write-into-queue {:input         (arrow/read-dataset file columns)
                             :queue-name    :stored-test
                             ::sut/appender (q/appender queue)})
      (is (= (map clean rows) [(clean (q/read tailer)) (clean (q/read tailer))]))
      (finally
       (q/delete-queue! queue true)
       (.delete file)))))
