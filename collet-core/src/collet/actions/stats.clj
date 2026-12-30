(ns collet.actions.stats
  (:require
   [collet.action :as action]
   [collet.actions.slicer :as slicer]
   [collet.stream :as stream]
   [collet.utils :as utils]
   [tech.v3.datatype.statistics :as stats]))


(def stats-params-spec
  [:map
   [:sequence [:or utils/dataset? [:fn sequential?]]]
   [:cat? {:optional true} :boolean]])


(defn- measure [dataset metrics]
  (reduce-kv
   (fn [result k [op column]]
     (let [stat-fn (case op
                     :sum stats/sum
                     :min stats/min
                     :max stats/max
                     :mean stats/mean
                     :median stats/median
                     :quartiles stats/quartiles)]
       (assoc result k (stat-fn (get dataset column)))))
   {}
   metrics))


(defn calc-stats
  "Calculates statistics for the given dataset based on the provided metrics.
   `:metrics` is a map of metric names to operations and columns. The operations
   are :sum :min :max :mean :median :quartiles."
  {:malli/schema [:=> [:cat stats-params-spec]
                  :any]}
  [{:keys [metrics cat? parse] data :sequence}]
  (let [dataset (utils/make-dataset (stream/writer-input data) {:cat? cat? :parse parse})]
    (if (or (utils/ds-seq? dataset) (stream/physical? dataset))
      ;; Concatenation shares column buffers. Keep their reader through
      ;; the last statistic, including median and quartiles.
      (stream/with-cursor [cursor dataset]
        (measure (slicer/concat-dataset-seq cursor (into #{} (map second) (vals metrics))) metrics))
      (measure dataset metrics))))


(action/defaction stats
  "Count and describe a sequence"
  {::action/type      :stats
   ::action/catalogue {:params-schema [:map [:sequence :any] [:cat? {:optional true} :boolean]]
                       :effects       "pure"
                       :notes         ""
                       :example       {:name :stats :selectors {rows [:inputs :load]} :params {:sequence rows}}}}
  [params]
  (calc-stats params))
