(ns collet.actions.http
  (:require
   [charred.api :as charred]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [collet.action :as action]
   [collet.arrow :as arrow]
   [collet.conditions :as conditions]
   [collet.schema :as schema]
   [collet.select :as select]
   [collet.stream :as stream]
   [collet.utils :as utils]
   [diehard.core :as dh]
   [diehard.rate-limiter :as rl]
   [hato.client :as hato]
   [malli.core :as m]
   [tech.v3.dataset :as ds])
  (:import
   [java.io Closeable IOException InputStream Reader StringReader StringWriter]
   [java.lang AutoCloseable]
   [java.net URI]
   [java.net.http HttpClient HttpClient$Redirect HttpRequest$BodyPublisher]
   [java.nio.charset StandardCharsets]
   [java.nio.file Files Path]
   [java.nio.file.attribute FileAttribute]
   [java.time ZonedDateTime]
   [java.time.format DateTimeFormatter]
   [java.util.concurrent Callable ExecutionException FutureTask TimeUnit TimeoutException]))


(defn read-json
  "Reads a JSON object from an input stream and optionally keywordizes keys."
  [input keywordize]
  (when (some? input)
    (with-open [^Reader rdr (if (string? input)
                              (StringReader. input)
                              (io/reader input))]
      (if keywordize
        (charred/read-json rdr :key-fn keyword)
        (charred/read-json rdr)))))


(defn- failure [code message]
  (ex-info message {:code code :collet/redact-params true}))


(defn- close-body! [response]
  (when (instance? Closeable (:body response))
    (.close ^Closeable (:body response))))


(defn wrap-rate-limiter
  "Wraps a function with a rate limiter if one is provided in the options."
  [func]
  (fn [{::keys [rate-limiter] :as options}]
    (if (some? rate-limiter)
      (dh/with-rate-limiter {:ratelimiter rate-limiter}
        (func (dissoc options ::rate-limiter)))
      (func options))))


