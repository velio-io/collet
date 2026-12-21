(ns collet.action-test
  (:require
   [clojure.test :refer [deftest is]]
   [collet.action :as action]))


(action/defaction increment
  "Add a step to a number."
  {::action/catalogue {:example {:params [value]}}}
  ([value]
   (increment value 1))
  ([value step]
   {:pre [(number? value)] :post [(> % value)]}
   (+ value step)))


(action/defaction prepare-counter
  {::action/type    ::count-up
   ::action/multifn action/prep}
  [spec]
  (assoc spec :step 2))


(action/defaction count-up
  {::action/factory?  true
   ::action/catalogue (assoc {} :params-schema :map)}
  [{:keys [step]}]
  (fn [value] (+ value step)))


(deftest defaction-defn-contract
  (let [spec     {:type ::increment}
        handler  (action/action-fn spec)
        metadata (meta #'increment)]
    (is (identical? increment handler))
    (is (= 3 (handler 2)))
    (is (= 5 (handler 2 3)))
    (is (thrown? AssertionError (handler nil)))
    (is (thrown? AssertionError (handler 2 -1)))
    (is (= '([value] [value step]) (:arglists metadata)))
    (is (= "Add a step to a number." (:doc metadata)))
    (is (= '[value] (get-in metadata [::action/catalogue :example :params])))
    (is (= #'increment (::action/handler (meta (get-method action/action-fn ::increment)))))))


(deftest defaction-lifecycle-hooks
  (let [spec (action/prep {:type ::count-up})]
    (is (= {:type ::count-up :step 2} spec))
    (is (= 5 ((action/action-fn spec) 3)))
    (is (= {:params-schema :map} (::action/catalogue (meta #'count-up))))
    (is (= #'prepare-counter (::action/handler (meta (get-method action/prep ::count-up)))))))
