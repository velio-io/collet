(ns collet.core-test
  (:require
   [clojure.test :refer :all]
   [collet.actions.mapper :as mapper]
   [collet.actions.slicer :as slicer]
   [collet.arrow :as arrow]
   [collet.core :as sut]
   [collet.schema :as schema]
   [collet.stream :as stream]
   [collet.test-fixtures :as tf]
   [collet.utils :as utils]
   [tech.v3.dataset :as ds])
  (:import [java.lang.ref Reference]
           [java.util.concurrent Executors RejectedExecutionException ThreadFactory]))


(use-fixtures :once (tf/instrument! 'collet.core))


(deftest action-params-test
  (testing "Params compilation"
    (let [compiled-params (sut/compile-action-params
                           {:params    '[param1 {:p2 param2} [1 2 state1]]
                            :selectors '{param1 [:config :param1]
                                         param2 [:config :param2]
                                         state1 [:state :some-action :state1]}}
                           {:config {:param1 "value1"
                                     :param2 "value2"}
                            :state  {:some-action {:state1 "state-value"}}}
                           (utils/eval-ctx))]
      (is (= compiled-params
             ["value1" {:p2 "value2"} [1 2 "state-value"]])))

    (testing "Params could be a map as well"
      (let [compiled-params (sut/compile-action-params
                             {:params    '{:p1 param1
                                           :p2 param2
                                           :p3 [1 2 state1]}
                              :selectors '{param1 [:config :param1]
                                           param2 [:config :param2]
                                           state1 [:state :some-action :state1]}}
                             {:config {:param1 "value1"
                                       :param2 "value2"}
                              :state  {:some-action {:state1 "state-value"}}}
                             (utils/eval-ctx))]
        (is (= compiled-params
               {:p1 "value1"
                :p2 "value2"
                :p3 [1 2 "state-value"]}))))))


(deftest action-params-data-mode-test
  (let [spec {:collet/params-mode :data
              :params             '{:query {:select [?s]
                                            :where  [[?s :ex/score ?score]
                                                     [:filter (> ?score threshold)]]}}
              :selectors          '{threshold [:config :threshold]}}]
    (is (= '{:query {:select [?s]
                     :where  [[?s :ex/score ?score]
                              [:filter (> ?score 0.5)]]}}
           (sut/compile-action-params spec {:config {:threshold 0.5} :state {}} (utils/eval-ctx)))))
  (is (= {:value 3}
         (sut/compile-action-params {:params '{:value (+ 1 2)}}
                                    {:config {} :state {}}
                                    (utils/eval-ctx)))))