(def unexceptional-status?
  #{200 201 202 203 204 205 206 207 300 301 302 303 304 307 308})


(defn unexceptional-request-status?
  "Returns true if the request status is not an exception.
   By default, the following statuses are considered unexceptional:
   200, 201, 202, 203, 204, 205, 206, 207, 300, 301, 302, 303, 304, 307, 308.
   List of unexceptional statuses can be overridden by setting the :unexceptional-status key in the request map."
  [req status]
  ((or (:unexceptional-status req) unexceptional-status?)
   status))


(defn- check-response! [options {:keys [status error] :as response}]
  (when (or (some? error) (not (unexceptional-request-status? options status)))
    (let [message            (if status
                               (str "HTTP request failed with status " status ".")
                               "HTTP request failed.")
          ^Throwable failure (ex-info message {:code                 "http-status"
                                               :status               status
                                               :collet/redact-params true})]
      (try (close-body! response)
           (catch Exception cleanup-error (.addSuppressed failure cleanup-error)))
      (throw failure)))
  response)


(defn wrap-unexceptional-status
  "Wraps a function with a check for unexceptional statuses.
   If the status is not unexceptional, throws an exception."
  [func]
  (fn [req]
    (check-response! req (func req))))


(def ^:private ^:dynamic *transport* nil)


(defn- require-synchronous-request! [options]
  (when (:async? options)
    (throw (failure "invalid-http-options" "HTTP request requires synchronous transport."))))


(def ^:private send-request!
  (wrap-rate-limiter (fn [request]
                       (require-synchronous-request! request)
                       ((or *transport* hato/request) request))))


(def http-request
  (wrap-unexceptional-status send-request!))


(def auth-spec
  [:multi {:dispatch :type}
   [:basic [:map
            [:username :string]
            [:password :string]]]
   [:bearer [:map
             [:value :string]]]
   [:api-key [:map
              [:name :string]
              [:value :string]
              [:in {:optional true} [:enum :header :query]]]]
   [:oauth2
    [:map
     [:token-url :string]
     [:client-id :string]
     [:client-secret :string]
     [:refresh-token {:optional true} :string]
     [:grant-type {:optional true} [:enum :refresh_token :client_credentials]]
     [:scope {:optional true} [:or :string [:vector :string]]]]]])


(def pagination-spec
  [:map
   [:mode [:enum :page :offset :body-cursor :header-cursor :body-url :link]]
   [:items-path {:optional true} select/select-path]
   [:next-path {:optional true} select/select-path]
   [:next-header {:optional true} :string]
   [:cursor-param {:optional true} [:vector :any]]
   [:start {:optional true} :int]
   [:step {:optional true} pos-int?]
   [:max-pages {:optional true} pos-int?]
   [:until {:optional true} conditions/condition?]
   [:continuation {:optional true} map?]])


(def retry-spec
  [:map [:max-retries {:optional true} nat-int?]
   [:statuses {:optional true} [:set :int]]
   [:backoff-ms {:optional true} nat-int?]
   [:max-delay-ms {:optional true} nat-int?]
   [:transport? {:optional true} :boolean]])


(def request-params-spec
  [:map
   [:url
    [:or :string
     [:catn [:template-string :string] [:substitution [:* :any]]]]]
   [:method {:optional true :default :get}
    [:enum :get :post :put :delete :head :options :trace]]
   [:body {:optional true} :any]
   [:auth {:optional true} auth-spec]
   [:pagination {:optional true} pagination-spec]
   [:retry {:optional true} retry-spec]
   [:empty-body {:optional true} [:enum :nil :error]]
   [:response-spec {:optional true} :any]
   [:keywordize {:optional true :default true}
    :boolean]
   [:as {:optional true}
    [:enum :json :auto :text :stream :byte-array]]
   [:content-type {:optional true}
    [:enum :json]]
   [:accept {:optional true}
    [:enum :json]]
   [:unexceptional-status {:optional true}
    [:set :int]]
   [:rate {:optional true}
    number?]
   [:basic-auth {:optional true}
    [:tuple :string :string]]])


(defn- url-string [url]
  (if (vector? url) (apply format url) url))


(defn- prepare-http-request
  [{:keys [body method as content-type accept basic-auth] :or {method :get} :as options}
   json-format]
  (cond-> (assoc options
            :method method
            :throw-exceptions false)
    (vector? basic-auth) (assoc :basic-auth {:user (first basic-auth) :pass (second basic-auth)})
    (vector? (:url options)) (update :url url-string)
    (= as :json) (assoc :as json-format)
    (= accept :json) (assoc-in [:headers "Accept"] "application/json")
    (= content-type :json) (assoc-in [:headers "Content-Type"] "application/json")
    (and (= content-type :json) (some? body) (not (string? body)))
    (assoc :body (charred/write-json-str body))))


(defn- decode-json-body [body {:keys [keywordize] :or {keywordize true}} allow-empty?]
  (try
    (let [content (cond (bytes? body)
                        (String. ^bytes body StandardCharsets/UTF_8)
                        (and allow-empty? (instance? InputStream body))
                        (with-open [^Reader reader (io/reader body :encoding "UTF-8")]
                          (let [text (StringWriter.)]
                            (io/copy reader text)
                            (str text)))
                        :else body)]
      (when-not (and allow-empty? (string/blank? content))
        (read-json content keywordize)))
    (catch Exception _
      (throw (failure "invalid-json" "HTTP response contains malformed JSON.")))))


(defn make-request
  "Make an HTTP request and return the response.
   The request map can contain the following keys:
   :url - the URL to request
   :method - the HTTP method to use (default - :get)
   :body - the request body
   :keywordize - keywordize the keys in the response (default - true)
   :as - the response format
   :content-type - the content type of the request
   :accept - the accept header of the request
   :unexceptional-status - a set of unexceptional statuses
   :rate - the rate limit for the request. How many requests per second are allowed.
   :basic-auth - a vector of username and password for basic authentication."
  {:malli/schema [:=> [:cat request-params-spec]
                  :any]}
  [{:keys [as http-client] :as options}]
  (let [request  (prepare-http-request (assoc options :http-client (or http-client {:redirect-policy :normal}))
                                       :stream)
        response (http-request request)]
    (cond-> response
      (= as :json) (update :body decode-json-body options false))))


(defn attach-rate-limiter
  "Attaches a rate limiter to the action spec if a rate is provided."
  [action-spec]
  (let [rate (get-in action-spec [:params :rate])]
    (cond-> action-spec
      (some? rate) (assoc-in [:params ::rate-limiter] (rl/rate-limiter {:rate rate})))))


(action/defaction prepare-request
  {::action/type    ::request
   ::action/multifn action/prep}
  [action-spec]
  (cond-> (attach-rate-limiter action-spec)
    (some #(contains? (:params action-spec) %) [:auth :basic-auth :headers])
    (assoc :collet/sensitive? true)))


(defn ->scope [scope]
  (cond->> scope (sequential? scope) (string/join " ")))


(def oauth2-params
  [:map
   [:url
    [:or :string
     [:catn [:template-string :string] [:substitution [:* :any]]]]]
   [:method {:optional true :default :post} [:enum :get :post]]
   [:client-id {:optional true} :string]
   [:client-secret {:optional true} :string]
   [:scope {:optional true} [:or :string [:+ :string]]]
   [:grant-type {:optional true} :string]
   [:auth-data {:optional true} map?]
   [:basic-auth {:optional true} [:tuple :string :string]]
   [:as {:optional true}
    [:enum :json :auto :text :stream :byte-array]]
   [:keywordize {:optional true} :boolean]])


(defn get-oauth2-token
  "Get an OAuth2 token using the provided credentials."
  {:malli/schema [:=> [:cat oauth2-params]
                  :any]}
  [{:keys [url method client-id client-secret scope grant-type auth-data as keywordize headers basic-auth]
    :or   {as :json keywordize true method :post}}]
  (make-request
   (utils/assoc-some {:url         url
                      :method      method
                      :form-params (->> (utils/assoc-some {}
                                          :client_id client-id
                                          :client_secret client-secret
                                          :grant_type grant-type
                                          :scope (->scope scope))
                                        (merge auth-data))
                      :as          as
                      :keywordize  keywordize}
     :basic-auth basic-auth
     :headers headers)))


(action/defaction oauth2
  "Obtain an OAuth2 access token"
  {::action/catalogue
   {:params-schema [:map
                    [:url [:or :string [:vector :any]]]
                    [:method {:optional true} [:enum :get :post]]
                    [:client-id {:optional true} :string]
                    [:client-secret {:optional true} :string]
                    [:scope {:optional true} [:or :string [:vector :any]]]
                    [:grant-type {:optional true} :string]
                    [:auth-data {:optional true} :map]
                    [:basic-auth {:optional true} [:tuple :string :string]]]
    :effects       "network request"
    :notes         ""
    :example       {:name      :token
                    :selectors {secret [:config :client-secret]}
                    :params    {:url           "https://example.test/token"
                                :client-secret secret}}}}
  [params]
  (get-oauth2-token params))


(def ^:private oauth-sessions
  (atom {}))


(defn- origin [url]
  (let [uri    (URI. url)
        scheme (some-> (.getScheme uri) string/lower-case)
        port   (.getPort uri)]
    (when-not (and (#{"http" "https"} scheme)
                   (.getHost uri)
                   (nil? (.getUserInfo uri)))
      (throw (failure "invalid-http-url" "Expected an HTTP(S) URL without user info.")))

    [scheme
     (string/lower-case (.getHost uri))
     (if (neg? port)
       (if (= scheme "https") 443 80)
       port)]))


(defn- header [response k]
  (some (fn [[name value]]
          (when (= (string/lower-case (clojure.core/name name))
                   (string/lower-case (clojure.core/name k)))
            (if (sequential? value)
              (first value)
              value)))
        (:headers response)))


(defn- decode-response [options response]
  (let [{:keys [as empty-body response-spec]} options
        decoded (if (= as :json)
                  (decode-json-body (:body response) options true)
                  (:body response))
        empty?  (or (nil? decoded)
                    (= "" decoded)
                    (and (bytes? decoded)
                         (zero? (alength ^bytes decoded))))
        body    (if empty?
                  (case empty-body
                    :error (throw (failure "empty-http-body" "Expected a nonempty HTTP response."))
                    :nil nil
                    decoded)
                  decoded)]
    (when response-spec
      (try
        (when-not (m/validate response-spec body)
          (throw (failure "invalid-http-response" "HTTP body does not match :response-spec.")))
        (catch Throwable error
          (try (close-body! {:body decoded})
               (catch Exception cleanup-error (.addSuppressed error cleanup-error)))
          (throw error))))
    (assoc (select-keys response [:status :headers]) :body body)))


(defn- managed-http-client [client]
  (let [client (or client {})]
    (cond
      (and (map? client)
           (= :never (or (:redirect-policy client) :never)))
      (assoc client :redirect-policy :never)

      (and (instance? HttpClient client)
           (= HttpClient$Redirect/NEVER (.followRedirects ^HttpClient client)))
      client

      :else
      (throw (failure "http-redirect-policy-conflict" "Managed HTTP requests require redirects to be disabled.")))))


(defn- raw-request [options]
  (-> (dissoc options :auth :pagination :retry :empty-body :response-spec :poll)
      (prepare-http-request :byte-array)
      (send-request!)))


(defn- oauth-token! [{:keys [token-url grant-type client-id client-secret refresh-token scope] :as auth} timeout rejected]
  (let [key     (select-keys auth [:token-url :grant-type :client-id :client-secret :scope :refresh-token])
        session (or (get @oauth-sessions key)
                    (get (swap! oauth-sessions #(if (contains? % key) % (assoc % key (atom nil)))) key))]
    (locking session
      (let [{:keys [token expires-at refresh] :as prior} @session
            now (System/currentTimeMillis)]
        (if (and token (< now expires-at) (not (identical? rejected prior)))
          prior
          (let [response (raw-request {:url         token-url
                                       :method      :post
                                       :as          :json
                                       :http-client {:redirect-policy :never}
                                       :timeout     timeout
                                       :form-params (utils/assoc-some
                                                      {:grant_type (name (or grant-type :refresh_token))}
                                                      :client_id client-id
                                                      :client_secret client-secret
                                                      :refresh_token (or refresh refresh-token)
                                                      :scope (->scope scope))})
                _        (when-not (<= 200 (:status response) 299)
                           (close-body! response)
                           (throw (failure "oauth-token-failed" "OAuth token exchange failed.")))
                {:keys [access_token expires_in refresh_token]} (:body (decode-response {:as :json} response))]
            (when-not (and (string? access_token)
                           (not (string/blank? access_token))
                           (pos-int? expires_in))
              (throw (failure "invalid-oauth-token" "OAuth response must contain a token and expiry.")))
            (reset! session {:token      access_token
                             :refresh    (or refresh_token refresh refresh-token)
                             :expires-at (+ now (* 1000 (max 0 (- expires_in 30))))})))))))


(defn- authorize [request token]
  (let [{:keys [type username password value name in]} (:auth request)]
    (case type
      nil request
      :basic (assoc request :basic-auth [username password])
      :api-key (assoc-in request [(if (= in :query) :query-params :headers) name] value)
      (:oauth2 :bearer)
      (-> request
          (update :headers
                  (fn [headers]
                    (into {} (remove #(= "authorization" (string/lower-case (clojure.core/name (key %))))) headers)))
          (assoc-in [:headers "Authorization"] (str "Bearer " (or (:token token) value))))
      ;; default
      (throw (failure "invalid-http-auth" "Unknown HTTP authentication type.")))))


(defn- retry-after-ms [response]
  (when-let [value (header response "retry-after")]
    (if (re-matches #"[+-]?[0-9]+" value)
      (*' 1000 (max 0 (bigint value)))
      (try (max 0
                (- (.toEpochMilli (.toInstant (ZonedDateTime/parse value DateTimeFormatter/RFC_1123_DATE_TIME)))
                   (System/currentTimeMillis)))
           (catch Exception _ nil)))))


(defn- require-replayable-body! [{:keys [body multipart]}]
  (let [one-shot? (fn [value]
                    (or (instance? InputStream value)
                        (instance? Reader value)
                        (instance? HttpRequest$BodyPublisher value)))]
    (when (or (one-shot? body) (some (comp one-shot? :content) multipart))
      (throw (failure "http-non-replayable-body" "Repeated HTTP requests require a replayable request body.")))))


(defn- request-attempt [{:keys [auth timeout] :as options} rejected]
  (let [send     (fn [token]
                   (try (raw-request (authorize options token))
                        (catch IOException e e)))
        token    (when (= :oauth2 (:type auth)) (oauth-token! auth timeout @rejected))
        response (send token)]
    (if (and token (nil? @rejected) (= 401 (:status response)))
      (do
        (close-body! response)
        (require-replayable-body! options)
        (vreset! rejected token)
        (send (oauth-token! auth timeout token)))
      response)))


(defn- retry-request [attempt {:keys [retry] :as options}]
  (let [{:keys [max-retries statuses backoff-ms max-delay-ms transport?]
         :or   {max-retries 0 statuses #{429 500 502 503 504} backoff-ms 250 max-delay-ms 30000}} retry
        ;; Failsafe stores the initial attempt and the retries in one int.
        max-retries (min max-retries (dec Integer/MAX_VALUE))]
    (if (pos? max-retries)
      (do
        (require-replayable-body! options)
        (dh/with-retry {:max-retries max-retries
                        :retry-if    (fn [result _] (some? (::retry-delay result)))
                        :delay-fn    (fn [result _] (::retry-delay result))}
          (let [response (attempt)]
            (if (and (< dh/*executions* max-retries)
                     (or (statuses (:status response))
                         (and transport? (instance? IOException response))))
              (do
                (close-body! response)
                (let [wait-ms (or (retry-after-ms response)
                                  (min max-delay-ms (* backoff-ms (Math/pow 2 dh/*executions*))))]
                  (when (> wait-ms max-delay-ms)
                    (throw (failure "http-retry-delay" "Retry-After exceeds the configured delay limit.")))
                  {::retry-delay (long wait-ms)}))
              response))))
      (attempt))))


(defn- request-once [{:keys [timeout response-spec] :or {timeout 30000} :as options}]
  (let [options  (cond-> (-> options
                             (assoc :timeout timeout)
                             (update :http-client managed-http-client))
                   response-spec (update :response-spec m/schema {:disable-sci true}))
        rejected (volatile! nil)
        response (retry-request #(request-attempt options rejected) options)]
    (when (instance? IOException response)
      (throw (failure "http-transport-failed" "HTTP transport failed.")))
    (decode-response options (check-response! options response))))


(defn- link-next [response]
  (let [links (->> (:headers response)
                   (filter #(= "link" (string/lower-case (name (key %)))))
                   (mapcat #(let [value (val %)] (if (sequential? value) value [value])))
                   (string/join ","))]
    (some (fn [[_ url params]]
            (when-let [[_ quoted unquoted] (re-find #";\s*rel\s*=\s*(?:\"([^\"]+)\"|([^;,\s]+))" params)]
              (when (some #{"next"} (string/split (or quoted unquoted) #"\s+"))
                url)))
          (re-seq #"<([^>]+)>([^<]*)" links))))


(defn- continuation-url [current next]
  (if (string/starts-with? next "?")
    (str (first (string/split current #"[?#]" 2)) next)
    (str (.resolve (URI. current) ^String next))))


(def ^:private page-columns
  ;; JSON rows may change shape or have nested, null or mixed-type values.
  {:version schema/schema-version
   :fields  [{:key :record-json :name "record-json" :type :string}
             {:key :keywordize :name "keywordize" :type :boolean}]})


(defn- page-path [^Path directory index]
  (.resolve directory (str index ".arrow")))


(defn- write-page! [directory index rows keywordize]
  (with-open [^Closeable writer (arrow/make-writer (page-path directory index) page-columns)]
    (arrow/write writer
                 (mapv (fn [row]
                         {:record-json (charred/write-json-str row)
                          :keywordize  keywordize})
                       rows))))


(defn- read-page [directory index]
  (stream/call-with-close
   (arrow/read-arrow-record-batches (page-path directory index) page-columns)
   (fn [batches]
     (ds/->dataset (mapv #(read-json (:record-json %) (:keywordize %)) (first batches))))))


(defn- file-backed-batches [directory size dispose]
  (if (zero? size)
    (do (dispose) (with-meta [] {:ds-seq true}))
    (stream/managed-view
     #(iteration identity :initk 0 :somef (fn [i] (< i size)) :kf inc :vf (partial read-page directory))
     {}
     dispose
     {:batch-count  size
      :closed-error #(failure "http-pagination-closed" "The pagination batches have been closed.")})))


(defn- next-page-request
  [{:keys [mode next-path next-header cursor-param step max-pages template done?]
    :or   {step 1 max-pages 100}}
   {:keys [request page-number position]}
   response rows]
  (when-not (if done? (done? response) (and (some? position) (empty? rows)))
    (let [cursor (case mode
                   (:page :offset) (+ position step)
                   (:body-cursor :body-url) (select/select next-path response)
                   :header-cursor (header response next-header)
                   :link (link-next response))]
      (cond
        (and (nil? cursor) (nil? done?)) nil
        (>= page-number max-pages) (throw (failure "http-page-limit" "Pagination exceeded its page limit."))
        (nil? cursor) (throw (failure "missing-http-cursor" "Pagination stopped before its termination condition."))
        :else {:request     (if (#{:body-url :link} mode)
                              (assoc template :url (continuation-url (url-string (:url request)) cursor))
                              (assoc-in template cursor-param cursor))
               :page-number (inc page-number)
               :position    (when (some? position) cursor)}))))


(defn- fetch-pages! [directory base options items-path first-page]
  (loop [{:keys [request] :as page} first-page
         batches 0]
    (when-not (= base (origin (url-string (:url request))))
      (throw (failure "http-origin-changed" "Pagination changed the request origin.")))

    (let [response (request-once request)
          [next-page batch-count]
          (try
            (let [rows        (or (select/select items-path response) [])
                  _ (when-not (and (sequential? rows) (every? map? rows))
                      (throw (failure "invalid-http-page" "Pagination items must be a sequence of records.")))
                  batch-count (if (seq rows)
                                (do (write-page! directory batches rows (get request :keywordize true)) (inc batches))
                                batches)]
              [(next-page-request options page response rows) batch-count])
            (finally
             (close-body! response)))]
      (if next-page
        (do (require-replayable-body! (:request next-page))
            (recur next-page (long batch-count)))
        [response batch-count]))))


(defn- paginated-request [{:keys [pagination] :as initial}]
  (let [{:keys [mode items-path cursor-param start until continuation]
         :or   {items-path [:body] start 1}} pagination
        base            (origin (url-string (:url initial)))
        position        (when (#{:page :offset} mode) start)
        next-param      (or cursor-param
                            [:query-params
                             (case mode
                               :offset "offset"
                               :page "page"
                               "cursor")])
        options         (assoc pagination
                          :cursor-param next-param
                          :template (merge initial continuation)
                          :done? (when until (conditions/compile-conditions until)))
        first-page      {:request     (cond-> initial (some? position) (assoc-in next-param position))
                         :page-number 1
                         :position    position}
        directory       (Files/createTempDirectory "collet-http-pages-" (make-array FileAttribute 0))
        dispose         #(stream/delete-tree! directory)
        [response size] (stream/on-failure dispose #(fetch-pages! directory base options items-path first-page))]
    (assoc response :body (file-backed-batches directory size dispose))))


(action/defaction request
  "Fetch data from an HTTP service"
  {::action/catalogue
   {:params-schema [:map
                    [:url [:or :string [:vector :any]]]
                    [:method {:optional true} [:enum :get :post :put :delete :head :options :trace]]
                    [:headers {:optional true} :map]
                    [:query-params {:optional true} :map]
                    [:unexceptional-status {:optional true} [:set :int]]
                    [:body {:optional true} :any]
                    [:keywordize {:optional true} :boolean]
                    [:as {:optional true} [:enum :json :auto :text :stream :byte-array]]
                    [:content-type {:optional true} [:enum :json]]
                    [:accept {:optional true} [:enum :json]]
                    [:rate {:optional true} number?]
                    [:auth {:optional true} :map]
                    [:pagination {:optional true} :map]
                    [:retry {:optional true} :map]
                    [:empty-body {:optional true} [:enum :nil :error]]
                    [:response-spec {:optional true} :any]
                    [:basic-auth {:optional true} [:tuple :string :string]]]
    :effects       "network; may write depending on method"
    :notes         "HTTP returns a response map. Use top-level :return [:body] for the decoded records. Select credentials from configuration and pass :basic-auth [username password]; Collet encodes the UTF-8 Authorization header. A preview display limit does not restrict HTTP response size. Use :auth for managed OAuth2 and bearer/API-key/Basic authentication. Use :pagination for page, offset, cursor or next-link traversal. See HTTP pagination and polling in the action guide."
    :example       {:name   :orders
                    :params {:url    "https://example.test/orders?limit=20"
                             :method :get
                             :as     :json}
                    :return [:body]}}}
  [options]
  (require-synchronous-request! options)
  (require-synchronous-request! (get-in options [:pagination :continuation]))
  (if (some #(contains? options %) [:auth :pagination :retry :empty-body :response-spec])
    (try
      (when-not (m/validate request-params-spec options)
        (throw (failure "invalid-http-options" "Invalid HTTP request parameters.")))

      (origin (url-string (:url options)))

      (if (:pagination options)
        (paginated-request options)
        (request-once options))

      (catch InterruptedException e (throw e))
      (catch Exception e
        (throw (if (:collet/redact-params (ex-data e))
                 e
                 (failure "http-request-failed" "HTTP request failed.")))))

    (make-request options)))


(defn request-with-transport
  "Run the request action with an invocation-local substitute for the HTTP client."
  [options transport]
  (binding [*transport* transport]
    (request options)))


(defn- materialized-poll-response [response]
  (let [body (:body response)]
    (when (instance? AutoCloseable body)
      (let [^Throwable error (failure "invalid-http-poll-response" "HTTP poll requires a materialized response body.")]
        (try (.close ^AutoCloseable body)
             (catch Exception cleanup-error
               (.addSuppressed error cleanup-error)))
        (throw error))))
  response)


(defn- poll-until [options complete? failed? interval-ms remaining!]
  (let [interval-nanos (.toNanos TimeUnit/MILLISECONDS interval-ms)]
    (loop []
      (let [response (materialized-poll-response (request options))]
        (remaining!)
        (cond
          (and failed? (failed? response))
          (throw (failure "http-poll-failed" "HTTP poll reached its failure condition."))

          (complete? response)
          response

          :else
          (do (require-replayable-body! options)
              (.sleep TimeUnit/NANOSECONDS (min interval-nanos (remaining!)))
              (recur)))))))


(defn- await-poll [deadline-ms run-poll]
  (let [deadline   (unchecked-add (System/nanoTime) (.toNanos TimeUnit/MILLISECONDS deadline-ms))
        timed-out  #(failure "http-poll-timeout" "HTTP poll exceeded its deadline.")
        cancelled? (volatile! false)
        remaining! (fn []
                     (when (or @cancelled? (Thread/interrupted))
                       (throw (InterruptedException. "HTTP poll was cancelled.")))
                     (let [nanos (unchecked-subtract deadline (System/nanoTime))]
                       (when-not (pos? nanos)
                         (throw (timed-out)))
                       nanos))
        transport  (or *transport* hato/request)
        send       (fn [options]
                     (remaining!)
                     (transport options))
        task       (FutureTask. ^Callable
                                (fn []
                                  (binding [*transport* send]
                                    (run-poll remaining!))))]
    (try
      (remaining!)
      (Thread/startVirtualThread task)
      (let [result (try (.get task (remaining!) TimeUnit/NANOSECONDS)
                        (catch TimeoutException _ (throw (timed-out)))
                        (catch ExecutionException error (.getCause error)))]
        ;; A completed task can be observed after the caller's deadline.
        (remaining!)
        (if (instance? Throwable result)
          (throw result)
          result))
      (finally
        (vreset! cancelled? true)
        (.cancel task true)))))


(action/defaction poll
  "Poll an HTTP endpoint until a response matches a condition"
  {::action/catalogue
   {:params-schema [:map
                    [:url [:or :string [:vector :any]]]
                    [:as {:optional true} [:enum :json :text :byte-array]]
                    [:poll
                     [:map
                      [:until [:vector :any]]
                      [:fail-when {:optional true} [:vector :any]]
                      [:interval-ms {:optional true} [:int {:min 1}]]
                      [:deadline-ms {:optional true} [:int {:min 1}]]]]]
    :effects       "network request"
    :notes
    "Returns a materialized JSON, text, or byte-array response. Polling uses synchronous requests with the default middleware. Use the HTTP request action for automatic decoding, streams, or pagination. The deadline covers all attempts and waits. Conditions read the full response map."
    :example       {:name   :wait
                    :params {:url  "https://example.test/job/1"
                             :as   :json
                             :poll {:until [:= [:body :status] "done"]}}
                    :return [:body]}}}
  [{:keys [poll] :as options}]
  (let [as        (get options :as :text)
        _         (when (or (contains? options :pagination) (not (#{:json :text :byte-array} as)))
                    (throw (failure "invalid-http-poll" "HTTP poll supports JSON, text, or byte-array responses. Use the HTTP request action for automatic decoding, streams, or pagination.")))
        _         (when (or (:async? options) (:middleware options))
                    (throw (failure "invalid-http-poll" "HTTP poll requires synchronous requests with the default middleware.")))
        {:keys [until fail-when interval-ms deadline-ms]
         :or   {interval-ms 1000 deadline-ms 120000}} poll
        _         (when-not (and (conditions/valid-condition? until)
                                 (or (nil? fail-when) (conditions/valid-condition? fail-when))
                                 (pos-int? interval-ms)
                                 (pos-int? deadline-ms))
                    (throw (failure "invalid-http-poll" "Polling requires a condition and positive interval and deadline.")))
        complete? (conditions/compile-conditions until)
        failed?   (when fail-when (conditions/compile-conditions fail-when))
        options   (assoc options
                    :as as
                    :retry (or (:retry options) {}))]
    (await-poll deadline-ms
                #(poll-until options complete? failed? interval-ms %))))


(defmethod action/prep ::poll
  [spec]
  (assoc (action/prep (assoc spec :type ::request)) :type ::poll))
