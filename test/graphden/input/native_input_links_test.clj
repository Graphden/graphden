(ns ^:serial graphden.input.native-input-links-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.registry.core :as registry]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.migration :as migration]
    [graphden.input.native-input-links :as native-inputs]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(use-fixtures :each
  (fn [run]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
              types/*type-aliases-override* (atom {})]
      (run))))


(deftest erased-optional-alias-retains-the-native-sequence-domain
  (let [type-id (ids/primitive-fn-id :sequence)
        rich '[:union :null [:list a]]
        port {:type-id type-id :type rich}
        input-alias {:type-id type-id :type :sequence :required false}
        compatible? #'native-inputs/same-physical-domain?]
    (is (compatible? port input-alias rich))
    (is (not (compatible? port (assoc input-alias :required true) rich)))
    (is (not (compatible? port (assoc input-alias :type-id (random-uuid)) rich)))
    (is (not (compatible? port input-alias '[:list a])))))


(deftest archived-predicate-alias-keeps-the-native-set-arm-through-its-projection
  (let [base (ids/fn-id "core.hof" :every?)
        owner (ids/fn-id "native-input-links" :captured-predicate)
        input-type #(migration/derived-id :input-type %)
        port (ids/slot-id base :pred)
        local (ids/slot-id owner :allowed-effects)
        id (ids/binding-id owner port)
        predicate '[:fn {:item a} :any #{} :unknown]
        rich [:union predicate [:set :any]]
        type-id (ids/primitive-fn-id :fn)
        field {:id port :name :pred :type-id type-id :type rich :required true}
        input-alias {:id local :name :allowed-effects :type-id type-id :type predicate :required true}
        member (fn [owner slot]
                 {:id (migration/derived-id :membership owner (ids/fn-slot-id owner slot))
                  :fn-id (input-type owner) :slot-id slot})
        context {:fns {base {:input-type-fn-id (input-type base)}
                       owner {:input-type-fn-id (input-type owner) :parent-ids [base]}}
                 :fields {local {:source-slot-id port}}
                 :members {(input-type base) [(member base port)] (input-type owner) [(member owner local)]}
                 :bindings {id {:id id :fn-id owner :expression-kind "projection"
                                :scope-path [] :target-path [port]
                                :projection-scope-path [] :projection-path [local]}}}
        abi {:base-fn-id base :root-entry {:fn-id base :args {:pred rich}} :argument-paths {:pred [port]}
             :native-schema {:fields {port {:type-id type-id :physical rich :rich rich}}}}]
    (with-redefs [descriptor/resolve-contract (fn [_ id] {:fields [(if (= base id) field input-alias)]})]
      (let [linked (native-inputs/implementation context owner [owner base] abi)]
        (is (= rich (get-in linked [:native-schema :fields local :rich])))
        (is (= [port] (get-in linked [:argument-paths :pred]))))
      (doseq [changed [(update context :bindings dissoc id)
                       (assoc-in context [:bindings id :projection-path] [(random-uuid)])
                       (assoc-in context [:bindings id :type-override-fn-id] type-id)]]
        (is (= abi (native-inputs/implementation changed owner [owner base] abi)))))))
