(ns collet.catalogue
  "Generate catalogue resources on the owning action package's classpath."
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [collet.action :as action]
   [collet.validation :as validation]
   [malli.core :as m]))


(defn- descriptor [coordinate type namespace contract]
  (let [{:keys [doc] :malli/keys [schema] ::action/keys [catalogue]} contract
        [arrow args result] schema
        inferred            (when (and (= :=> arrow) (= :cat (first args)) (= 2 (count args)))
                              {:params-schema (second args) :result-schema result})
        entry               (assoc (merge {:documentation "collet://docs/actions"} inferred catalogue) :type type)
        example             (assoc (:example entry) :type type)
        check               (validation/validate :action example {:descriptors [entry]})]
    (when-not (and (seq doc) (:params-schema entry) (:valid check))
      (throw (ex-info "Action catalogue requires documentation, a parameter schema, and a valid example"
                      {:type type :errors (:errors check)})))
    (when-let [schema (:result-schema entry)] (m/schema schema))
    (assoc entry
      :namespace (str namespace)
      :package (name coordinate)
      :coordinate (str coordinate)
      :purpose doc
      :example (pr-str example))))


(defn generate [{:keys [coordinate namespaces destination]}]
  (doseq [namespace namespaces] (require namespace))
  (let [registered (set namespaces)
        entries    (for [multifn       [action/action-fn action/prep action/expand]
                         [type method] (methods multifn)
                         :let          [{::action/keys [handler namespace]} (meta method)
                                        contract (meta handler)]
                         :when         (and (registered namespace) (contains? contract ::action/catalogue))]
                     (descriptor coordinate type namespace contract))
        text       (pr-str (vec (sort-by :type entries)))]
    (when (or (empty? entries) (not (apply distinct? (map :type entries))))
      (throw (ex-info "Expected generated catalogue entries with unique action types" {:package coordinate})))
    (edn/read-string text)
    (io/make-parents destination)
    (spit destination text)))
