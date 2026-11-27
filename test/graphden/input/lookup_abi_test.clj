(ns graphden.input.lookup-abi-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.ir :as ir]
    [graphden.input.lookup-abi :as lookup]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.types.validator :as validator]))


(deftest text-key-enumeration-retains-the-map-and-key-checks
  (let [scope [(random-uuid) []]
        keys-id (ids/fn-id "core.collections" :keys)
        field (ids/slot-id keys-id :map)
        address [scope [field]]
        value-type (variables/type-in-scope scope 'v)
        expected [:map :text value-type]
        entry {:namespace "core.collections" :name :keys :fn-id keys-id :args '{:map [:map k v]} :return '[:list k] :effects #{}}
        node {:signature-source {:base-fn-id keys-id :root-entry entry :argument-paths {:map [field]}}
              :signature {:return [:list :text]}
              :bindings {address {:reference {:mode :value :actual-type :any}}}}
        proof (fn [node expected] (lookup/keys-map-read-domain {:scopes {[] node}} address expected :invoke))
        domain (proof node expected)
        check (validator/build domain)
        value {"text" nil "other" {:child false}}]
    (is (= [:map :text :any] domain))
    (is (= value (check value)))
    (doseq [invalid [nil [] {:keyword 42}]]
      (is (thrown? clojure.lang.ExceptionInfo (check invalid))))
    (is (nil? (proof node [:map :text 'different])))
    (doseq [changed [(assoc-in node [:signature-source :root-entry :return] '[:list v])
                     (assoc-in node [:signature :return] [:list value-type])
                     (assoc-in node [:configured-contract :fields] [{:id (random-uuid) :type value-type}])
                     (assoc-in node [:bindings address :reference :mode] :projection)
                     (assoc-in node [:signature-source :base-fn-id] (random-uuid))]]
      (is (nil? (proof changed expected))))))


(deftest assert-eq-keeps-the-checked-text-list-validator-at-its-actual-read
  (let [id (ids/fn-id "core.logic" :assert-eq)
        field (ids/slot-id id :actual)
        address [[(random-uuid) []] [field]]
        domain [:list :text]
        source {:base-fn-id id :root-entry {:fn-id id :name :assert-eq :namespace "core.logic"} :argument-paths {:actual [field]}}
        node {:signature-source source :bindings {address {:reference {:mode :value :actual-type domain}}}}
        proof (fn [n] (#'ir/field-read-type {:scopes {[] n}} address domain :invoke))
        check (validator/build (proof node))]
    (is (= ["get"] (check ["get"])))
    (is (thrown? clojure.lang.ExceptionInfo (check [:get])))
    (is (nil? (proof (assoc-in node [:bindings address :reference :actual-type] [:list :int]))))
    (is (nil? (proof (assoc-in node [:signature-source :base-fn-id] (random-uuid)))))))