(deftest action-params-resolve-selectors-in-expanded-forms
  (let [spec {:params    '{:name (symbol "n")
                           :data (quote {n [unknown missing disabled alias]})
                           :form (list (quote +) (quote n) 1)}
              :selectors '{n [:config :n] missing [:config :missing] disabled [:config :disabled] alias [:config :alias]}}]
    (is (= '{:name 42 :data {42 [unknown nil false n]} :form (+ 42 1)}
           (sut/compile-action-params spec
                                      (sut/->context '{:n 42 :disabled false :alias n})
                                      (utils/eval-ctx))))))


(deftest action-parameter-forms-preserve-runtime-values
  (let [dataset   (ds/->dataset [{:id 42}])
        consumed? (atom false)
        batches   (lazy-seq (reset! consumed? true) (list dataset))
        spec      {:params    '{:dataset (or rows [])
                                :batches (identity pages)
                                :option  (:enabled? settings)
                                :mixed   (vector rows pages (quote settings))
                                :names   (map (constantly (quote settings)) pages)}
                   :selectors '{rows [:state :dataset] pages [:state :batches] settings [:config :settings]}}
        params    (sut/compile-action-params spec
                                             {:config {:settings {:enabled? true}}
                                              :state  {:dataset dataset :batches batches}}
                                             (utils/eval-ctx))]
    (is (identical? dataset (:dataset params)))
    (is (identical? batches (:batches params)))
    (is (true? (:option params)))
    (let [[rows pages settings] (:mixed params)]
      (is (identical? dataset rows))
      (is (identical? batches pages))
      (is (= {:enabled? true} settings)))
    (is (false? @consumed?))
    (is (= [{:enabled? true}] (:names params)))))


(deftest compile-action-test
  (testing "Compiles an action spec into a function"
    (let [action-spec {:type :clj/select-keys
                       :name :test}
          action      (sut/compile-action (utils/eval-ctx) action-spec)]
      (is (fn? action))))

  (testing "Action type prefixed with 'clj' is resolved as a Clojure core function"
    (let [action-spec {:type   :clj/select-keys
                       :name   :keys-selector
                       :params [{:a 1 :b 2 :c 3 :d 4 :e 5}
                                [:a :b :e]]}
          action      (sut/compile-action (utils/eval-ctx) action-spec)
          actual      (-> (action {:config {} :state {}})
                          (get-in [:state :keys-selector]))]
      (is (= actual {:a 1 :b 2 :e 5}))))

  (testing "Custom action are allowed"
    (let [action-spec {:type   :custom
                       :name   :format-string
                       :params ["My name is %s"]
                       :fn     (fn [format-str]
                                 (format format-str "John"))}
          action      (sut/compile-action (utils/eval-ctx) action-spec)
          actual      (-> (action {:config {} :state {}})
                          (get-in [:state :format-string]))]
      (is (= actual "My name is John")))

    (let [action-spec {:type   :custom
                       :name   :format-string
                       :params {:template "My name is %s"
                                :value    "John"}
                       :fn     (fn [{:keys [template value]}]
                                 (format template value))}
          action      (sut/compile-action (utils/eval-ctx) action-spec)
          actual      (-> (action {:config {} :state {}})
                          (get-in [:state :format-string]))]
      (is (= actual "My name is John"))))

  (testing "Unknown action type raises an error"
    (let [action-spec {:type :random
                       :name :random-test}]
      (is (thrown? Exception (sut/compile-action (utils/eval-ctx) action-spec)))))

  (testing "Action with selectors"
    (let [action-spec {:type      :custom
                       :name      :params-test
                       :selectors '{param1 [:config :param1]
                                    param2 [:config :param2]
                                    state1 [:state :some-action :state1]}
                       :params    '[param1 {:p2 param2} [1 2 state1]]
                       :fn        (fn [p1 {:keys [p2]} [_ _ s1]]
                                    (format "param1: %s, param2: %s, state1: %s" p1 p2 s1))}
          action      (sut/compile-action (utils/eval-ctx) action-spec)
          actual      (-> (action {:config {:param1 "value1" :param2 "value2"}
                                   :state  {:some-action {:state1 "state-value"}}})
                          (get-in [:state :params-test]))]
      (is (= actual "param1: value1, param2: value2, state1: state-value"))))

  (testing "Predefined actions"
    (let [counter-action (sut/compile-action (utils/eval-ctx) {:type :counter :name :counter-test})]
      (is (fn? counter-action)))))


(deftest conditional-action-execution
  (testing "when condition specified, action executed only in case of match"
    (let [action-spec {:type      :custom
                       :name      :condition-test
                       :when      [:> [:config :b] 0]
                       :selectors '{a [:config :a]
                                    b [:config :b]}
                       :params    '[a b]
                       :fn        (fn [a b]
                                    (/ a b))}
          action      (sut/compile-action (utils/eval-ctx) action-spec)
          match       (-> (action {:config {:a 20 :b 5}
                                   :state  {}})
                          (get-in [:state :condition-test]))
          no-match    (action {:config {:a 20 :b 0}
                               :state  {:other :data}})]
      (is (= 4 match)
          "action executed")

      (is (= :data (get-in no-match [:state :other]))
          "other data is not affected")

      (is (nil? (get-in no-match [:state :condition-test]))
          "action not executed"))))


