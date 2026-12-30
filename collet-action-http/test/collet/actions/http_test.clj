(ns collet.actions.http-test
  (:require
   [charred.api :as json]
   [clojure.edn :as edn]
   [clojure.java.shell :as shell]
   [clojure.test :refer :all]
   [collet.actions.http :as sut]
   [collet.arrow :as arrow]
   [collet.core :as collet]
   [collet.stream :as stream]
   [collet.test-fixtures :as tf]
   [collet.test-http-server :as http]
   [hato.client :as hato]
   [hato.middleware :as middleware]
   [tech.v3.dataset :as ds])
  (:import
   [java.io ByteArrayInputStream Closeable IOException InputStream]
   [java.net.http HttpClient]
   [java.nio.file Files LinkOption Path]))


(use-fixtures :once
              http/with-server
              (tf/instrument! 'collet.actions.http))


(deftest basic-auth-uses-the-declared-credential-vector
  (doseq [[username password :as credentials] [["operator" "p:a:ss word"] ["usér" "päss"] ["" ""]]]
    (let [request  {:url        (http/url "/auth/basic")
                    :as         :json
                    :headers    {"X-Collet-Test" "preserved"}
                    :basic-auth credentials}
          expected (str "Basic "
                        (.encodeToString (java.util.Base64/getEncoder)
                                         (.getBytes (str username ":" password) "UTF-8")))]
      (is (= {:authorization expected :custom-header "preserved"}
             (:body (sut/make-request request))))))
  (is (nil? (get-in (sut/make-request {:url (http/url "/auth/basic") :as :json}) [:body :authorization]))))


(deftest oauth2-uses-the-same-basic-auth-contract
  (is (= "Basic Y2xpZW50OnM6ZWNyZXQ="
         (get-in (sut/get-oauth2-token {:url (http/url "/auth/basic") :basic-auth ["client" "s:ecret"]})
                 [:body :authorization]))))


(deftest basic-auth-resolves-credentials-from-pipeline-configuration
  (let [spec   {:name  :native-basic-auth
                :tasks [{:name       :fetch
                         :keep-state true
                         :actions    [{:name      :request
                                       :type      :collet.actions.http/request
                                       :selectors {'username [:config :username] 'password [:config :password]}
                                       :params    {:url        (http/url "/auth/basic")
                                                   :as         :json
                                                   :basic-auth ['username 'password]}
                                       :return    [:body :authorization]}]}]}
        config {:username "operator" :password "password"}]
    (is (= "Basic b3BlcmF0b3I6cGFzc3dvcmQ="
           (:fetch (tf/run-pipeline! (collet/compile-pipeline spec) config))))))


(deftest http-request-test
  (testing "simple http request"
    (let [actual (sut/make-request {:url (http/musicbrainz-url "/genre/all?limit=10")})]
      (is (map? actual))
      (is (every? #(some? (val %)) (select-keys actual [:body :headers :status])))
      (is (string? (:body actual)))))

  (testing "convert body to Clojure data structure"
    (let [actual (-> (sut/make-request
                      {:url    (http/musicbrainz-url "/genre/all?limit=10")
                       :accept :json
                       :as     :json})
                     :body)]
      (is (map? actual))
      (is (number? (:genre-count actual)))
      (is (vector? (:genres actual)))))

  (testing "pass query params to the request"
    (let [actual (-> (sut/make-request
                      {:url          (http/musicbrainz-url "/artist")
                       :accept       :json
                       :as           :json
                       :query-params {:limit  5
                                      :offset 10
                                      :query  "artist:fred%20AND%20type:group%20AND%20country:US"}})
                     :body)]
      (is (= (-> actual :artists count) 5))
      (is (= (-> actual :offset) 10))))

  (testing "exceptional and explicitly accepted statuses"
    (is (= ["http-status" 503]
           (try (sut/make-request {:url (http/url "/status/503")})
                (catch clojure.lang.ExceptionInfo e ((juxt :code :status) (ex-data e))))))
    (is (= 204
           (:status (sut/make-request {:url (http/url "/status/204")}))))))


(deftest caller-http-client-options-are-preserved
  (with-open [^HttpClient client (hato/build-http-client {:connect-timeout 1234 :redirect-policy :never})]
    (let [seen                   (atom [])
          send                   (fn [request]
                                   (swap! seen conj (:http-client request))
                                   {:status 200 :body "ok"})
          opts                   {:url (http/url "/status/204") :as :text}
          client-options         {:connect-timeout 1234 :version :http-1.1}
          managed-client-options (assoc client-options :redirect-policy :never)]
      (doseq [[params expected] [[{:http-client client-options} client-options]
                                 [{:http-client client-options :retry {}} managed-client-options]
                                 [{:http-client managed-client-options :retry {}} managed-client-options]
                                 [{:http-client client} client]
                                 [{:http-client client :retry {}} client]]]
        (is (= 200 (:status (sut/request-with-transport (merge opts params) send))))
        (is (if (instance? HttpClient expected)
              (identical? expected (peek @seen))
              (= expected (peek @seen))))))))


(deftest request-rejects-async-before-sending
  (let [sent    (atom 0)
        options {:url "http://fixture" :as :json}
        auth    {:type          :oauth2
                 :token-url     "http://fixture/token"
                 :grant-type    :client_credentials
                 :client-id     "fixture"
                 :client-secret "fixture"}]
    (with-redefs [hato/request (fn [_]
                                 (swap! sent inc)
                                 {:status 200 :body "[]"})]
      (doseq [[request params] [[sut/make-request {:async? true}]
                                [sut/request {:async? true}]
                                [sut/request {:async? true :retry {}}]
                                [sut/request {:async? true :auth auth}]
                                [sut/request {:pagination {:mode :page :continuation {:async? true}}}]]]
        (is (= "invalid-http-options"
               (try (:status (request (merge options params)))
                    (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))))
      (is (zero? @sent)))))


(deftest request-supports-synchronous-custom-middleware
  (let [wrap-header (fn [send]
                      (fn [request]
                        (send (assoc-in request [:headers "X-Collet-Test"] "custom-middleware"))))
        options     {:url        (http/url "/auth/basic")
                     :as         :json
                     :async?     false
                     :middleware (conj middleware/default-middleware wrap-header)}]
    (doseq [params [options (assoc options :retry {})]]
      (is (= {:authorization nil :custom-header "custom-middleware"}
             (:body (sut/request params)))))))


(deftest managed-requests-reject-redirecting-clients-before-sending
  (with-open [^HttpClient client (hato/build-http-client {:redirect-policy :normal})]
    (let [url   (http/url "/status/redirect")
          calls (atom [])
          send  (fn [options] (swap! calls conj (:url options)) {:status 200})
          auth  {:type          :oauth2
                 :token-url     (http/url "/token")
                 :grant-type    :client_credentials
                 :client-id     "fixture"
                 :client-secret "fixture"}]
      (doseq [http-client [{:redirect-policy :always} client]]
        (is (= "http-redirect-policy-conflict"
               (try (sut/request-with-transport {:url url :auth auth :http-client http-client} send)
                    (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))))
      (is (empty? @calls))
      (is (= 204 (:status (sut/request {:url url}))))
      (is (= 204 (:status (sut/request {:url url :http-client client}))))
      (is (= 302 (:status (sut/request {:url url :http-client {:connect-timeout 1234}}))))
      (is (= 302 (:status (sut/request {:url url :retry {}})))))))


(deftest http-pipeline-test
  (let [events  (atom [])
        artists (atom [])]
    (testing "extracting a list of events with pagination"
      (let [pipeline-spec         {:name      :city-events
                                   :use-arrow false
                                   :tasks     [{:name         :area-events
                                                :keep-state   true
                                                :state-format :flatten
                                                :setup        [{:type      :clj/format
                                                                :name      :area-query
                                                                :selectors {'city [:config :city]}
                                                                :params    ["area:%s AND type:City" 'city]}
                                                               {:type      :collet.actions.http/request
                                                                :name      :area-request
                                                                :selectors {'area-query [:state :area-query]}
                                                                :params    {:url          (http/musicbrainz-url "/area")
                                                                            :accept       :json
                                                                            :as           :json
                                                                            :query-params {:limit 1
                                                                                           :query 'area-query}}
                                                                :return    [:body :areas [:$/cat :id]]}
                                                               {:type      :clj/ffirst
                                                                :name      :area-id
                                                                :selectors '{area-ids [:state :area-request]}
                                                                :params    '[area-ids]}
                                                               {:type      :clj/format
                                                                :name      :events-query
                                                                :selectors '{area-id [:state :area-id]}
                                                                :params    ["aid:%s AND type:Concert" 'area-id]}]
                                                :actions      [{:type      :collet.actions.http/request
                                                                :name      :events-request
                                                                :selectors {'events-query [:state :events-query]}
                                                                :params    {:url          (http/musicbrainz-url "/event")
                                                                            :accept       :json
                                                                            :as           :json
                                                                            :query-params {:limit  10
                                                                                           :offset 0
                                                                                           :query  'events-query}}
                                                                :return    [:body :events]}]

                                                :iterator     {:next false}
                                                :return       [:state :events-request]}]}
            pipeline              (collet/compile-pipeline pipeline-spec)
            run                   (tf/run-pipeline! pipeline {:city "London"})
            {:keys [area-events]} run]
        (is (= (count area-events) 10))
        (reset! events area-events)))

    (testing "extracting all artists from events"
      (let [pipeline-spec           {:name      :city-events-artists
                                     :use-arrow false
                                     :tasks     [{:name       :event-artists-rating
                                                  :keep-state true
                                                  :setup      [{:type      :slicer
                                                                :name      :event-artists
                                                                :selectors {'events [:config :events]}
                                                                :params    {:sequence 'events
                                                                            :apply    [[:flatten {:by {:artist [:relations [:$/cat [:$/cond [:not-nil? :artist]] :artist]]}}]]}}]
                                                  :actions    [{:type      :mapper
                                                                :name      :event-artist-item
                                                                :selectors {'event-artists [:state :event-artists]}
                                                                :params    {:sequence 'event-artists}}
                                                               {:type      :collet.actions.http/request
                                                                :name      :artist-details
                                                                :when      [:not-nil? [:$mapper/item :artist]]
                                                                :selectors {'artist-id [:$mapper/item :artist :id]}
                                                                :params    {:url          [(http/musicbrainz-url "/artist/%s") 'artist-id]
                                                                            :accept       :json
                                                                            :as           :json
                                                                            :query-params {:inc "ratings"}}
                                                                :return    [:body]}]
                                                  :iterator   {:next [:true? [:$mapper/has-next-item]]}
                                                  :return     [{:artist-rate [:state :artist-details :rating :value]
                                                                :event-id    [:$mapper/item :id]}]}]}
            pipeline                (collet/compile-pipeline pipeline-spec)
            run                     (tf/run-pipeline! pipeline {:events @events})
            {:keys [event-artists-rating]} run
            events-with-artists-num (->> (mapcat :relations @events)
                                         (filter (comp identity :artist))
                                         (count))
            events-no-artists-num   (->> @events
                                         (filter (fn [{:keys [relations]}]
                                                   (not (some (comp identity :artist) relations))))
                                         (count))]
        (is (= (+ events-with-artists-num events-no-artists-num)
               (count event-artists-rating)))
        (reset! artists (vec event-artists-rating))))

    (testing "combining artists ratings with events"
      (let
        [pipeline-spec
         {:name :city-events-artists
          :tasks
          [{:name :best-events
            :keep-state true
            :setup [{:type      :slicer
                     :name      :events-ratings
                     :selectors {'artists [:config :artists]}
                     :params    {:sequence 'artists
                                 :apply    [[:fold {:by [:event-id]}]]}}]
            :actions
            [{:type      :mapper
              :name      :event-rating
              :selectors {'ratings [:state :events-ratings]}
              :params    {:sequence 'ratings}}
             {:type :custom
              :name :calculated-rating
              :selectors {'event-ratings [:$mapper/item]}
              :params ['event-ratings]
              :fn
              '(fn
                [{:keys [event-id artist-rate]}]
                (let
                 [rating
                  (if
                   (seq artist-rate)
                   (double
                    (/
                     (apply + artist-rate)
                     (count artist-rate)))
                   0)]
                 {:event-id event-id
                  :rating   rating}))}]
            :iterator {:next [:true? [:$mapper/has-next-item]]}
            :return [:state :calculated-rating]}]}
         pipeline (collet/compile-pipeline pipeline-spec)
         run (tf/run-pipeline! pipeline {:artists @artists})
         {:keys [best-events]} run
         best-events-ds (first best-events)]
        (is (every? #(contains? % :rating) (ds/rows best-events-ds))
            "All events should have a rating")

        (is (= (count @events)
               (ds/row-count best-events-ds))
            "Number of events should be the same as number of rated events")))))


(deftest pipeline-complex-http-flow-test
  (testing "complex pipeline to extract artists"
    (let
      [pipeline-spec
       {:name :city-best-events
        :use-arrow false
        :tasks
        [{:name         :area-events
          :state-format :flatten
          :setup        [{:type      :clj/format
                          :name      :area-query
                          :selectors {'city [:config :city]}
                          :params    ["area:%s AND type:City" 'city]}
                         {:type      :collet.actions.http/request
                          :name      :area-request
                          :selectors {'area-query [:state :area-query]}
                          :params    {:url          (http/musicbrainz-url "/area")
                                      :accept       :json
                                      :as           :json
                                      :query-params {:limit 1
                                                     :query 'area-query}}
                          :return    [:body :areas [:$/cat :id]]}
                         {:type      :clj/first
                          :name      :area-id
                          :selectors '{area-ids [:state :area-request]}
                          :params    '[area-ids]}
                         {:type      :clj/format
                          :name      :events-query
                          :selectors '{area-id [:state :area-id]}
                          :params    ["aid:%s AND type:Concert" 'area-id]}]
          :actions      [{:type :counter
                          :name :req-count}
                         {:type      :clj/*
                          :name      :offset
                          :selectors {'req-count [:state :req-count]}
                          :params    ['req-count 10]}
                         {:type      :collet.actions.http/request
                          :name      :events-request
                          :selectors {'events-query [:state :events-query]
                                      'offset       [:state :offset]}
                          :params    {:url          (http/musicbrainz-url "/event")
                                      :accept       :json
                                      :as           :json
                                      :query-params {:limit  10
                                                     :offset 'offset
                                                     :query  'events-query}}
                          :return    [:body :events]}]
          :iterator     {:next [:< [:state :req-count] 3]}}

         {:name     :events-with-artists
          :inputs   [:area-events]
          :setup    [{:type      :slicer
                      :name      :event-artists
                      :selectors {'events [:inputs :area-events]}
                      :params    {:sequence 'events
                                  :apply    [[:flatten {:by {:artist [:relations [:$/cat [:$/cond [:not-nil? :artist]] :artist]]}}]]}}]
          :actions  [{:type      :enrich
                      :name      :artist-details
                      :target    [:state :event-artists]
                      :when      [:not-nil? [:$enrich/item :artist :id]]
                      :action    :collet.actions.http/request
                      :selectors {'artist-id [:$enrich/item :artist :id]}
                      :params    {:url          [(http/musicbrainz-url "/artist/%s") 'artist-id]
                                  :accept       :json
                                  :as           :json
                                  :query-params {:inc "ratings"}}
                      :return    [:body]
                      :fold-in   [:artist]}]
          :iterator {:next [:true? [:$enrich/has-next-item]]}}

         {:name :rated-events
          :keep-state true
          :inputs [:events-with-artists]
          :setup [{:type      :slicer
                   :name      :events-with-ratings
                   :selectors {'events [:inputs :events-with-artists]}
                   :params    {:sequence 'events
                               :apply    [[:fold
                                           {:by            :id
                                            :rollup        [:artist]
                                            :rollup-except true}]]}}]
          :actions
          [{:type      :mapper
            :name      :event-rating
            :selectors {'ratings [:state :events-with-ratings]}
            :params    {:sequence 'ratings}}
           {:type :custom
            :name :event-with-rating
            :selectors {'event-ratings [:$mapper/item]}
            :params ['event-ratings]
            :fn
            '(fn
              [{:keys [artist] :as event}]
              (let
               [ratings
                (->>
                 artist
                 (map (comp :value :rating))
                 (filter number?))
                rating
                (if
                 (seq ratings)
                 (double
                  (/
                   (apply + ratings)
                   (count ratings)))
                 0)]
               (assoc event :rating rating)))}]
          :iterator {:next [:true? [:$mapper/has-next-item]]}}]}
       pipeline (collet/compile-pipeline pipeline-spec)
       run (tf/run-pipeline! pipeline {:city "London"})]

      (let [{:keys [area-events events-with-artists rated-events]} run
            events-with-artists-num (->> (mapcat :relations area-events)
                                         (filter (comp identity :artist))
                                         (count))
            events-no-artists-num   (->> area-events
                                         (filter (fn [{:keys [relations]}]
                                                   (not (some (comp identity :artist) relations))))
                                         (count))]
        (is (= 40 (count area-events))
            "40 events should be fetched")

        (is (= (+ events-with-artists-num events-no-artists-num)
               (count events-with-artists))
            "artists should have all the events with artists or not")

        (is (every? #(contains? % :artist) events-with-artists)
            "all artists should have an artist field")

        (is (= (->> area-events
                    (map :id)
                    (distinct)
                    (count)) ;; sometimes API returns same events in different pages
               (count rated-events))
            "should match the number of events fetched in the first step")

        (is (every? #(contains? % :rating) rated-events)
            "all events should have a rating")

        (is (every? #(and (number? (:rating %))
                          (<= 0 (:rating %) 5))
                    rated-events)
            "all ratings should be numbers")))))


(deftest managed-pagination-follows-request-shapes
  (doseq [[mode config second-request headers body]
          [[:page {} [:query-params "page"] {} {}]
           [:offset {:start 0 :step 2} [:query-params "offset"] {} {}]
           [:body-cursor
            {:next-path    [:body :next]
             :cursor-param [:body :cursor]
             :continuation {:url "http://fixture/continue" :body {}}}
            [:body] {} {:next "cursor"}]
           [:header-cursor {:next-header "X-Next"} [:query-params "cursor"] {"x-next" "cursor"} {}]
           [:body-url {:next-path [:body :next]} [:url] {} {:next "/continue"}]
           [:link {} [:url] {"Link" ["</previous>; rel=prev" "<?page=2>; type=\"application/json\"; rel=\"next\""]} {}]]]
    (let [seen     (atom [])
          expected (case mode
                     (:page :offset) 2
                     :body-cursor "{\"cursor\":\"cursor\"}"
                     :header-cursor "cursor"
                     :link "http://fixture/start?page=2"
                     "http://fixture/continue")]
      (with-redefs [hato/request
                    (fn [request]
                      (let [n (count (swap! seen conj request))]
                        {:status  200
                         :headers (if (= n 1) headers {})
                         :body    (json/write-json-str
                                   (if (= 1 n) (assoc body :items [{:id 1}]) {:items [{:id 2}] :done true}))}))]
        (let [result (sut/request {:url          "http://fixture/start"
                                   :as           :json
                                   :content-type :json
                                   :pagination   (merge {:mode       mode
                                                         :items-path [:body :items]
                                                         :until      [:true? [:body :done]]}
                                                        config)})]
          (is (= [1 2] (mapv :id (mapcat ds/rows (:body result)))))
          (is (= expected (get-in (second @seen) second-request))))))))


(deftest pagination-stops-before-reading-terminal-cursor
  (let [cursors   (atom [])
        responses [{:status 200 :body "{\"items\":[{\"id\":1}],\"cursors\":[\"second\"]}"}
                   {:status  201
                    :headers {"x-page" "last"}
                    :body    "{\"items\":[{\"id\":2}],\"cursors\":[],\"done\":true}"}]
        send      (fn [request]
                    (let [seen (swap! cursors conj (get-in request [:query-params "cursor"]))]
                      (nth responses (dec (count seen)))))
        response  (sut/request-with-transport {:url        "http://fixture/catalog"
                                               :as         :json
                                               :pagination {:mode       :body-cursor
                                                            :items-path [:body :items]
                                                            :next-path  [:body :cursors 0]
                                                            :until      [:true? [:body :done]]
                                                            :max-pages  2}}
                                              send)]
    (with-open [^Closeable pages (:body response)]
      (is (= [nil "second"] @cursors))
      (is (= {:status 201 :headers {"x-page" "last"}} (select-keys response [:status :headers])))
      (is (= [1 2] (mapv :id (mapcat ds/rows pages)))))))


(deftest pagination-spools-pages-before-fetching-the-next
  (let [paths        (atom [])
        reads        (atom [])
        written      (atom [])
        make-writer  arrow/make-writer
        read-batches arrow/read-arrow-record-batches
        request      hato/request
        exists?      #(Files/exists ^Path % (make-array LinkOption 0))]
    (with-redefs [arrow/make-writer (fn [path columns]
                                      (swap! paths conj path)
                                      (make-writer path columns))
                  arrow/read-arrow-record-batches (fn [path columns]
                                                    (swap! reads conj path)
                                                    (read-batches path columns))
                  hato/request      (fn [options]
                                      (swap! written conj (count (filter exists? @paths)))
                                      (request options))]
      (let [{:keys [status headers body]}
            (sut/request {:url        (http/url "/pagination/batches")
                          :as         :json
                          :pagination {:mode :page :items-path [:body :items]}})]
        (with-open [pages ^Closeable body]
          (is (= 200 status))
          (is (= "41" (get headers "x-page")))
          (is (= (vec (range 41)) @written))
          (is (= 40 (count pages)))
          (is (:ds-seq (meta pages)))
          (is (empty? @reads))
          (let [first-page (first pages)]
            (is (= [1 nil "two"] (get-in (first (ds/rows first-page)) [:a/b (keyword "key with space")])))
            (is (= [(first @paths)] @reads))
            (is (not (identical? first-page (first pages)))))
          (let [second-page (second pages)]
            (is (= #{:id :new-column} (set (ds/column-names second-page))))
            (is (= [nil] (vec (:new-column second-page)))))
          (is (= (vec (range 1 41)) (mapv #(get (first (ds/rows %)) :id) pages)))
          (stream/with-cursor [cur pages]
            (let [row      (first (ds/rows (first cur)))
                  deferred (delay (get-in row [:a/b (keyword "key with space")]))]
              (is (= (vec (range 2 41)) (mapv #(first (:id %)) cur)))
              (is (= [1 nil "two"] @deferred))))
          (is (= (vec (range 41)) @written)))
        (is (every? (complement exists?) @paths))
        (is (not (exists? (.getParent ^Path (first @paths)))))))))


(deftest pagination-releases-each-reader-and-revokes-pending-pages
  (let [reads     (atom [])
        read-page @#'sut/read-page]
    (with-redefs [sut/read-page (fn [dir index]
                                  (swap! reads conj index)
                                  (read-page dir index))]
      (with-open [^Closeable pages (:body (sut/request {:url        (http/url "/pagination/batches")
                                                        :as         :json
                                                        :pagination {:mode :page :items-path [:body :items]}}))]
        (let [a (.iterator ^Iterable pages)
              b (stream/open-cursor pages)]
          (is (instance? Closeable a))
          (is (= 40 (count pages)))
          (is (empty? @reads))
          (is (.hasNext a))
          (stream/close! a)
          (is (= 1 (first (:id (.next b)))))
          (is (.hasNext b))
          (is (= [0 0 1] @reads))
          (is (= 40 (count pages)))
          (stream/close! pages)
          (is (false? (.hasNext b)))
          (is (= "http-pagination-closed"
                 (try (stream/open-cursor pages)
                      (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))
          (is (= 40 (count pages)))
          (is (= [0 0 1] @reads)))))))


(deftest unread-pagination-tails-report-a-closed-source
  (let [pages (:body (sut/request-with-transport
                      {:url "http://fixture/items" :as :json :pagination {:mode :page}}
                      (fn [options]
                        {:status 200
                         :body   (if (< (get-in options [:query-params "page"]) 3) "[{\"id\":1}]" "[]")})))
        tail  (try (rest pages) (finally (stream/close! pages)))]
    (is (= "http-pagination-closed"
           (try (first tail)
                (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))))


(deftest pagination-waits-for-the-active-page-before-deletion
  (let [started   (promise)
        proceed   (promise)
        read-page @#'sut/read-page]
    (with-redefs [sut/read-page (fn [dir index]
                                  (deliver started dir)
                                  (deref proceed 5000 nil)
                                  (read-page dir index))]
      (with-open [^Closeable pages (:body (sut/request {:url        (http/url "/pagination/batches")
                                                        :as         :json
                                                        :pagination {:mode :page :items-path [:body :items] :until [:always-true]}}))]
        (let [reading   (future (try (first (:id (first pages))) (catch Throwable t t)))
              ^Path dir (deref started 3000 nil)
              closing   (future (stream/close! pages))]
          (try
            (is (some? dir))
            (is (= ::busy (deref closing 100 ::busy)))
            (is (Files/exists dir (make-array LinkOption 0)))
            (finally (deliver proceed true)))
          (is (= 1 (deref reading 3000 ::timeout)))
          (is (not= ::timeout (deref closing 3000 ::timeout)))
          (is (not (Files/exists dir (make-array LinkOption 0)))))))))


(deftest paginated-arrow-pages-preserve-string-keys-and-empty-results
  (let [options {:url        (http/url "/pagination/batches")
                 :as         :json
                 :keywordize false
                 :pagination {:mode :page :items-path [:body "items"] :until [:always-true]}}]
    (with-open [pages ^Closeable (:body (sut/request options))]
      (is (= [{"id" 1 "a/b" {"key with space" [1 nil "two"]}}]
             (vec (ds/rows (first pages))))))
    (let [empty-body (:body (sut/request (assoc-in options [:pagination :start] 41)))]
      (is (empty? empty-body))
      (is (:ds-seq (meta empty-body))))))


(deftest pagination-cleans-up-pages-on-limit-failure
  (let [directories (atom #{})
        make-writer arrow/make-writer]
    (with-redefs [arrow/make-writer (fn [^Path path columns]
                                      (swap! directories conj (.getParent path))
                                      (make-writer path columns))]
      (is (= "http-page-limit"
             (try
               (sut/request {:url        (http/url "/pagination/batches")
                             :as         :json
                             :pagination {:mode :page :items-path [:body :items] :max-pages 2}})
               (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))
      (is (= 1 (count @directories)))
      (is (not (Files/exists ^Path (first @directories) (make-array LinkOption 0)))))))


(deftest pagination-files-follow-task-lifetime
  (let [fetch   {:name    :fetch
                 :actions [{:name   :pages
                            :type   :collet.actions.http/request
                            :params {:url "http://fixture/pages" :as :json :pagination {:mode :page}}
                            :return [:body]}]}
        consume {:name       :consume
                 :inputs     [:fetch]
                 :keep-state true
                 :actions    [{:name      :rows
                               :type      :clj/identity
                               :selectors '{batches [:inputs :fetch]}
                               :params    '[batches]}]}
        fail    {:name :fail
                 :type :custom
                 :fn   '(fn [] (throw (ex-info "Failed after pagination" {})))}]
    (doseq [[scenario tasks output] [["artifact handoff" [fetch consume] :consume]
                                     ["transient completion preview" [fetch] :fetch]
                                     ["a later action fails" [(update fetch :actions conj fail) consume] nil]]]
      (testing scenario
        (let [pages       (atom nil)
              paths       (atom [])
              request     sut/request
              make-writer arrow/make-writer
              exists?     #(Files/exists ^Path % (make-array LinkOption 0))]
          (with-redefs [hato/request      (fn [options]
                                            (let [page (get-in options [:query-params "page"])]
                                              {:status 200 :body (json/write-json-str (if (<= page 2) [{:id page}] []))}))
                        sut/request       (fn [options]
                                            (let [response (request options)]
                                              ;; Hold a reference so GC cannot satisfy the cleanup assertions.
                                              (reset! pages (:body response))
                                              response))
                        arrow/make-writer (fn [path columns]
                                            (when (and (instance? Path path)
                                                       (.startsWith (str (.getFileName (.getParent ^Path path)))
                                                                    "collet-http-pages-"))
                                              (swap! paths conj path))
                                            (make-writer path columns))]
            (try
              (let [result (tf/run-pipeline! (collet/compile-pipeline {:name :pagination-lifetime :tasks tasks}) {})]
                (if output
                  (do
                    (is (= :done (:run/status result)))
                    (is (= [1 2] (mapv :id (mapcat ds/rows (get result output))))))
                  (do
                    (is (= :failed (:run/status result)))
                    (is (= "Failed after pagination" (get-in result [:run/error :message])))
                    (is (nil? (:consume result)))))
                (is (= 2 (count @paths)))
                (is (not-any? exists? @paths))
                (when-let [^Path path (first @paths)]
                  (is (not (exists? (.getParent path))))))
              (finally
               (when-let [^Closeable body @pages]
                 (.close body))))))))))


(deftest parallel-failure-keeps-http-pages-until-the-reader-finishes
  (let [started     (promise)
        failing     (promise)
        release     (promise)
        rows        (promise)
        written     (atom nil)
        make-writer arrow/make-writer
        exists?     #(and % (Files/exists ^Path % (make-array LinkOption 0)))
        task        {:name     :parallel-pages
                     :setup    [{:name   :pages
                                 :type   :collet.actions.http/request
                                 :params {:url        (http/url "/pagination/batches")
                                          :as         :json
                                          :pagination {:mode       :page
                                                       :items-path [:body :items]
                                                       :until      [:always-true]}}
                                 :return [:body]}]
                     :parallel {:range {:end 2} :threads 2}
                     :actions  [{:name      :read-pages
                                 :type      :custom
                                 :selectors '{item [:$parallel/item] pages [:state :pages]}
                                 :params    '[item pages]
                                 :fn        (fn [item pages]
                                              (if (zero? item)
                                                (do
                                                  (deref started 5000 nil)
                                                  (deliver failing true)
                                                  (throw (ex-info "Parallel branch failed" {})))
                                                (do
                                                  (deliver started pages)
                                                  (deref release 10000 ::timeout)
                                                  (deliver rows
                                                           (try (mapv :id (mapcat ds/rows pages))
                                                                (catch Exception e e))))))}]}]
    (with-redefs [arrow/make-writer (fn [path columns]
                                      (reset! written path)
                                      (make-writer path columns))]
      (let [result (future
                    (try (stream/with-resources (collet/execute-task task {}))
                         (catch Exception e (:cause (Throwable->map e)))))]
        (try
          (is (true? (deref failing 5000 false)))
          (is (= ::running (deref result 100 ::running)))
          (is (exists? @written))
          (deliver release true)
          (is (= [1] (deref rows 5000 ::timeout)))
          (is (= "Parallel branch failed" (deref result 5000 ::timeout)))
          (when-let [^Path path @written]
            (is (not (exists? (.getParent path)))))
          (is (= "http-pagination-closed"
                 (try (first (deref started 1000 nil))
                      (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))
          (finally
           (deliver release true)
           (deref rows 5000 ::timeout)
           (deref result 5000 ::timeout)))))))


(deftest managed-requests-distinguish-response-failures
  (doseq [[status body options code]
          [[200 "" {:empty-body :error} "empty-http-body"]
           [200 "{" {:empty-body :error} "invalid-json"]
           [200 "{\"x\":false}" {:response-spec [:map [:x :int]]} "invalid-http-response"]
           [429 "{}" {:retry {:max-retries 0}} "http-status"]
           [200 "{\"items\":[{\"id\":1}]}" {:pagination {:mode :page :items-path [:body :items] :max-pages 1}} "http-page-limit"]]]
    (with-redefs [hato/request (constantly {:status status :headers {} :body body})]
      (is (= code
             (try (sut/request (merge {:url "http://fixture" :as :json} options))
                  (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))))))


(defn- tracked-stream [on-close]
  (proxy [ByteArrayInputStream] [(byte-array [42])]
    (close [] (on-close))))


(deftest rejected-responses-close-the-body-and-redact-the-request
  (doseq [options [{} {:retry {}}]]
    (let [closed (atom 0)
          params (assoc options
                   :url "http://fixture"
                   :as :json
                   :headers {"Authorization" "Bearer synthetic"})
          send   (constantly {:status 503 :body (tracked-stream #(swap! closed inc))})
          data   (try (sut/request-with-transport params send)
                      (catch clojure.lang.ExceptionInfo e (ex-data e)))]
      (is (= {:code "http-status" :status 503 :collet/redact-params true} data))
      (is (= 1 @closed)))))


(deftest managed-retries-require-replayable-bodies
  (with-open [body (ByteArrayInputStream. (byte-array [42]))]
    (let [calls (atom 0)
          send  (fn [_] (swap! calls inc) {:status 200})
          opts  {:url "http://fixture" :method :post :retry {:max-retries 1}}]
      (doseq [payload [{:body body} {:multipart [{:name "file" :content body}]}]]
        (is (= "http-non-replayable-body"
               (try (sut/request-with-transport (merge opts payload) send)
                    (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))))
      (is (zero? @calls))
      (is (= 200
             (:status (sut/request-with-transport (assoc opts
                                                    :body body
                                                    :retry {})
                                                  send))))
      (is (= 1 @calls)))))


(deftest managed-retries-close-discarded-response-streams
  (doseq [accepted? [true false]]
    (let [closed (atom [])
          calls  (atom 0)
          send   (fn [_]
                   (let [n (swap! calls inc)]
                     (when (= n 2) (is (= [1] @closed)))
                     {:status  (if (= n 1) 429 503)
                      :headers {"Retry-After" (if (= n 1) "0" "60")}
                      :body    (tracked-stream #(swap! closed conj n))}))
          opts   {:url                  "http://fixture"
                  :as                   :stream
                  :unexceptional-status (if accepted? #{503} #{200})
                  :retry                {:max-retries 1 :max-delay-ms 0}}]
      (if accepted?
        (with-open [body ^java.io.InputStream (:body (sut/request-with-transport opts send))]
          (is (= [1] @closed))
          (is (= 42 (.read body))))
        (is (= "http-status"
               (try (sut/request-with-transport opts send)
                    (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))))
      (is (= 2 @calls))
      (is (= [1 2] @closed)))))


(deftest managed-retries-bound-retry-after-and-close-rejected-streams
  (doseq [header ["1" (str Long/MAX_VALUE) "Fri, 01 Jan 2100 00:00:00 GMT"]]
    (let [closed? (atom false)
          calls   (atom 0)
          opts    {:url "http://fixture" :as :stream :retry {:max-retries 1 :max-delay-ms 0}}
          send    (fn [_]
                    (swap! calls inc)
                    {:status 503 :headers {"Retry-After" header} :body (tracked-stream #(reset! closed? true))})]
      (is (= "http-retry-delay"
             (try (sut/request-with-transport opts send)
                  (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))
      (is (= 1 @calls))
      (is @closed?))))


(deftest managed-response-validation-releases-rejected-streams
  (let [closed? (atom false)
        sent    (atom 0)
        send    (fn [_]
                  (swap! sent inc)
                  {:status 200 :body (tracked-stream #(reset! closed? true))})
        opts    {:url "http://fixture" :as :stream}]
    (is (= "http-request-failed"
           (try (sut/request-with-transport (assoc opts :response-spec :unknown-schema) send)
                (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))
    (is (zero? @sent))
    (is (= "invalid-http-response"
           (try (sut/request-with-transport (assoc opts :response-spec :int) send)
                (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))
    (is @closed?)))


(deftest managed-retries-only-retry-transport-errors-when-enabled
  (doseq [transport? [true false]]
    (let [calls (atom 0)
          send  (fn [_]
                  (if (= 1 (swap! calls inc))
                    (throw (IOException. "fixture I/O failure"))
                    {:status 200}))
          opts  {:url "http://fixture" :retry {:max-retries 1 :backoff-ms 0 :transport? transport?}}]
      (if transport?
        (is (= 200 (:status (sut/request-with-transport opts send))))
        (is (= "http-transport-failed"
               (try (sut/request-with-transport opts send)
                    (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))))
      (is (= (if transport? 2 1) @calls)))))


(deftest managed-retries-and-oauth-replay-have-separate-budgets
  (let [grants (atom 0)
        sent   (atom [])
        closed (atom [])
        auth   {:type          :oauth2
                :token-url     "http://fixture/token"
                :client-id     (str (random-uuid))
                :client-secret "synthetic"
                :grant-type    :client_credentials}
        opts   {:url "http://fixture/resource" :as :stream :auth auth :retry {:max-retries 2 :backoff-ms 0}}
        send   (fn [{:keys [url headers]}]
                 (if (= url (:token-url auth))
                   {:status 200
                    :body   (json/write-json-str {:access_token (str (swap! grants inc)) :expires_in 3600})}
                   (let [n (count (swap! sent conj (get headers "Authorization")))]
                     (is (= (vec (range 1 n)) @closed))
                     {:status (get [503 401 503 401] (dec n) 200)
                      :body   (tracked-stream #(swap! closed conj n))})))]
    (is (= ["http-status" 401]
           (try (sut/request-with-transport opts send)
                (catch clojure.lang.ExceptionInfo e ((juxt :code :status) (ex-data e))))))
    (is (= ["Bearer 1" "Bearer 1" "Bearer 2" "Bearer 2"] @sent))
    (is (= 2 @grants))
    (is (= [1 2 3 4] @closed))))


(deftest oauth-does-not-replay-a-one-shot-body
  (with-open [body (ByteArrayInputStream. (byte-array [42]))]
    (let [sent    (atom [])
          closed? (atom false)
          auth    {:type          :oauth2
                   :token-url     "http://fixture/token"
                   :client-id     (str (random-uuid))
                   :client-secret "synthetic"
                   :grant-type    :client_credentials}
          send    (fn [{:keys [url]}]
                    (swap! sent conj url)
                    (if (= url (:token-url auth))
                      {:status 200 :body (json/write-json-str {:access_token "token" :expires_in 3600})}
                      {:status 401 :body (tracked-stream #(reset! closed? true))}))]
      (is (= "http-non-replayable-body"
             (try (sut/request-with-transport {:url    "http://fixture/resource"
                                               :method :post
                                               :as     :stream
                                               :body   body
                                               :auth   auth}
                                              send)
                  (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))
      (is (= ["http://fixture/token" "http://fixture/resource"] @sent))
      (is @closed?))))


(deftest managed-requests-refuse-to-send-authentication-to-another-origin
  (let [seen (atom [])]
    (with-redefs [hato/request (fn [request]
                                 (swap! seen conj (:url request))
                                 {:status  200
                                  :headers {"Link" "<http://other.test/next>; rel=next"}
                                  :body    "[{\"id\":1}]"})]
      (is (= "http-origin-changed"
             (try (sut/request {:url        "http://fixture"
                                :as         :json
                                :auth       {:type :bearer :value "synthetic"}
                                :pagination {:mode :link}})
                  (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))
      (is (= ["http://fixture"] @seen)))))


(deftest poll-and-pagination-reject-one-shot-body-replays
  (doseq [[invoke params replies]
          [[sut/poll {:poll {:until [:true? [:body :ready]] :interval-ms 1}}
            ["{\"ready\":false}" "{\"ready\":true}"]]
           [sut/request {:pagination {:mode :page}}
            ["[{\"id\":1}]" "[]"]]]]
    (with-open [payload (ByteArrayInputStream. (byte-array [1 2 3]))]
      (let [sizes (atom [])
            opts  (merge {:url "http://fixture" :method :post :as :json :body payload} params)]
        (with-redefs [hato/request (fn [{:keys [body]}]
                                     (let [seen (swap! sizes conj (alength (.readAllBytes ^InputStream body)))]
                                       {:status 200 :body (nth replies (dec (count seen)))}))]
          (is (= "http-non-replayable-body"
                 (try (stream/with-resources (:status (invoke opts)))
                      (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))
          (is (= [3] @sizes)))))))


(deftest pagination-allows-a-replayable-continuation-after-a-one-shot-body
  (with-open [payload (ByteArrayInputStream. (byte-array [1 2 3]))]
    (let [bodies (atom [])
          send   (fn [{:keys [body]}]
                   (let [seen (swap! bodies conj body)]
                     {:status 200 :body (if (= 1 (count seen)) "[{\"id\":1}]" "[]")}))]
      (with-open [^Closeable pages (:body (sut/request-with-transport
                                           {:url        "http://fixture"
                                            :method     :post
                                            :as         :json
                                            :body       payload
                                            :pagination {:mode :page :continuation {:body "next"}}}
                                           send))]
        (is (= [payload "next"] @bodies))
        (is (= [1] (mapv :id (mapcat ds/rows pages))))))))


(deftest poll-rejects-unsupported-options-before-sending
  (let [sent    (atom 0)
        options {:url "http://fixture" :as :json :poll {:until [:always-true]}}]
    (with-redefs [hato/request (fn [_]
                                 (swap! sent inc)
                                 {:status 200 :body "[]"})]
      (doseq [unsupported [{:as :stream}
                           {:as :auto}
                           {:pagination {:mode :link}}
                           {:async? true}
                           {:middleware []}
                           {:middleware [identity]}]]
        (is (= "invalid-http-poll"
               (try (:status (sut/poll (merge options unsupported)))
                    (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))
            (pr-str unsupported)))
      (is (zero? @sent)))))


(deftest poll-rejects-an-unexpected-live-body
  (let [closed  (atom 0)
        options {:url "http://fixture" :as :text :poll {:until [:always-true]}}]
    (with-redefs [hato/request (constantly {:status 200 :body (tracked-stream #(swap! closed inc))})]
      (is (= "invalid-http-poll-response"
             (try (:status (sut/poll options))
                  (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))
      (is (= 1 @closed)))))


(deftest poll-returns-the-final-materialized-response
  (let [workers (atom [])
        options {:url        "http://fixture"
                 :as         :json
                 :async?     false
                 :middleware nil
                 :poll       {:until [:true? [:body :ready]] :interval-ms 1}}]
    (with-redefs [hato/request (fn [_]
                                 (let [calls (swap! workers conj (Thread/currentThread))]
                                   {:status  200
                                    :headers {"X-Job" "ready"}
                                    :body    (if (= 1 (count calls))
                                               "{\"ready\":false}"
                                               "{\"ready\":true,\"count\":2}")}))]
      (stream/with-resources
       (is (= {:status 200 :headers {"X-Job" "ready"} :body {:ready true :count 2}}
              (sut/poll options)))
       (is (empty? @stream/*resources*))))
    (is (= 2 (count @workers)))
    (is (= 1 (count (distinct @workers))))
    (is (every? #(.isVirtual ^Thread %) @workers))))


(deftest poll-interrupts-blocked-work-and-stops-further-sends
  (doseq [cancel? [false true]
          status  [200 503]]
    (testing (str (if cancel? "caller cancellation" "deadline") " with late status " status)
      (let [caller      (promise)
            worker      (promise)
            release     (promise)
            interrupted (promise)
            requests    (atom 0)
            options     {:url   "http://fixture"
                         :as    :json
                         :retry {:max-retries 1 :backoff-ms 0}
                         :poll  {:until       [:true? [:body :ready]]
                                 :interval-ms 10
                                 :deadline-ms (if cancel? 10000 500)}}]
        (with-redefs [hato/request (fn [_]
                                     (when (> (swap! requests inc) 1)
                                       (throw (ex-info "Poll sent a request after cancellation." {})))
                                     (deliver worker (Thread/currentThread))
                                     (loop []
                                       (when (false? (try (deref release 5000 ::timeout)
                                                          (catch InterruptedException _
                                                            (deliver interrupted true)
                                                            false)))
                                         (recur)))
                                     {:status status :body "{\"ready\":false}"})]
          (let [result                (future
                                       (deliver caller (Thread/currentThread))
                                       (try (sut/poll options)
                                            (catch InterruptedException _ ::interrupted)
                                            (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))
                ^Thread worker-thread (deref worker 3000 nil)]
            (try
              (is (some? worker-thread))
              (when (and cancel? worker-thread)
                (.interrupt ^Thread @caller))
              (is (= (if cancel? ::interrupted "http-poll-timeout") (deref result 3000 ::timeout)))
              (is (true? (deref interrupted 1000 false)))
              (finally
               (deliver release true)
               (when worker-thread (.join worker-thread 2000))
               (deref result 5000 ::timeout)))
            (is (= 1 @requests))))))))


(deftest poll-deadline-includes-interval-and-retry-waits
  (doseq [[status headers retry] [[200 {} {}]
                                  [503 {"Retry-After" "2"} {:max-retries 1}]]]
    (let [requests (atom 0)
          worker   (promise)
          opts     {:url   "http://fixture"
                    :as    :json
                    :retry retry
                    :poll  {:until [:true? [:body :ready]] :interval-ms 2000 :deadline-ms 300}}]
      (with-redefs [hato/request (fn [_]
                                   (deliver worker (Thread/currentThread))
                                   (when (> (swap! requests inc) 1)
                                     (throw (ex-info "Poll exceeded its wait budget." {})))
                                   {:status status :headers headers :body "{\"ready\":false}"})]
        (is (= "http-poll-timeout"
               (try (sut/poll opts)
                    (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))
        (when-some [^Thread thread (deref worker 1000 nil)]
          (.join thread 1000)
          (is (not (.isAlive thread))))
        (is (= 1 @requests))))))


(defn- hold-poll-carrier!
  ([]
   (hold-poll-carrier! 750 (constantly false)))
  ([millis released?]
   (let [start (System/nanoTime)
         nanos (* millis 1000000)]
     (while (and (not (released?)) (< (- (System/nanoTime) start) nanos))
       (Thread/onSpinWait)))))


(defn- schedule-poll-caller-delay [delay!]
  (let [ready (promise)
        start (promise)]
    (Thread/startVirtualThread
     (fn []
       (deliver ready true)
       (when (true? (deref start 3000 false))
         (delay!))))
    (assert (true? (deref ready 3000 false)))
    #(deliver start true)))


(defn poll-with-delayed-caller [status]
  (let [result  (promise)
        sent    (atom 0)
        delay!  (if (= status 200)
                  (schedule-poll-caller-delay hold-poll-carrier!)
                  hold-poll-carrier!)
        options {:url   "http://fixture"
                 :as    :json
                 :retry {:max-retries 1 :backoff-ms 0}
                 :poll  {:until [:always-true] :deadline-ms 500}}]
    (with-redefs [hato/request (fn [_]
                                 (let [attempt (swap! sent inc)]
                                   (when (= 1 attempt)
                                     ;; Occupy the sole carrier before a result or retry can wake the caller.
                                     (delay!))
                                   {:status (if (= 1 attempt) status 200) :body "{}"}))]
      (Thread/startVirtualThread
       (fn []
         (deliver result
                  (try (:status (sut/poll options))
                       (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))))
      [(deref result 5000 ::timeout) @sent])))


(defn poll-cancelled-after-completion []
  (let [caller-delayed (promise)
        release-delay? (atom false)
        delay-caller!  (schedule-poll-caller-delay #(do (deliver caller-delayed true)
                                                        (hold-poll-carrier! 1500 (fn [] @release-delay?))))
        result         (promise)
        options        {:url  "http://fixture"
                        :as   :json
                        :poll {:until [:always-true] :deadline-ms 3000}}]
    (with-redefs [hato/request (fn [_]
                                 (delay-caller!)
                                 {:status 200 :body "{}"})]
      (let [caller (Thread/startVirtualThread
                    (fn []
                      (deliver result
                               (try (:status (sut/poll options))
                                    (catch InterruptedException _ ::interrupted)))))]
        (try
          (when (true? (deref caller-delayed 2500 false))
            (.interrupt caller))
          (finally (reset! release-delay? true)))
        (deref result 2500 ::timeout)))))


(deftest poll-deadline-holds-when-the-caller-cannot-resume
  (let [probe '(do
                (require 'collet.actions.http-test)
                (prn
                 [(mapv collet.actions.http-test/poll-with-delayed-caller [200 503])
                  (collet.actions.http-test/poll-cancelled-after-completion)]))
        {:keys [exit out err]}
        (shell/sh (str (System/getProperty "java.home") "/bin/java")
                  "-Djdk.virtualThreadScheduler.parallelism=1"
                  "-Djdk.virtualThreadScheduler.maxPoolSize=1"
                  "-cp"
                  (System/getProperty "java.class.path")
                  "clojure.main"
                  "-e"
                  (pr-str probe))]
    (is (zero? exit) err)
    (when (zero? exit)
      (let [[[late-success late-retry] cancelled] (edn/read-string out)]
        (is (= ["http-poll-timeout" 1] late-success) "Reject a value observed after the deadline.")
        (is (= ["http-poll-timeout" 1] late-retry) "Do not retry after the deadline.")
        (is (= ::interrupted cancelled) "Honor interruption even if the task completed.")))))


(deftest poll-reports-a-terminal-failure
  (with-redefs [hato/request (constantly {:status 200 :body "failed"})]
    (is (= "http-poll-failed"
           (try (sut/poll {:url  "http://fixture"
                           :poll {:until [:always-true] :fail-when [:= [:body] "failed"]}})
                (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))))


(deftest paginated-request-pages-follow-the-task-resource-scope
  (let [written     (atom nil)
        make-writer arrow/make-writer
        opts        {:url        "http://fixture"
                     :as         :json
                     :pagination {:mode :link}}]
    (with-redefs [hato/request      (constantly {:status 200 :body "[{\"id\":1}]"})
                  arrow/make-writer (fn [path columns]
                                      (reset! written path)
                                      (make-writer path columns))]
      (with-open [^Closeable pages (stream/with-resources
                                    (let [pages (:body (sut/request opts))]
                                      (is (= [1] (mapv :id (mapcat ds/rows pages))))
                                      pages))]
        (let [^Path file @written]
          (is (not (Files/exists (.getParent file) (make-array LinkOption 0)))))
        (is (= "http-pagination-closed"
               (try (first pages)
                    (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))))))


(deftest oauth-refresh-is-shared-and-a-rejected-token-is-replaced-once
  (let [grants  (atom [])
        auth    {:type          :oauth2
                 :token-url     "http://fixture/oauth"
                 :client-id     (str (random-uuid))
                 :client-secret "synthetic"
                 :refresh-token "initial"}
        request {:url "http://fixture/resource" :as :json :auth auth}]
    (with-redefs [hato/request
                  (fn [{:keys [url form-params headers]}]
                    (if (= url (:token-url auth))
                      (let [n (count (swap! grants conj (:refresh_token form-params)))]
                        {:status 200
                         :body   (json/write-json-str {:access_token  (str "token-" n)
                                                       :refresh_token (str "refresh-" n)
                                                       :expires_in    3600})})
                      (if (= "Bearer token-1" (get headers "Authorization"))
                        {:status 401 :body "{}"}
                        {:status 200 :body "{\"ok\":true}"})))]
      (let [jobs (mapv (fn [_] (future (sut/request request))) (range 8))]
        (is (every? #(= {:ok true} (:body (deref % 5000 nil))) jobs))
        (is (= ["initial" "refresh-1"] @grants))))))
