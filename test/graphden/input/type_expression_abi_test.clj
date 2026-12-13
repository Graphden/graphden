(ns graphden.input.type-expression-abi-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.type-expression-abi :as type-expression]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(deftest native-type-decoder-preserves-its-wire-values-at-a-proved-reader
  (let [root (random-uuid)
        edge (random-uuid)
        scope [root []]
        child [root [edge]]
        abi (fn [module name args returned]
              (let [id (ids/fn-id module name)]
                {:base-fn-id id
                 :argument-paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))
                 :root-entry {:fn-id id :namespace module :name name :args args :return returned :effects #{}}}))
        declared [:union :keyword :text [:list :any] [:map :keyword :any]]
        reader (abi "core.logic" :nil? '{:value a} :bool)
        decoder (abi "web.crud" :json-to-type {:json :jsonb} declared)
        target (:base-fn-id decoder)
        address [scope (get-in reader [:argument-paths :value])]
        scopes {scope reader child decoder}
        analysis {:scopes {[] {:signature-source reader
                               :bindings {address {:binding-id edge :expression {:kind :ref :fn-id target}
                                                   :reference {:mode :value :actual-type declared}}}}
                           [edge] {:fn-id target :signature-source decoder}}}
        expressions {address {:op :invoke :type declared :binding-id edge :target-id target :scope child}}
        build #(type-expression/build-check (type-expression/read-check %1 %2 %3 address %4))]
    (binding [types/*type-aliases-override* (atom {:type-expression declared})]
      (let [check (build analysis expressions scopes declared)]
        (doseq [value [nil 'a :text 42 false [:list 'a] {:expected :text}]]
          (is (= value (check value))))
        (doseq [invalid [#{} {"expected" :text} (Object.)]]
          (is (thrown? clojure.lang.ExceptionInfo (check invalid)))))
      (is (nil? (build analysis expressions scopes :keyword)))
      (is (nil? (build analysis expressions (assoc-in scopes [child :root-entry :effects] #{:db}) declared)))
      (is (nil? (build analysis (assoc-in expressions [address :op] :supplied) scopes declared)))
      (is (nil? (build (assoc-in analysis [:scopes [] :metadata-proofs edge :type-override-fn-id] (random-uuid))
                       expressions scopes declared))))))
