(ns collet.actions.mapper
  (:require
   [collet.action :as action]
   [collet.actions.common :as common]
   [collet.arrow :as collet.arrow]
   [collet.schema :as schema]
   [collet.stream :as stream]
   [collet.utils :as utils]
   [tech.v3.dataset :as ds]))


(def mapper-params-spec
  [:map
   [:sequence [:or utils/dataset? [:fn sequential?]]]
   [:cat? {:optional true} :boolean]])


(def mapper-state-spec
  [:map [:current :any] [:idx :int] [:next :boolean]])


(defn- row-state [state rows columns physical?]
  (let [decode (collet.arrow/input-decoder (schema/complete columns) physical?)]
    (with-meta state
               (cond-> (stream/schema-meta {::remaining rows} columns)
                 decode (assoc ::decode decode)))))


(defn- batch-state [input]
  ;; The cursor outlives this call. Its close hook travels only with the
  ;; private continuation, never in the action's visible result.
  (let [cursor (stream/open-cursor input)]
    (try
      (let [{:keys [columns physical? batches rows-count]} (stream/discover-batches cursor)
            ;; Mapped batches can replace different columns. Snapshot the
            ;; current batch's hints before lookahead crosses its boundary.
            hints (when (::schema/mapped? columns) (volatile! columns))
            rows  (if hints
                    (stream/rows batches #(do (vreset! hints (stream/schema %)) (ds/rows %)))
                    (stream/rows batches))]
        (cond-> (vary-meta (row-state (cond-> {} rows-count (assoc :rows-count rows-count)) rows columns physical?)
                           assoc
                           :collet/close
                           #(stream/close! cursor))
          hints (vary-meta assoc ::hints hints)))
      (catch Throwable t (stream/close-and-rethrow! cursor t)))))


(defn- initial-state [input cat?]
  (let [input (stream/writer-input input 2)]
    (if (utils/ds-seq? input)
      (batch-state input)
      (let [data (if (and (sequential? input) (not (counted? input)))
                   (if cat? (sequence cat input) input)
                   (try (utils/make-dataset input {:cat? cat?}) (catch Exception _ input)))]
        (if (ds/dataset? data)
          (row-state {:dataset data :rows-count (ds/row-count data)}
                     (ds/rows data)
                     (stream/schema data)
                     (stream/physical? data))
          (with-meta (if (counted? data) {:dataset data :rows-count (count data)} {})
                     (cond-> {::remaining data}
                       (stream/managed? input) (assoc :collet/close (:collet/close (meta input))))))))))


(defn map-sequence
  "Advance a row cursor. Only the next row is needed to decide whether to continue."
  {:malli/schema [:=> [:cat mapper-params-spec [:maybe mapper-state-spec]] mapper-state-spec]}
  [{:keys [cat?] input :sequence} prev-state]
  (let [state (or prev-state (initial-state input cat?))]
    (try
      (when (.isInterrupted (Thread/currentThread))
        (throw (InterruptedException. "Mapper traversal interrupted.")))
      (let [{::keys [remaining decode hints] :as metadata} (meta state)
            rows     (seq remaining)
            item     (first rows)
            ;; Lookahead can close a batch reader before the next action runs.
            row      (if (map? item)
                       (cond-> (into {} item) (:collet/close metadata) stream/detach-row)
                       item)
            current  (if (and rows decode) (decode row) row)
            metadata (if (and hints (not (identical? @hints (stream/metadata-schema metadata))))
                       (stream/schema-meta metadata @hints)
                       metadata)
            tail     (next rows)]
        (with-meta
          (assoc state
            :current current
            :idx (inc (get state :idx -1))
            :collet.mapper/empty? (nil? rows)
            :next (boolean tail))
          (if tail
            (assoc metadata ::remaining tail)
            (stream/schema-meta {} (stream/metadata-schema metadata)))))
      (catch Throwable t (stream/close-and-rethrow! state t)))))


(action/defaction mapper
  "Iterate over a sequence, exposing the current item"
  {::action/type      :mapper
   ::action/catalogue {:params-schema [:map [:sequence :any] [:cat? {:optional true} :boolean]]
                       :effects "pure"
                       :notes
                       "Advances one row with one-row lookahead. File-backed batch inputs supply an exact total only when metadata contains it."
                       :example {:name :mapper :selectors {rows [:inputs :load]} :params {:sequence rows}}}}
  [params prev-state]
  (map-sequence params prev-state))


(defmethod action/prep :mapper
  [action-spec]
  (common/prep-stateful-action action-spec))


(defmethod action/expand :mapper
  [task action]
  ;; Unwraps the mapper bindings and replaces the iterator with the mapper keys
  (let [action-name (:name action)]
    (utils/replace-all task
                       {:$mapper/item          [:state action-name :current]
                        :$mapper/has-next-item [:state action-name :next]})))
