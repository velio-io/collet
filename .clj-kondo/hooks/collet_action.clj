(ns hooks.collet-action
  (:require [clj-kondo.hooks-api :as api]))


(defn- catalogue-key? [node]
  (when (api/keyword-node? node)
    (let [printed   (str node)
          [_ alias] (re-matches #"::(?:(.+)/)?catalogue" printed)]
      (or (= ":collet.action/catalogue" printed)
          (and (or alias (= "::catalogue" printed))
               (= 'collet.action (:ns (api/resolve {:name (symbol alias "defaction") :call true}))))))))


(defn- quote-catalogue [node]
  (if (api/map-node? node)
    (update node
            :children
            (fn [children]
              (into []
                    (mapcat (fn [[key value :as pair]]
                              (if (and (catalogue-key? key)
                                       (or (api/map-node? value) (= :namespaced-map (api/tag value))))
                                [key (api/list-node [(api/token-node 'quote) value])]
                                pair)))
                    (partition-all 2 children))))
    node))


(defn defaction [{:keys [node]}]
  (let [[_ handler & declaration] (:children node)
        handler                   (cond-> handler (:meta handler) (update :meta #(mapv quote-catalogue %)))
        forms                     (vec declaration)
        attr                      (if (api/string-node? (first forms)) 1 0)
        attr?                     (api/map-node? (get forms attr))
        body                      (get forms (if attr? (inc attr) attr))
        forms                     (cond-> forms
                                    attr? (update attr quote-catalogue)
                                    (and (api/list-node? body) (api/map-node? (peek forms)))
                                    (update (dec (count forms)) quote-catalogue))]
    {:node (with-meta
             (api/list-node [(api/token-node 'do)
                             (api/list-node (list* (api/token-node 'clojure.core/defn) handler forms))
                             (api/list-node [(api/token-node 'var) (api/token-node (api/sexpr handler))])])
             (meta node))}))
