(ns graphden.input.try-result-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.try-result :as try-result]
    [graphden.packages.records.ids :as ids]
    [graphden.types.validator :as validator]))


(deftest native-try-keeps-the-two-verified-result-domains
  (let [root (random-uuid)
        edge (random-uuid)
        outer [root []]
        scope [root [edge]]
        address [outer [(random-uuid)]]
        success {:value :uuid :options [:map :text :any]}
        error {:ok :bool :message :text}
        expected [:union error success]
        native-id (ids/fn-id "core.system" :try)
        fields '{:body [:fn {} a :any :unknown] :on-throw [:fn {:exception :any} b :any :unknown]}
        native {:base-fn-id native-id :root-entry {:fn-id native-id :name :try :namespace "core.system" :control-op :catch-error :args fields
                                                   :return '[:union a b] :effects #{}}
                :argument-paths (into {} (map (fn [port] [port [(ids/slot-id native-id port)]])) (keys fields))}
        handler (random-uuid)
        caller {:binding-id edge :expected-type expected :expression {:kind :ref :fn-id handler}
                :reference {:mode :value :actual-type expected}}
        base {:analysis {:scopes {[] {:bindings {address caller}}
                                  [edge] {:fn-id handler :signature-source native :signature {:return expected}}}}
              :expressions {address {:op :invoke :scope scope :target-id handler :binding-id edge :type expected}}}
        {:keys [analysis expressions closures]}
        (reduce (fn [state [port params result]]
                  (let [id (random-uuid) target (random-uuid) path [edge id] child [root path]
                        operand [scope [(ids/slot-id native-id port)]]
                        type [:fn params result :any :unknown]]
                    (-> state
                        (assoc-in [:analysis :scopes path] {:fn-id target :signature {:return result}})
                        (assoc-in [:analysis :scopes [edge] :bindings operand]
                                  {:binding-id id :expression {:kind :ref :fn-id target}
                                   :reference {:mode :graph-callable :actual-type type}})
                        (assoc-in [:expressions operand] {:op :closure :scope child :type type :target-id target :binding-id id})
                        (assoc-in [:closures operand] {:scope child :parameters (vec (keys params)) :type type}))))
                base [[:body {} success] [:on-throw {:exception :any} error]])
        read-type #(try-result/read-type analysis expressions %1 %2 address expected)
        checked (read-type {scope native} closures)]
    (is (= expected checked))
    (when checked
      (let [validate (validator/build checked)]
        (doseq [result [{:value (random-uuid) :options {"a" false}} {:ok false :message "invalid"}]]
          (is (identical? result (validate result))))
        (is (thrown? clojure.lang.ExceptionInfo (validate {:value "bad" :options {}})))))
    (is (nil? (read-type {scope (assoc-in native [:root-entry :effects] #{:io})} closures)))
    (is (nil? (read-type {scope native} (dissoc closures [scope [(ids/slot-id native-id :body)]]))))
    (is (nil? (read-type {scope native}
                         (assoc-in closures [[scope [(ids/slot-id native-id :on-throw)]] :parameters] []))))))
