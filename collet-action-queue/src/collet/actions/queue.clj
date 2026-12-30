(ns collet.actions.queue
  (:require
   [collet.action :as action]
   [collet.arrow :as arrow]
   [collet.stream :as stream]
   [collet.utils :as utils]
   [cues.queue :as q]
   [tech.v3.dataset :as ds]))


(def queue-action-spec
  [:map
   ;; A deep sequential validator would open the reader before the first write.
   [:input [:or map? utils/dataset? [:fn sequential?]]]
   [:queue-name :keyword]
   [:queue-path {:optional true} :string]
   [:roll-cycle {:optional true}
    [:enum :five-minutely :ten-minutely :twenty-minutely
     :fast-hourly :half-hourly :two-hourly :four-hourly :six-hourly
     :fast-daily :weekly]]])


(defn write-into-queue
  "Writes the input to the queue.
   Input can be a single message or a sequence of messages.
   Each message must be a Clojure map."
  {:malli/schema [:=> [:cat queue-action-spec]
                  :any]}
  [{::keys [appender] :keys [input]}]
  (let [input (stream/writer-input input)]
    (cond
      (or (ds/dataset? input) (utils/ds-seq? input))
      (stream/with-cursor [cursor input]
        (let [logical (arrow/batch-reader (stream/reader-meta cursor))]
          (doseq [batch   cursor
                  message (ds/rows (logical batch))]
            (q/write appender message))))

      (sequential? input)
      (stream/call-with-close
       input
       (fn [messages]
         (doseq [message messages]
           (when-not (map? message)
             (throw (ex-info "Queue messages must be maps." {})))
           (q/write appender message))))

      :else
      (q/write appender input))))


(defn attach-queue
  "Attaches a queue and an appender to the action spec.
   The `queue-name` is required, the `queue-path` and `roll-cycle` are optional.
   `roll-cycle` option can be :twenty-minutely, :six-hourly, :four-hourly, :fast-daily, :ten-minutely, :weekly, :five-minutely, :two-hourly, :half-hourly, :fast-hourly"
  [action-spec]
  (let [{:keys [queue-name queue-path roll-cycle]
         :or   {roll-cycle :fast-daily
                queue-path "tmp/queues"}} (:params action-spec)
        queue    (q/queue queue-name {:queue-path queue-path :roll-cycle roll-cycle})
        appender (q/appender queue)]
    (-> action-spec
        (assoc-in [:params ::queue] queue)
        (assoc-in [:params ::appender] appender))))


(action/defaction enqueue
  "Append records to a persistent queue"
  {::action/catalogue {:params-schema
                       [:map
                        [:input :any]
                        [:queue-name :keyword]
                        [:queue-path {:optional true} :string]
                        [:roll-cycle {:optional true} :keyword]]
                       :effects "filesystem write; opens queue during preparation"
                       :notes ""
                       :example {:name :enqueue :params {:input [{:total 10}] :queue-name :totals}}}}
  [params]
  (write-into-queue params))


(defmethod action/prep ::enqueue
  [action-spec]
  (attach-queue action-spec))
