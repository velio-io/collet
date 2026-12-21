(ns collet.action
  (:import
   [clojure.lang MultiFn]))


;; prepare action for execution
(defmulti prep
  "Prepare or modify the action spec before the execution.
   Should return a valid action spec."
  :type)


(defmethod prep :default
  [action-spec]
  action-spec)


;; expand action spec on the task
(defmulti expand
  "You can modify the task spec based on the action spec.
   Should return a valid task spec."
  (fn [_task-spec action-spec]
    (:type action-spec)))


(defmethod expand :default
  [task-spec _action-spec]
  task-spec)


;; main action function
(defmulti action-fn
  "Returns a function that performs the action."
  :type)


(defmacro defaction
  "Define a function with defn syntax and register it as an action.
   The action type defaults to the qualified function name. Use ::type to override
   it and ::multifn to register a lifecycle hook. With ::factory? true, action-fn
   passes the action spec to the function to obtain the runtime handler.
   Literal ::catalogue maps are quoted. Catalogue expressions are evaluated."
  [name & fdecl]
  (let [[op var-name function] (macroexpand-1 (list* `defn name fdecl))
        var-name               (if (map? (::catalogue (meta var-name)))
                                 (vary-meta var-name update ::catalogue #(list 'quote %))
                                 var-name)]
    `(let [handler#          (~op ~var-name ~function)
           attrs#            (meta handler#)
           type#             (get attrs# ::type ~(keyword (str (ns-name *ns*)) (str name)))
           ^MultiFn multifn# (get attrs# ::multifn action-fn)
           method#           (if (and (identical? multifn# action-fn) (not (::factory? attrs#)))
                               (fn [_#] (deref handler#))
                               (deref handler#))]
       (.addMethod multifn# type# (with-meta method# {::handler handler# ::namespace '~(ns-name *ns*)}))
       handler#)))


(defmethod action-fn :default
  [action-spec]
  (throw (ex-info (str "Unknown action type: " (:type action-spec))
                  {:spec action-spec})))
