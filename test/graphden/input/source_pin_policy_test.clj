(ns ^:serial graphden.input.source-pin-policy-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.registry.core :as registry]
    [graphden.input.compile :as input]
    [graphden.input.context :as context]
    [graphden.input.field-default :as field-default]
    [graphden.input.metadata :as metadata]
    [graphden.input.package-execution :as execution]
    [graphden.input.source :as source]
    [graphden.input.source-package-fixtures :as fixtures]
    [graphden.input.source-primitive :as primitive]
    [graphden.input.source-rename :as rename]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.types.core :as types]))


(use-fixtures :each (fn [run] (binding [registry/*rich-types-override* (atom {:by-name {} :by-id {}})] (run))))


(defn- fixture
  []
  (let [forms (vec (concat (fixtures/declarations "packages/core/logic/fns.edn" #{:coalesce})
                           (fixtures/declarations "packages/core/refinements/fns.edn" #{:nullable-jsonb})
                           (fixtures/declarations "packages/core/system/fns.edn" #{:_prom-m})))
        context (parse/prepare-module forms {} {})
        entry (first (:definitions (source/verify-module (source/plan-module [(last forms)] context) context)))
        root (ids/fn-id "core.system" :_prom-m)
        native (ids/fn-id "core.logic" :coalesce)
        _ (registry/record-rich-types! native :coalesce (:coalesce @fixtures/web-base-definitions))
        roots (:by-id @registry/*rich-types-override*)
        impl (:impl (:coalesce @fixtures/web-base-definitions))
        package (snapshot/package-index context forms)
        frozen #(select-keys (:context (snapshot/freeze-invocation package root roots)) [:fns :fields :members :bindings])]
    {:forms forms :context context :entry entry :root root :native native
     :source #(execution/compile-package package root roots {native impl})
     :stored #(input/compile-stored (context/build-context (frozen)) root {native {:signature (get roots native) :impl impl}})}))


(deftest an-explicit-data-pin-can-prove-a-type-instance-without-binding-a-value-hole
  (let [{:keys [entry root native source stored]} (fixture)
        [row] (filter #(= [(ids/slot-id native :value)] (:target-path %)) (get-in entry [:v2 :bindings]))]
    (is (= :authored-source-equivalent (:verification entry)))
    (is (= (ids/binding-id root (ids/slot-id native :value)) (:id row)))
    (is (= (ids/fn-id "core.refinements" :nullable-jsonb) (:type-override-fn-id row)))
    (is (= {} (types/unify '[:union :null a] :jsonb)))
    (doseq [build [source stored]]
      (let [program (build)]
        (doseq [[args expected] [[{} {}] [{:m nil} {}] [{:m false} {}] [{:m 42} 42] [{:m {:x "y"}} {:x "y"}]]]
          (is (= expected (executor/with-fresh-call-cache #((:invoke program) args {})))))))))


(deftest an-explicit-annotation-still-needs-an-actual-closed-type-instance
  (let [{:keys [context]} (fixture)
        policy (rename/prepare-context context)]
    (is (not (rename/compatible-pin? policy '[:map :keyword a] :any)))
    (is (not (rename/compatible-pin? policy '[:list a] :jsonb)))
    (is (not (rename/compatible-pin? policy '[:refine :text [:matches "\\S"]] :text)))
    (is (not (rename/compatible-pin? policy :text [:union :null :text])))))


(deftest narrowed-replay-cannot-forget-duplicate-type-authority
  (let [{:keys [forms]} (fixture)
        declaration (second forms)
        duplicate (parse/prepare-module (conj forms declaration) {} {})
        indexed (rename/with-type-declaration-index duplicate)
        owner (last (:fn-defs (parse/prepare-module forms {} {})))
        narrowed (assoc indexed :fn-defs [owner])]
    (is (not (rename/compatible-pin? (rename/prepare-context narrowed) '[:union :null a] :nullable-jsonb)))))


(deftest native-type-instantiation-needs-the-exact-physical-policy-receipt
  (let [{:keys [root native source]} (fixture)
        node (get-in (source) [:analysis :scopes []])
        path [(ids/slot-id native :value)]
        address [[root []] path]
        binding (ids/binding-id root (first path))
        instance #(metadata/native-pin-instance % [root []] path '[:union :null a])]
    (is (= {:type :jsonb :substitution '{a :jsonb}} (instance node)))
    (doseq [changed [(assoc-in node [:metadata-proofs binding :binding-id] (random-uuid))
                     (assoc-in node [:metadata-proofs binding :policy-row :id] (random-uuid))
                     (assoc-in node [:metadata-proofs binding :policy-row :type-override-fn-id] (random-uuid))
                     (assoc-in node [:metadata-proofs binding :address] [[(random-uuid) []] path])
                     (assoc-in node [:bindings address :binding-id] (random-uuid))
                     (assoc-in node [:bindings address :reference :actual-type] :any)]]
      (is (nil? (instance changed))))))


(deftest implicit-nil-defaults-need-an-optional-validatable-nullable-data-domain
  (let [field {:id (random-uuid) :type-fn-id (ids/fn-id "core.refinements" :nullable-jsonb) :required false}
        failure (fn [field type value]
                  (try (field-default/read-envelope field type value) nil
                       (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))]
    (is (nil? (field-default/read-envelope field :jsonb {:value nil})))
    (doseq [[row type envelope] [[field :text {:value nil}]
                                 [(assoc field :required true) :jsonb {:value nil}]
                                 [field :jsonb {:value "non-nil"}]
                                 [field '[:union :null [:fn {} :text #{} :unknown]] {:value nil}]
                                 [field :jsonb {:value nil :extra true}]]]
      (is (= :invalid-field-default (failure row type envelope))))))


(deftest staged-primitive-defaults-do-not-inherit-the-generic-decoder-admission
  (let [owner (ids/fn-id "nil-data" :example)]
    (doseq [type [:jsonb [:union :null :int]]]
      (let [module {:input-format 2 :namespace "nil-data"
                    :fns [{:name :example :input {:data {:type type :required false :default nil}} :return-type :text}]}]
        (is (= :staged-primitive-type-unsupported
               (try (primitive/prepare module owner) nil
                    (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))))))
