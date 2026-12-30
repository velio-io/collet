(ns collet.actions.llm.client
  "Collet's synchronous, provider-neutral LLM boundary."
  (:require
   [charred.api :as json]
   [clojure.java.io :as io]
   [clojure.set :as set]
   [clojure.string :as str]
   [llm.sdk :as sdk]
   [llm.sdk.provider.auth :as auth]
   [malli.core :as m]
   [malli.json-schema :as json-schema])
  (:import
   [com.networknt.schema InputFormat Schema SchemaRegistry SpecificationVersion]
   [java.io ByteArrayOutputStream]
   [java.net URI]
   [java.util Base64]
   [java.util.concurrent CancellationException]
   [org.apache.tika Tika]))


(def ^:private operations
  {:chat           {:call sdk/complete :capability :chat :request-ns "request" :response-ns "response"}
   :decide         {:call sdk/decide :capability :decision :request-ns "decision" :response-ns "decision"}
   :embed          {:call sdk/embed :capability :embedding :request-ns "embed" :response-ns "embed"}
   :moderate       {:call sdk/moderate :capability :moderation :request-ns "moderation" :response-ns "moderation"}
   :rerank         {:call sdk/rerank :capability :rerank :request-ns "rerank" :response-ns "rerank"}
   :generate-image {:call sdk/generate-image :capability :image-generation :request-ns "image" :response-ns "image"}
   :transcribe     {:call sdk/transcribe :capability :transcription :request-ns "transcribe" :response-ns "response"}
   :speak          {:call sdk/speak :capability :tts :request-ns "speak" :response-ns "audio"}})


(defn- fail! [code message]
  (throw (ex-info message {:code code :collet/redact-params true})))


(def request-params-spec
  "Public input contract for a synchronous LLM operation."
  '[:and
    [:map
     [:provider :keyword]
     [:model [:string {:min 1}]]
     [:connection
      {:optional true}
      [:map
       {:closed true}
       [:api-key {:optional true} :string]
       [:auth-token {:optional true} :string]
       [:base-url {:optional true} :string]
       [:headers {:optional true} :map]
       [:timeout-ms {:optional true} [:int {:min 1}]]
       [:connect-timeout-ms {:optional true} [:int {:min 1}]]]]
     [:retry
      {:optional true}
      [:map
       {:closed true}
       [:max-attempts {:optional true} [:int {:min 1}]]
       [:budget-ms {:optional true} [:int {:min 1}]]
       [:base-delay-ms {:optional true} [:int {:min 0}]]
       [:max-delay-ms {:optional true} [:int {:min 0}]]
       [:jitter-ratio
        {:optional true}
        [:or [:int {:min 0 :max 1}] [:double {:min 0 :max 1}]]]]]
     [:provider-options {:optional true} :map]
     [:raw? {:optional true} :boolean]
     [:max-media-bytes {:optional true} [:int {:min 1}]]]
    [:multi
     {:dispatch :operation}
     [:chat
      [:map
       [:operation [:= :chat]]
       [:messages
        [:vector
         {:min 1}
         [:map
          [:role [:enum :system :developer :user :assistant :tool]]
          [:content {:optional true} [:or :string [:vector :map]]]
          [:tool-calls {:optional true} [:vector :map]]
          [:tool-call-id {:optional true} :string]
          [:name {:optional true} :string]
          [:provider-data {:optional true} :map]]]]
       [:tools {:optional true} [:vector :map]]
       [:tool-choice {:optional true} :any]
       [:temperature {:optional true} number?]
       [:top-p {:optional true} number?]
       [:max-tokens {:optional true} [:int {:min 1}]]
       [:stop {:optional true} [:or :string [:vector :string]]]
       [:response-format
        {:optional true}
        [:map
         [:type [:enum :malli :json-schema]]
         [:schema :any]
         [:name {:optional true} :string]]]
       [:reasoning {:optional true} :map]
       [:cache {:optional true} :map]
       [:metadata {:optional true} :map]]]
     [:decide
      [:map
       [:operation [:= :decide]]
       [:input [:or :string :map [:vector :any]]]
       [:questions [:map-of {:min 1} [:or :keyword :string] :map]]
       [:images {:optional true} [:map-of [:or :keyword :string] :map]]]]
     [:embed
      [:map
       [:operation [:= :embed]]
       [:input [:or :string [:vector {:min 1} :string]]]
       [:dimensions {:optional true} [:int {:min 1}]]
       [:encoding-format {:optional true} [:enum :float :base64]]
       [:user {:optional true} :string]]]
     [:moderate
      [:map
       [:operation [:= :moderate]]
       [:input [:or :string [:vector {:min 1} [:or :string :map]]]]]]
     [:rerank
      [:map
       [:operation [:= :rerank]]
       [:input :string]
       [:documents [:vector {:min 1} :string]]
       [:top-n {:optional true} [:int {:min 1}]]
       [:return-documents {:optional true} :boolean]]]
     [:generate-image
      [:map
       [:operation [:= :generate-image]]
       [:input :string]
       [:n {:optional true} [:int {:min 1}]]
       [:size {:optional true} :string]
       [:quality {:optional true} :keyword]
       [:style {:optional true} :keyword]
       [:response-format {:optional true} [:enum :url :b64_json]]
       [:user {:optional true} :string]]]
     [:transcribe
      [:map
       [:operation [:= :transcribe]]
       [:file :any]
       [:filename {:optional true} :string]
       [:language {:optional true} :string]
       [:prompt {:optional true} :string]
       [:temperature {:optional true} number?]
       [:response-format
        {:optional true}
        [:enum :json :text :srt :verbose_json :vtt :diarized_json]]
       [:timestamp-granularities {:optional true} [:set [:enum :segment :word]]]]]
     [:speak
      [:map
       [:operation [:= :speak]]
       [:input :string]
       [:voice {:optional true} [:or :string :map]]
       [:format {:optional true} [:enum :mp3 :opus :aac :flac :wav :pcm]]
       [:speed {:optional true} number?]
       [:instructions {:optional true} :string]]]]])


