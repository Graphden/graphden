(ns graphden.input.nil-default-policy-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.metadata :as metadata]))


(deftest only-an-optional-closed-nullable-nil-default-can-be-replaced
  (let [[owner target source] (repeatedly 3 random-uuid)
        default-source [[owner []] [source]]
        field {:id target :name :value :type [:union :null :text] :required false :default nil}
        row {:id (random-uuid) :fn-id owner :origin-fn-id owner :scope-path [] :target-path [target]
             :expression-kind nil :value-present false :projection-scope-path [] :projection-path [source]}
        apply-field (fn [node]
                      (get-in (metadata/apply-overlays {} {:type {:value (:type node)} :fields [node]} [row]
                                                       {:scope [owner []] :declaration-order [owner]}) [:contract :fields 0]))
        code (fn [node] (try (apply-field node) nil (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))
        result (apply-field field)]
    (is (= default-source (:default-source result)))
    (is (not (contains? result :default)))
    (is (= (:type field) (:type result)))
    (doseq [changed [(assoc field :default "authored")
                     (assoc field :default false)
                     (assoc field :required true)
                     (assoc field :type :text)
                     (assoc field :type 'a)
                     (assoc field :type [:union :null 'a])
                     (assoc field :type :any)
                     (assoc field :default-source [[owner []] [(random-uuid)]])]]
      (is (= :conflicting-field-default (code changed))))))
