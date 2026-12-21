(ns collet.actions.counter
  (:require
   [collet.action :as action]
   [collet.actions.common :as common]))


(defn do-count
  "Increment a counter by a step, up to a maximum value.
   Uses the previous state to determine the current state."
  [{:keys [start step end]
    :or   {start 0 step 1 end Integer/MAX_VALUE}}
   prev-state]
  (if (nil? prev-state)
    start
    (min (+ prev-state step) end)))


(action/defaction counter
  "Increment a stateful counter"
  {::action/type      :counter
   ::action/catalogue {:params-schema
                       [:map
                        [:start {:optional true} number?]
                        [:step {:optional true} number?]
                        [:end {:optional true} number?]]
                       :effects "pure"
                       :notes ""
                       :example {:name :page :params {:start 0 :step 1 :end 10}}}}
  [params prev-state]
  (do-count params prev-state))


(defmethod action/prep :counter
  [action-spec]
  (common/prep-stateful-action action-spec))
