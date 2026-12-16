(ns ^:serial graphden.input.inherited-projection-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as rt]
    [graphden.input.compile :as compiled]
    [graphden.input.context :as context]
    [graphden.input.source-certification :as cert]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(deftest a-child-can-retarget-one-existing-parent-projection
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})]
    (let [forms (mapv #(assoc % :namespace "multi")
                      [{:name :read :args {:data {:type [:union :null :bool] :required false}} :return-type [:union :null :bool]}
                       {:name :both :args {:left :any :right :any} :return-type :any}
                       {:name :base :parent :both :args {:left :read :right :read :data {:type [:union :null :bool] :required false}}}
                       {:name :child :parent :base :args {:data {:as :item}}}])
          prepared (parse/prepare-module forms {} {})
          rows (parse/parse-prepared-module prepared)
          g (group-by :kind rows)
          raw {:fns (:fn g) :slots (:slot g) :fn-slots (:fn-slot g) :bindings (:binding g) :list-items (:binding-list-item g)}
          graph (lookups/build-lookups raw)
          id (partial ids/fn-id "multi")
          impls {(id :read) (fn [args _] (rt/resolve-arg args :data))
                 (id :both) (fn [args _] [(rt/resolve-arg args :left) (rt/resolve-arg args :right)])}
          _ (doseq [f (take 2 forms)] (registry/record-rich-types! (id (:name f)) (:name f) f))
          signatures (native/with-physical-abis (:by-id @registry/*rich-types-override*) rows)
          package (:package (cert/verify-plan prepared forms {:legacy-graph graph} signatures))
          trusted (into {} (map (fn [[key f]] [key {:signature (get signatures key) :impl f}])) impls)
          root (id :child)
          stored (select-keys (:context (snapshot/freeze-invocation package root signatures)) [:fns :fields :members :bindings])
          input-type (get-in stored [:fns root :input-type-fn-id])
          base (id :base) target (ids/slot-id base :data) item (ids/slot-id root :item)
          source (ids/slot-id root :fallback) read-id (id :read) reader (ids/slot-id read-id :data)
          new-bind #(ids/binding-id root %)
          member {:id (ids/fn-slot-id input-type source) :fn-id input-type :slot-id source :position (count (get-in stored [:members input-type]))}
          alias-binding (first (filter #(and (= root (:fn-id %)) (= [target] (:target-path %))) (vals (:bindings stored))))
          left (first (filter #(and (= base (:fn-id %)) (= [(ids/binding-id base (ids/slot-id (id :both) :left))] (:scope-path %))
                                    (= "projection" (:expression-kind %))) (vals (:bindings stored))))
          field (-> (get-in stored [:fields target]) (assoc :id source :name "fallback") (dissoc :source-slot-id))
          ref {:id (new-bind source) :fn-id root :scope-path [] :target-path [source] :expression-kind "ref" :ref-fn-id read-id}
          argument {:id (ids/binding-id root reader) :fn-id root :target-path [reader] :scope-path [(:id ref)]
                    :expression-kind "projection" :projection-scope-path [] :projection-path [item]}
          view (-> stored (assoc-in [:fields source] field) (update-in [:members input-type] conj member)
                   (assoc-in [:bindings (:id ref)] ref) (assoc-in [:bindings (:id argument)] argument)
                   (assoc-in [:bindings (:id alias-binding)] (-> alias-binding (dissoc :expression-kind) (assoc :value-present false :projection-path [source])))
                   (assoc-in [:bindings (ids/binding-id root (:id left))] (assoc left :fn-id root :id (ids/binding-id root (:id left)) :projection-path [item])))]
      (is left)
      (is alias-binding)
      (let [program (compiled/compile-stored (context/build-context view) root trusted)
            invoke (:invoke program)
            p (compiled/compile-stored (context/build-context view) base trusted)
            attempt (fn [f] (try (f) (catch Exception e (select-keys (ex-data e) [:code :type]))))]
        (is (= #{[] [:data]} (set (keys (get-in p [:analysis :public-input :routes])))))
        (is (= [true true] ((:invoke p) {:data true} {})))
        (is (= :unknown-input-field (:code (attempt #((:invoke p) {:left {:data false}} {})))))
        (is (= #{[] [:item] [:data]} (set (keys (get-in program [:analysis :public-input :routes])))))
        (let [override (ids/binding-id root (:id left))
              bad (fn [table]
                    (attempt #(let [x (compiled/compile-stored (context/build-context table) root trusted)]
                                ((:invoke x) {:item true} {}))))
              sibling (ids/fn-id "multi" :sibling)
              same (ids/binding-id root :duplicate)
              text-type (ids/primitive-fn-id :text)]
          (doseq [[k candidate] [[:same-owner (assoc-in view [:bindings same] (assoc (get-in view [:bindings override]) :id same))]
                                 [:multiple-parents (-> view (assoc-in [:fns sibling] (assoc (get-in view [:fns base]) :id sibling :name "sibling"))
                                                        (assoc-in [:fns root :parent-ids] [base sibling]))]
                                 [:inherited-literal (assoc-in view [:bindings (:id left)]
                                                               (-> left (dissoc :projection-path :projection-scope-path)
                                                                   (assoc :expression-kind "value" :value-present true :value false)))]
                                 [:inherited-terminal (assoc-in view [:bindings (:id left) :terminal] true)]
                                 [:incompatible-source (assoc-in view [:fields item :type-fn-id] text-type)]]]
            (is (= (case k
                     :inherited-terminal :terminal-seal
                     :incompatible-source :field-type-receipt-mismatch
                     :occupied)
                   (:code (bad candidate))) (name k))))
        (doseq [[args expected] [[{} [nil nil]] [{:item true} [true true]]
                                 [{:item true :data nil} [true nil]] [{:item true :data false} [true false]]
                                 [{:item false :data true} [false true]] [{:data true} [nil true]]]]
          (is (= expected (invoke args {})) (pr-str args)))))))