(deftest compile-and-run-task
  (testing "Compiles and runs a task"
    (let [task-spec         {:name    :test-task
                             :actions [{:type   :clj/select-keys
                                        :name   :keys-selector
                                        :params [{:a 1 :b 2 :c 3 :d 4 :e 5}
                                                 [:a :b :e]]}
                                       {:type      :custom
                                        :name      :format-string
                                        :selectors '{a [:state :keys-selector :a]
                                                     b [:state :keys-selector :b]
                                                     e [:state :keys-selector :e]}
                                        :params    '[a b e]
                                        :fn        (fn [a b e]
                                                     (format "Params extracted a: %s, b: %s, e: %s"
                                                             a
                                                             b
                                                             e))}]}
          {:keys [task-fn]} (sut/compile-task (utils/eval-ctx) task-spec)
          actual            (task-fn {:config {} :state {}})]
      (is (= actual "Params extracted a: 1, b: 2, e: 5"))))

  (testing "Task with setup actions"
    (let [task-spec         {:name    :test-task
                             :setup   [{:type   :clj/select-keys
                                        :name   :keys-selector
                                        :params [{:a 1 :b 2 :c 3 :d 4 :e 5}
                                                 [:a :b :e]]}]
                             :actions [{:type      :custom
                                        :name      :format-string
                                        :selectors '{a [:state :keys-selector :a]
                                                     b [:state :keys-selector :b]
                                                     e [:state :keys-selector :e]}
                                        :params    '[a b e]
                                        :fn        (fn [a b e]
                                                     (format "Params extracted a: %s, b: %s, e: %s"
                                                             a
                                                             b
                                                             e))}]}
          {:keys [task-fn]} (sut/compile-task (utils/eval-ctx) task-spec)
          actual            (task-fn {:config {} :state {}})]
      (is (= actual "Params extracted a: 1, b: 2, e: 5"))))

  (testing "Task with iterator"
    (let [counter           (atom 0)
          task-spec         {:name     :test-task
                             :actions  [{:type :custom
                                         :name :count-action
                                         :fn   (fn []
                                                 {:count (swap! counter inc)})}]
                             :iterator {:next true}
                             :return   [:state :count-action :count]}
          {:keys [task-fn]} (sut/compile-task (utils/eval-ctx) task-spec)
          result            (task-fn {:config {} :state {}})]
      ;; result becomes a sequence of what :data iterator property returns
      (is (= (take 10 result) (range 1 11)))
      (is (= (first result) 11))))

  (testing "Task with external actions"
    (let [task-spec         {:name    :test-task
                             :actions [{:name   :count-action
                                        :type   :test.collet/counter-action.edn
                                        :params [0]}]
                             ;; name of the action is overridden by the external action
                             :return  [:state :my-external-action]}
          {:keys [task-fn]} (sut/compile-task (utils/eval-ctx) task-spec)
          result            (task-fn {:config {} :state {}})]
      (is (= 1 result)))))


(deftest handle-task-errors-test
  (testing "Tasks failed on error"
    (let [task-spec         {:name    :throwing-task
                             :actions [{:type :custom
                                        :name :bad-action
                                        :fn   (fn []
                                                (throw (ex-info "Bad action" {})))}]}
          {:keys [task-fn]} (sut/compile-task (utils/eval-ctx) task-spec)]
      (is (thrown? Exception (task-fn {:config {} :state {}})))))

  (testing "Tasks retried on failure"
    (let [runs-count        (atom 0)
          task-spec         {:name    :throwing-task
                             :retry   {:max-retries 3}
                             :actions [{:type :custom
                                        :name :bad-action
                                        :fn   (fn []
                                                (swap! runs-count inc)
                                                (throw (ex-info "Bad action" {})))}]}
          {:keys [task-fn]} (sut/compile-task (utils/eval-ctx) task-spec)]
      (is (thrown? Exception (task-fn {:config {} :state {}})))
      ;; function will be called 4 times: 1 initial run + 3 retries
      (is (= @runs-count 4)))))