(def ^:private allowed-option-keys
  ;; The two Malli maps are open. Check their combined keys at the action boundary.
  (let [[_ [_ & common-fields] [_ _ & branches]] request-params-spec
        common-keys (into #{} (map first) common-fields)]
    (into {}
          (map (fn [[operation [_ & fields]]]
                 [operation (into common-keys (map first) fields)]))
          branches)))


(def ^:private valid-request? (delay (m/validator request-params-spec)))


(defn- sdk-keys [prefix fields]
  (update-keys fields #(keyword prefix (name %))))


(defn- plain-keys [entries]
  (into {} (map (fn [[k v]] [(keyword (name k)) v])) entries))


(defn- json-id [id]
  (if (keyword? id) (subs (str id) 1) id))


(defn- bounded-bytes [source limit]
  (with-open [in  (io/input-stream source)
              out (ByteArrayOutputStream.)]
    (let [buf (byte-array 8192)]
      (loop [total 0]
        (let [n (.read in buf)]
          (if (neg? n)
            (.toByteArray out)
            (do (when (> (+ total n) limit)
                  (fail! :llm/media-too-large "Media exceeds :max-media-bytes."))
                (.write out buf 0 n)
                (recur (+ total n)))))))))


(defn- inline-image [{:keys [file url base64 mime-type]} limit]
  (let [^bytes bytes (cond
                       file (bounded-bytes file limit)
                       base64 (do (when-not (and (string? base64) (<= (count base64) (* 4 (inc (quot limit 3)))))
                                    (fail! :llm/invalid-image "Invalid or oversized base64 image."))
                                  (.decode (Base64/getDecoder) ^String base64))
                       url (let [connection (.openConnection (.toURL (URI. url)))]
                             (.setConnectTimeout connection 10000)
                             (.setReadTimeout connection 30000)
                             (bounded-bytes (.getInputStream connection) limit)))
        mime         (or mime-type (.detect (Tika.) bytes))]
    (when (or (zero? (alength bytes))
              (> (alength bytes) limit)
              (not (#{"image/png" "image/jpeg" "image/webp" "image/gif"} mime)))
      (fail! :llm/invalid-image "Expected nonempty PNG, JPEG, WebP or GIF image data."))
    {:image/data (.encodeToString (Base64/getEncoder) bytes) :image/mime-type mime}))


(defn- image-part [{:keys [file url base64 detail] :as image} limit inline?]
  (when-not (= 1 (count (remove nil? [file url base64])))
    (fail! :llm/invalid-image "An image needs exactly one of :file, :url or :base64."))
  (when (and url (not (and (string? url) (#{"https" "http"} (.getScheme (URI. url))))))
    (fail! :llm/invalid-image "Image URLs must use HTTP or HTTPS."))
  (let [part (if (and url (not inline?)) {:image/url url} (inline-image image limit))]
    (cond-> (assoc part :part/type :image)
      detail (assoc :image/detail detail))))


(defn- message-part [part limit]
  (case (:type part)
    :text {:part/type :text :text (:text part)}
    :image (image-part part limit false)
    (fail! :llm/unsupported-content "Message parts must be text or images.")))


(defn- sdk-message [{:keys [content tool-calls] :as msg} limit]
  (cond-> (sdk-keys "message" (dissoc msg :content :tool-calls))
    (contains? msg :content)
    (assoc :message/content (if (vector? content) (mapv #(message-part % limit) content) content))
    tool-calls (assoc :message/tool-calls
                      (mapv #(assoc (sdk-keys "tool-call" %) :part/type :tool-call) tool-calls))))


(defn- structured-output [{:keys [type schema name] :or {name "result"}}]
  (let [malli?      (= :malli type)
        json-schema (if malli? (json-schema/transform schema) schema)]
    (doseq [node (tree-seq coll? seq json-schema)
            :when (map? node)
            [k ref] node
            :when (and ref (#{:$ref "$ref" :$dynamicRef "$dynamicRef" :$recursiveRef "$recursiveRef"} k))]
      (when-not (and (string? ref) (str/starts-with? ref "#"))
        (fail! :llm/invalid-schema "Only local JSON Schema references are supported.")))
    (let [registry (SchemaRegistry/withDefaultDialect SpecificationVersion/DRAFT_2020_12)]
      {:format       {:type :json_schema :name name :strict true :json-schema json-schema}
       :validator    (.getSchema registry ^String (json/write-json-str json-schema) InputFormat/JSON)
       :malli-schema (when malli? schema)})))


(defn- read-structured-output [{:keys [^Schema validator malli-schema]} ^String text]
  (let [[value :as validated]
        (try
          (when (and (not (str/blank? text)) (empty? (.validate validator text InputFormat/JSON)))
            (let [value (json/read-json text :key-fn keyword)]
              (when (or (nil? malli-schema) (m/validate malli-schema value))
                ;; JSON null and false can both satisfy the schema.
                [value])))
          (catch Exception _ nil))]
    (when-not validated
      (fail! :llm/invalid-structured-output "The model's output does not satisfy the requested schema."))
    value))


(defn- decision-questions [questions]
  (into {}
        (map (fn [[id {:keys [criteria] :as question}]]
               [(json-id id)
                (cond-> (update question :type keyword)
                  (map? criteria) (update :criteria update-keys json-id))]))
        questions))


(defn- decision-params [{:keys [images provider-options] :as params} limit]
  (let [assets (into {}
                     (map (fn [[id image]]
                            (let [{:image/keys [data mime-type]} (image-part image limit true)
                                  format (case mime-type
                                           "image/png" "png"
                                           "image/jpeg" "jpg"
                                           (fail! :llm/unsupported-image "Jev decisions accept PNG or JPEG images."))]
                              [(json-id id) {:type "image" :format format :data_base64 data}])))
                     images)
        params (-> params
                   (dissoc :images)
                   (set/rename-keys {:input :state})
                   (update :questions decision-questions))]
    (when (and (seq assets) (get-in provider-options [:extra_body :assets]))
      (fail! :llm/invalid-input "Supply images through :images, without overriding provider assets."))
    (cond-> params
      (seq assets) (assoc-in [:provider-options :extra_body :assets] assets))))


(defn- sdk-request [{:keys [operation input] :as options} request-ns limit structured]
  (let [params (dissoc options :operation :provider :connection :retry :raw? :max-media-bytes)]
    (sdk-keys request-ns
              (case operation
                :chat (cond-> (update params :messages #(mapv (fn [msg] (sdk-message msg limit)) %))
                        structured (assoc :response-format (:format structured)))
                :decide (decision-params params limit)
                (:embed :moderate) (-> (cond-> params (string? input) (update :input vector))
                                       (set/rename-keys {:input :inputs}))
                :rerank (set/rename-keys params {:input :query})
                :generate-image (set/rename-keys params {:input :prompt})
                (:transcribe :speak) params))))


(defn- chat-data [{:response/keys [parts finish-reason provider-data tool-calls]} structured]
  (let [text   (apply str (keep #(when (= :text (:part/type %)) (:text %)) parts))
        calls? (seq tool-calls)]
    (when (or (= :content-filter finish-reason)
              (:refusal provider-data)
              (some :safety/blocked parts))
      (fail! :llm/refusal "The provider refused this request."))
    (when (#{:length :incomplete} finish-reason)
      (fail! :llm/truncated "The provider returned incomplete output."))
    (when-not (or (seq text) calls?)
      (fail! :llm/invalid-response "The provider returned no text or tool calls."))
    (if (and structured (not calls?))
      (read-structured-output structured text)
      text)))


(defn- response-data [operation response structured]
  (case operation
    :chat (chat-data response structured)
    :decide {:answers (:decision/answers response)}
    :embed (:embed/vectors response)
    :moderate (mapv plain-keys (:moderation/results response))
    :rerank (mapv plain-keys (:rerank/results response))
    :generate-image (mapv plain-keys (:image/images response))
    :transcribe (plain-keys (filter #(= "transcription" (namespace (key %))) response))
    :speak {:bytes (:audio/bytes response) :content-type (:audio/content-type response)}))


(defn- envelope [{:keys [operation provider model raw?]}
                 {:response/keys [usage cost finish-reason parts tool-calls] :as response}
                 response-ns structured]
  (let [id             (get response (keyword response-ns "id"))
        reported-model (get response (keyword response-ns "model"))
        provider-data  (get response (keyword response-ns "provider-data"))]
    (cond-> {:provider  provider
             :model     (or reported-model model)
             :operation operation
             :data      (response-data operation response structured)}
      (some? id) (assoc :id id)
      (some? usage) (assoc :usage (plain-keys usage))
      (some? cost) (assoc :cost (plain-keys cost))
      (some? finish-reason) (assoc :finish-reason finish-reason)
      (some? provider-data) (assoc :provider-data provider-data)
      (seq tool-calls) (assoc :tool-calls (mapv #(plain-keys (dissoc % :part/type)) tool-calls))
      parts (assoc :parts parts)
      raw? (assoc :raw (or (get response (keyword response-ns "raw")) (:response/raw response))))))


(defn- check-capabilities! [{:keys [operation tools response-format provider-options images]} provider-id capabilities capability]
  (when-not (contains? capabilities capability)
    (fail! :llm/unsupported-capability "This provider does not support the requested operation."))
  (when (or (= :codex-backend provider-id)
            (some (fn [node]
                    (and (map? node)
                         (some #(true? (get node %)) [:stream :stream? "stream"])))
                  (tree-seq coll? seq provider-options)))
    (fail! :llm/unsupported-capability "Streaming backends and streaming options are outside this synchronous action."))
  (when (or (and tools (not (contains? capabilities :tools)))
            (and (= :chat operation) response-format (not (contains? capabilities :json-schema))))
    (fail! :llm/unsupported-capability "This provider does not support the requested chat feature."))
  (when (and (seq images) (not (#{:typesafe :openrouter} provider-id)))
    (fail! :llm/unsupported-capability "Image decisions require a Jev-compatible provider.")))


(defn request
  "Execute one synchronous operation. Retries are explicit; tools are returned as data."
  [{:keys [operation provider model connection retry max-media-bytes response-format images] :as options}]
  (try
    (when-not (and (@valid-request? options)
                   (not (str/blank? model))
                   (every? (allowed-option-keys operation) (keys options)))
      (fail! :llm/invalid-request "Parameters do not satisfy the operation schema."))
    (let [{:keys [call capability request-ns response-ns]} (operations operation)
          provider-id (get {:jev :typesafe :gemini :gemini-native} provider provider)
          profile     (sdk/provider-profile provider-id)]
      (when-not profile
        (fail! :llm/invalid-request "Unknown LLM provider."))
      (check-capabilities! options provider-id (:profile/capabilities profile) capability)
      (let [structured (when (and (= :chat operation) response-format) (structured-output response-format))
            request    (sdk-request options request-ns (or max-media-bytes 20971520) structured)
            config     (cond-> connection
                         (seq images) (update :headers #(auth/merge-headers % {"TypeSafe-Danger-Zone-Images" "true"})))
            response   (call provider-id request :config config :retry (when retry (sdk-keys "retry" retry)))]
        (envelope options response response-ns structured)))
    (catch InterruptedException _
      (.interrupt (Thread/currentThread))
      (throw (InterruptedException. "LLM request interrupted.")))
    (catch CancellationException _
      (throw (CancellationException. "LLM request cancelled.")))
    (catch Exception e
      ;; Provider exceptions can embed credentials, headers, media and nested causes.
      (let [data (ex-data e)]
        (throw (ex-info "LLM action failed."
                        (merge {:code                 (or (:code data) (:error/type data) :llm/request-failed)
                                :collet/redact-params true
                                :provider             provider
                                :operation            operation}
                               (select-keys data [:status :attempts :request-id :retry-after-ms])
                               (when-let [reason (get-in data [:error :error/reason])]
                                 {:reason reason}))))))))