(deftest execute-task-test
  (testing "execute-task respects the state format option"
    (let [context {:state {:gh-repos [{:name "repo1"}
                                      {:name "repo2"}
                                      {:name "repo3"}
                                      {:name "repo4"}
                                      {:name "repo5"}]
                           :gh-prs   {"repo1" [{:title "PR1" :state "open"}
                                               {:title "PR2" :state "closed"}]
                                      "repo2" [{:title "PR3" :state "open"}
                                               {:title "PR4" :state "closed"}]
                                      "repo3" [{:title "PR5" :state "open"}
                                               {:title "PR6" :state "closed"}]
                                      "repo4" [{:title "PR7" :state "open"}
                                               {:title "PR8" :state "closed"}]
                                      "repo5" [{:title "PR9" :state "open"}
                                               {:title "PR10" :state "closed"}]}}}]
      (let [task   {:name         :gh-prs
                    :inputs       [:gh-repos :gh-prs]
                    :parallel     {:items   [:inputs :gh-repos]
                                   :threads 2}
                    :actions      [{:name      :fetch-gh-prs
                                    :type      :custom
                                    :selectors {'repo-name [:$parallel/item :name]
                                                'all-prs   [:state :gh-prs]}
                                    :params    ['all-prs 'repo-name]
                                    :fn        (fn [prs repo-name]
                                                 (get prs repo-name))}]
                    :state-format :flatten}
            result (sut/execute-task task {} context)]
        (is (= 10 (count result)))
        (is (= ["PR1" "PR2" "PR3" "PR4" "PR5" "PR6" "PR7" "PR8" "PR9" "PR10"]
               (map :title result))))

      (testing "with iterator only first result is calculated"
        (let [task   {:name         :gh-prs
                      :inputs       [:gh-repos :gh-prs]
                      :actions      [{:name      :repo
                                      :type      :mapper
                                      :selectors {'repos [:inputs :gh-repos]}
                                      :params    {:sequence 'repos}}
                                     {:name      :fetch-gh-prs
                                      :type      :custom
                                      :selectors {'repo-name [:$mapper/item :name]
                                                  'all-prs   [:state :gh-prs]}
                                      :params    ['all-prs 'repo-name]
                                      :fn        (fn [prs repo-name]
                                                   (get prs repo-name))}]
                      :iterator     {:next [:true? [:$mapper/has-next-item]]}
                      :state-format :flatten}
              result (sut/execute-task task {} context)]
          (is (= 2 (count result)))
          (is (= ["PR1" "PR2"]
                 (map :title result))))))))


(defn- run-parallel [items f]
  (sut/execute-task
   {:name     :process-items
    :parallel {:items [:state :items] :threads 2}
    :actions  [{:name      :visit
                :type      :custom
                :selectors {'item [:$parallel/item]}
                :params    ['item]
                :fn        f}]}
   {}
   {:state {:items items}}))


(deftest parallel-reader-outlives-the-last-worker
  ;; The final worker holds a value backed by the input reader. EOF, a
  ;; sibling failure or coordinator cancellation must not revoke that value.
  (doseq [where [:handle :batch :untyped :managed-rows :plain-rows]
          stop  [:eof :sibling :interrupt :pull]]
    (testing (str where " " stop)
      (let [started       (promise)
            producer-done (promise)
            caller        (promise)
            interrupted   (promise)
            release       (promise)
            closed        (promise)
            events        (atom [])
            visits        (atom [])
            columns       (stream/schema-meta {} (schema/infer [{:id 1 :tags ["ok"]}]))
            cell          (eduction (map (fn [_] (if (realized? closed) :expired :read))) [1])
            rows          (cond-> [{:id 1 :tags cell}]
                            (= :sibling stop) (conj {:id 2 :tags ["other"]}))
            batch         (cond-> (ds/->dataset rows)
                            (= :batch where) (vary-meta merge columns))
            tail          (lazy-seq
                           (when-not (= stop :sibling) (deliver producer-done :eof))
                           (when (= stop :pull) (throw (ex-info "pull failed" {})))
                           nil)
            close         #(do (swap! events conj :close) (deliver closed true))
            source        (case where
                            :managed-rows (stream/managed-seq #(concat rows tail) {} close)
                            :plain-rows (with-meta (concat rows tail) {:collet/close close})
                            (stream/view #(with-meta (cons batch tail) {:collet/close close})
                                         (when (= :handle where) columns)))
            visit         (fn [{:keys [id tags]}]
                            (swap! visits conj id)
                            (if (= 2 id)
                              (do (deref started 5000 nil)
                                  (deliver producer-done :sibling)
                                  (throw (ex-info "sibling failed" {})))
                              (do
                                (deliver started true)
                                (try
                                  (try (deref release 10000 ::timeout)
                                       (catch InterruptedException _
                                         (deliver interrupted true)
                                         (deref release 10000 ::timeout)))
                                  (swap! events conj (first tags))
                                  id
                                  (finally (swap! events conj :exit))))))
            result        (future
                           (deliver caller (Thread/currentThread))
                           (try (run-parallel source visit)
                                (catch Exception e e)))]
        (try
          (is (true? (deref started 5000 false)))
          (is (= (if (= stop :sibling) :sibling :eof) (deref producer-done 5000 ::timeout)))
          (when (= stop :interrupt)
            (.interrupt ^Thread @caller)
            (is (true? (deref interrupted 5000 false))))
          ;; Give the coordinator an opportunity to close while the worker is blocked.
          (deref closed 100 nil)
          (deliver release true)
          (let [out (deref result 5000 ::timeout)]
            (case stop
              :eof (is (= [1] out))
              :interrupt (is (instance? InterruptedException out))
              (:pull :sibling) (is (some #(= (if (= stop :pull) "pull failed" "sibling failed") (ex-message %))
                                         (take-while some? (iterate ex-cause (when (instance? Throwable out) out)))))))
          (is (= (map :id rows) (sort @visits)))
          (is (= [:read :exit :close] @events))
          (finally
           (deliver release true)
           (deref result 5000 nil)))))))


(deftest parallel-input-outlives-accepted-work
  (doseq [threads [1 5]]
    (let [events (atom [])
          tags   (eduction (map #(do (swap! events conj :visit) %)) ["one"])
          source (stream/view (tf/tracked-reader events [(ds/->dataset {:tags [tags]})]) {})]
      (is (= [["one"]] (#'sut/parallel-input source threads (comp vec :tags))))
      (is (= [:open :read :visit :close] @events))))
  (testing "a rejected second submission still waits for the first worker"
    (let [events   (atom [])
          source   (stream/view (tf/tracked-reader events [(ds/->dataset {:id [1 2 3]})]) {})
          failure  (RejectedExecutionException. "rejected")
          attempts (atom 0)
          started  (promise)
          refused  (promise)
          release  (promise)
          factory  (reify
                    ThreadFactory
                    (newThread [_ job]
                      (if (= 1 (swap! attempts inc))
                        (.unstarted (Thread/ofVirtual) job)
                        (do (deliver refused true) (throw failure)))))
          visit    (fn [_]
                     (deliver started true)
                     (deref release 10000 nil)
                     (swap! events conj :exit))]
      (with-redefs [sut/worker-pool (fn [n] (Executors/newFixedThreadPool n factory))]
        (let [result (future (try (#'sut/parallel-input source 2 visit) (catch Throwable t t)))]
          (try
            (is (true? (deref started 5000 false)))
            (is (true? (deref refused 5000 false)))
            (is (= [:open :read] @events))
            (finally (deliver release true)))
          (is (identical? failure (deref result 5000 nil)))
          (is (= [:open :read :exit :close] @events)))))))


(deftest parallel-worker-results-belong-to-the-task
  (let [events (atom [])
        source (stream/view (tf/tracked-reader events [(ds/->dataset [{:id 1}])]) {})
        visit  (fn [{:keys [id]}]
                 (stream/managed-seq (constantly [id]) {} #(swap! events conj :result)))]
    (stream/with-resources
     (let [[result] (run-parallel source visit)]
       (is (= [:open :read :close] @events))
       (is (= 1 (first result)))))
    (is (= [:open :read :close :result] @events))))


(deftest parallel-traverses-items-once
  (doseq [items [[{:id 2} {:id 1}]
                 [(ds/->dataset []) (ds/->dataset {:id [2 1]})]
                 []]]
    (let [opens  (atom 0)
          seen   (atom [])
          result (run-parallel (tf/counted-input opens items)
                               (fn [item] (swap! seen conj (:id item)) (:id item)))]
      (is (= (if (seq items) [2 1] []) result))
      (is (= (frequencies result) (frequencies @seen)))
      (is (= 1 @opens)))))


(deftest parallel-decodes-only-physical-items
  (let [columns  {:version 1
                  :fields  [{:key :id :name "external" :type :int32}
                            {:key :valid :name "flag" :type :boolean}]}
        batch    (ds/->dataset {:external [2 1] :flag [1 0]})
        expected [{:id 2 :valid true} {:id 1 :valid false}]
        m        (stream/declared-meta columns)]
    (doseq [where [:reader :batch :handle :single]]
      (let [events (atom [])
            open   (tf/tracked-reader events [(cond-> batch (= where :batch) (vary-meta merge m))])
            source (if (= where :single)
                     (vary-meta batch merge m)
                     (stream/view #(cond-> (open) (= where :reader) (vary-meta merge m))
                                  (when (= where :handle) m)))]
        (is (= expected (run-parallel source identity)) (name where))
        (is (= (if (= where :single) [] [:open :read :close]) @events))))
    (let [logical (stream/view (constantly [(ds/->dataset expected)]) (stream/schema-meta {} columns))]
      (with-redefs [arrow/row-decoder (fn [_] (throw (ex-info "already logical" {})))]
        (is (= expected (run-parallel logical identity)))))))


(deftest parallel-failed-decoder-preparation-closes-before-pulling
  (let [events (atom [])
        m      (stream/declared-meta {:version 1 :fields [{:key :id :name "external" :type :int32}]})
        open   (tf/tracked-reader events (repeat 6 (ds/->dataset {:external [1]})))
        source (stream/managed-view #(vary-meta (open) merge m) {})]
    (try
      (stream/with-resources
       (with-redefs [arrow/row-decoder (fn [_] (throw (ex-info "Preparation failed" {})))]
         (is (thrown-with-msg? Exception #"Preparation failed" (run-parallel source identity))))
       (is (= [:open :close] @events))
       (is (= 6 (count source))))
      (finally (stream/close! source)))))


(deftest parallel-waits-for-branches-when-input-realization-fails
  (let [started      (promise)
        input-failed (promise)
        release      (promise)
        finished     (promise)
        disposed     (promise)
        failure      (ex-info "Parallel input failed" {})
        items        (cons :first
                           (lazy-seq
                            (when (deref started 5000 nil)
                              (deliver input-failed true))
                            (throw failure)))
        task         {:name     :parallel-input-failure
                      :parallel {:items [:state :items]}
                      :actions  [{:name :wait
                                  :type :custom
                                  :fn   (fn []
                                          (let [[owner _] (stream/owned #(deliver disposed (realized? finished)))]
                                            (deliver started owner)
                                            (try (deref release 10000 ::timeout)
                                                 (finally (deliver finished true)))))}]}
        result       (future
                      (try (stream/with-resources
                            (sut/execute-task task {} {:state {:items items}}))
                           (catch Exception e e)))]
    (try
      (is (true? (deref input-failed 5000 false)))
      (is (= ::running (deref result 100 ::running)))
      (is (not (realized? disposed)))
      (deliver release true)
      (is (identical? failure (deref result 5000 ::timeout)))
      (is (= true (deref disposed 1000 ::timeout)))
      (finally
       (deliver release true)
       (deref finished 5000 ::timeout)
       (deref result 5000 ::timeout)
       (Reference/reachabilityFence started)))))


(deftest parallel-interrupts-and-waits-for-branches-on-cancellation
  (let [caller      (promise)
        started     (promise)
        interrupted (promise)
        release     (promise)
        finished    (promise)
        disposed    (promise)
        task        {:name     :parallel-cancellation
                     :parallel {:range {:end 1}}
                     :actions  [{:name :wait
                                 :type :custom
                                 :fn   (fn []
                                         (deliver started true)
                                         (try
                                           (deref release 10000 ::timeout)
                                           (catch InterruptedException _
                                             (deliver interrupted true)
                                             (deref release 10000 ::timeout))
                                           (finally (deliver finished true))))}]}
        result      (future
                     (deliver caller (Thread/currentThread))
                     (try (stream/with-resources
                           (let [[owner _] (stream/owned #(deliver disposed (realized? finished)))]
                             (try (sut/execute-task task {})
                                  (finally (Reference/reachabilityFence owner)))))
                          (catch Exception e e)))]
    (try
      (when (is (true? (deref started 5000 false)))
        (.interrupt ^Thread @caller)
        (is (true? (deref interrupted 3000 false)))
        (is (= ::running (deref result 100 ::running)))
        (is (not (realized? disposed))))
      (deliver release true)
      (is (instance? InterruptedException (deref result 5000 ::timeout)))
      (is (= true (deref disposed 1000 ::timeout)))
      (finally
       (deliver release true)
       (deref finished 5000 ::timeout)
       (deref result 5000 ::timeout)))))


(deftest arrow-task-result-batching-test
  (let [schema (schema/normalize
                {:version 1
                 :fields  [{:key :id :name "id" :type :int64}]})
        rows   (with-meta (map #(hash-map :id %) (range 8200))
                          (stream/declared-meta schema))
        result (sut/handle-task-result :lazy-rows rows {:use-arrow true :keep-result true})
        data   (sut/arrow->dataset result)]
    (is (sut/arrow-task-result? result))
    (is (= [4096 4096 8] (mapv ds/row-count data)))
    (is (= {:id 0} (first (ds/rows (first data)))))
    (is (= {:id 8199} (last (ds/rows (last data)))))
    (is (= schema (stream/schema data))))
  (let [schema  (schema/normalize
                 {:version 1
                  :fields  [{:key :id :name "id" :type :int64}]})
        batches (with-meta [[] [{:id 1} {:id 2}] [] [{:id 3}]]
                           (stream/declared-meta schema))
        result  (sut/handle-task-result :batched-rows batches {:use-arrow true :keep-result true})]
    (is (= [2 1] (mapv ds/row-count (sut/arrow->dataset result)))))
  (let [error (try
                (sut/handle-task-result :ambiguous
                                        [{:profile {:name "Ada"}}]
                                        {:use-arrow true :keep-result true})
                (catch clojure.lang.ExceptionInfo error
                  error))]
    (is (= :collet.error/arrow-schema-required
           (:collet.error/type (ex-data error)))))
  (let [fallback (with-meta (map identity [{:json {:a 1}}])
                            {:collet.arrow/skip-conversion? true})
        result   (sut/handle-task-result :jdbc-json-fallback
                                         fallback
                                         {:use-arrow true :keep-result true})]
    (is (not (sut/arrow-task-result? result)))
    (is (= [{:json {:a 1}}] (vec result)))
    (is (true? (-> result meta :collet.arrow/skip-conversion?))))
  (let [schema   (schema/normalize
                  {:version 1
                   :fields  [{:key :id :name "id" :type :int64}]})
        view     (with-meta [(ds/->dataset [{:id 1}])
                             (ds/->dataset [{:id 2} {:id 3}])]
                            {:ds-seq true})
        result   (sut/handle-task-result :arrow-view view {:use-arrow true :keep-result true})
        datasets (sut/arrow->dataset result)]
    (is (sut/arrow-task-result? result))
    (is (= [1 2] (mapv ds/row-count datasets)))
    (is (= [{:id 1} {:id 2} {:id 3}]
           (vec (mapcat ds/rows datasets))))
    (is (= schema (stream/schema datasets)))))


(deftest arrow-task-result-consumer-test
  (let [schema   (schema/normalize
                  {:version 1
                   :fields  [{:key :id :name "id" :type :int64}
                             {:key    :profile
                              :name   "profile"
                              :type   :struct
                              :fields [{:key :name :name "name" :type :string}
                                       {:key :score :name "score" :type :int32}]}
                             {:key     :events
                              :name    "events"
                              :type    :list
                              :element {:type   :struct
                                        :fields [{:key :kind :name "kind" :type :string}]}}]})
        rows     (with-meta [{:id      1
                              :profile {:name "Ada" :score 7}
                              :events  [{:kind "created"}]}
                             {:id      2
                              :profile nil
                              :events  []}]
                            (stream/declared-meta schema))
        result   (sut/handle-task-result :nested-rows rows {:use-arrow true :keep-result true})
        datasets (sut/arrow->dataset result)
        mapped   (mapper/map-sequence {:sequence datasets} nil)
        sliced   (slicer/concat-dataset-seq datasets)]
    (is (= {:id      1
            :profile {:name "Ada" :score 7}
            :events  [{:kind "created"}]}
           (:current mapped)))
    (is (= schema (stream/schema sliced)))
    (is (= [{:id      1
             :profile {:name "Ada" :score 7}
             :events  [{:kind "created"}]}
            {:id 2 :profile nil :events []}]
           (mapv #(arrow/prep-record % schema) (ds/rows sliced))))))


(deftest action-tracing-preserves-the-callers-context-shape
  (let [action  (sut/compile-action (utils/eval-ctx) {:name :value :type :clj/identity :params [42]})
        context {:config {} :state {}}]
    (is (= {:config {} :state {:value 42}} (action context)))
    (let [caller-id (random-uuid)]
      (is (= caller-id (::caller (action (assoc context ::caller caller-id))))))))


(deftest failing-action-evaluates-parameters-once
  (let [counter (atom 0)
        action  (sut/compile-action (utils/eval-ctx)
                                    '{:name      :fail
                                      :type      :clj/nth
                                      :selectors {calls [:config :calls]}
                                      :params    [[0] (swap! calls inc)]})
        error   (try (action {:config {:calls counter} :state {}})
                     (catch Exception e e))]
    (is (= 1 @counter))
    (is (= :fail (:action (ex-data error))))
    (is (= [[0] 1] (:params (ex-data error))))))


(deftest action-dependencies-include-setup-and-nested-switches
  (is (= #{['collet.actions.http] ['collet.actions.jdbc]}
         (set (sut/get-actions-deps
               [{:setup   [{:name :token :type :collet.actions.http/oauth2}]
                 :actions [{:name   :route
                            :type   :switch
                            :params {:case [{:condition :default
                                             :actions   [{:name :write :type :collet.actions.jdbc/execute}]}]}}]}])))))


(deftest retry-backoff-normalizes-integer-multipliers
  (doseq [factor [2 2.0]]
    (let [calls (atom 0)
          task  (:task-fn (sut/compile-task (utils/eval-ctx)
                                            {:name    :retry
                                             :retry   {:max-retries 1 :backoff-ms [1 5 factor]}
                                             :actions [{:name :value
                                                        :type :custom
                                                        :fn   (fn [] (if (= 1 (swap! calls inc)) (throw (ex-info "retry" {})) 42))}]}))]
      (is (= 42 (task {:state {} :config {}})))
      (is (= 2 @calls)))))


(deftest config-spec-reports-paths-without-values
  (let [pipeline {:config-spec [:map [:service [:map [:secret :int]]]]}
        failure  (try (sut/validate-config! pipeline {:service {:secret "private-value"}})
                      (catch clojure.lang.ExceptionInfo e (ex-data e)))]
    (is (= "invalid-configuration" (:code failure)))
    (is (not (contains? failure :status)))
    (is (= [:config :service :secret] (get-in failure [:errors 0 :path])))
    (is (not (.contains (pr-str failure) "private-value")))
    (is (nil? (sut/validate-config! pipeline {:service {:secret 42}})))))


(deftest invalid-config-spec-reports-code-and-path
  (doseq [schema [::unknown-schema [:int {:default/fn '(fn [] 1)}]]]
    (is (= {:code "invalid-config-spec" :path [:config-spec]}
           (try (sut/compile-config-spec schema)
                (catch clojure.lang.ExceptionInfo e (ex-data e)))))))


(deftest config-spec-fills-literal-defaults-before-validation
  (let [pipeline {:config-spec [:map
                                [:service
                                 [:map [:url {:optional true} [:re {:default "https://fixture.invalid"} "\\Ahttps://[^/]+\\z"]]
                                  [:token :string]]]]}
        config   {:service {:token "synthetic" :other "preserved"}}
        default  (assoc-in config [:service :url] "https://fixture.invalid")
        override (assoc-in config [:service :url] "https://other.invalid")]
    (is (= default (sut/prepare-config! pipeline config)))
    (is (= override (sut/prepare-config! pipeline override)))
    (is (= {:service {:url "https://fixture.invalid"}} (sut/config-with-defaults pipeline {:service {}})))
    (is (= [:config :service :url]
           (try (sut/prepare-config! pipeline (assoc-in override [:service :url] "https://other.invalid/"))
                (catch clojure.lang.ExceptionInfo e (get-in (ex-data e) [:errors 0 :path])))))
    (is (thrown-with-msg? Exception
                          #"literal"
                          (sut/compile-config-spec [:string {:default/fn '(fn [] "unsafe")}])))))


(deftest action-error-preserves-the-cause-with-empty-dataset-batches
  (let [action {:name      :require-rows
                :type      :custom
                :selectors {'rows [:state :pages]}
                :params    ['rows]
                :fn        (fn [_] (throw (ex-info "No matching rows." {})))}
        error  (try
                 (sut/execute-action action {} {:state {:pages (with-meta [] {:ds-seq true})}})
                 (catch Exception e e))]
    (is (= "No matching rows."
           (some-> error
                   ex-cause
                   ex-message)))
    (is (= [[]] (:params (ex-data error))))))


(deftest action-failure-does-not-reopen-a-live-parameter
  (let [opens  (atom 0)
        source (stream/view #(do (swap! opens inc) (throw (ex-info "unexpected read" {}))) {})
        cause  (ex-info "original failure" {})
        action {:name      :fail
                :type      :custom
                :params    ['input]
                :selectors {'input [:state :live]}
                :fn        (fn [_] (throw cause))}
        error  (try (sut/execute-action action {} {:state {:live source}})
                    (catch Exception e e))]
    (is (identical? cause (ex-cause error)))
    (is (zero? @opens))))


(deftest parallel-limits-outstanding-work-and-preserves-order
  (let [started (java.util.concurrent.CountDownLatch. 2)
        release (promise)
        extra   (promise)
        events  (atom [])
        source  (stream/view
                 #(with-meta
                    (iteration (fn [i] (when (< i 16) i))
                               :initk 0
                               :kf inc
                               :vf (fn [i]
                                     (when (= i 2) (deliver extra true))
                                     (ds/->dataset {:id [i]})))
                    {:collet/close (fn [] (swap! events conj :closed))})
                 {})
        output  (future (run-parallel source
                                      (fn [{:keys [id]}]
                                        (.countDown started)
                                        (deref release 5000 nil)
                                        id)))]
    (try
      (is (.await started 3 java.util.concurrent.TimeUnit/SECONDS))
      (is (false? (deref extra 150 false)))
      (is (empty? @events))
      (deliver release true)
      (is (= (range 16) (deref output 5000 ::timeout)))
      (is (= [:closed] @events))
      (finally (deliver release true) (deref output 5000 nil)))))


(deftest parallel-branch-failure-stops-reading
  (let [pulls  (atom 0)
        source (stream/view #(iteration (fn [i] (when (< i 100) i))
                                        :initk 0
                                        :kf inc
                                        :vf (fn [i] (swap! pulls inc) (ds/->dataset {:id [i]})))
                            {})]
    (is (thrown? Exception (run-parallel source (fn [_] (throw (ex-info "failed" {}))))))
    (is (<= 1 @pulls 2))))


(deftest parallel-reuses-the-first-free-slot
  (let [third  (promise)
        output (run-parallel (range 4)
                             (fn [item]
                               (case item
                                 0 (deref third 3000 ::timeout)
                                 2 (do (deliver third 0) 2)
                                 item)))]
    (is (= [0 1 2 3] output))))
