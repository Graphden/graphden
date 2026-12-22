(ns ^:serial graphden.input.restored-input-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as compiled]
    [graphden.input.context :as context]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-certification :as cert]
    [graphden.input.source-package-fixtures :as fixtures]
    [graphden.input.source-reader-writers :as writers]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(defn- programs-for
  [module forms natives]
  (let [root (ids/fn-id module :root)
        _ (doseq [[name {ns-id :namespace :as form}] natives]
            (registry/record-rich-types! (ids/fn-id ns-id name) name form))
        prepared (parse/prepare-module forms {} {})
        rows (parse/parse-prepared-module prepared)
        by (group-by :kind rows)
        source {:fns (:fn by) :slots (:slot by) :fn-slots (:fn-slot by)
                :bindings (:binding by) :list-items (:binding-list-item by)}
        old (lookups/build-lookups source)
        old (assoc old ::writers/incoming (delay (writers/incoming-uses old)))
        legacy (eager/compile-all (assoc old :base-fns (registry/compute-base-fns-map natives)))
        signatures (native/with-physical-abis (:by-id @registry/*rich-types-override*) rows)
        impls (into {} (map (fn [[name {ns-id :namespace :keys [impl]}]] [(ids/fn-id ns-id name) impl])) natives)
        result (cert/verify-plan prepared forms {:definitions [] :legacy-graph old} signatures)
        entry (first (filter #(= root (:identity %)) (get-in result [:plan :definitions])))
        slot (ids/slot-id (ids/fn-id module :read) :state)
        writer (ids/binding-id root slot)]
    (is (= :authored-source-equivalent (:verification entry)) (pr-str (:blocked result)))
    (when (= :authored-source-equivalent (:verification entry))
      (let [legacy-module {:namespace module :fns [(dissoc (:source entry) :namespace :source-file)]}
            staged-text (pr-str (assoc legacy-module :input-format 2 :fns [(dissoc (:proposed entry) :namespace :source-file)]))
            staged (execution/compile-staged-module
                     (:package result) root signatures impls
                     {:legacy-module legacy-module :bytes (String/.getBytes ^String staged-text "UTF-8")
                      :sha256 (ids/digest-hex "SHA-256" staged-text) :visible-fn-ids (set (keys (:declarations (:package result))))})
            built (execution/compile-package (:package result) root signatures impls)
            frozen (:context (snapshot/freeze-invocation (:package result) root signatures))
            cold (compiled/compile-stored (context/build-context (select-keys frozen [:fns :fields :members :bindings]))
                                          root (update-vals signatures (fn [s] {:signature s :impl (get impls (:fn-id s))})))
            programs [(fn [args] (executor/execute {:compiled-registry (atom legacy) :graph-cache (atom source)} root args))
                      #((:invoke built) % {}) #((:invoke cold) % {}) #((:invoke staged) % {})]]
        (is (= (get-in old [:slot-map slot]) (get-in frozen [:fields slot])))
        (is (= {:id writer :ref-fn-id (ids/fn-id module :read) :scope-path []}
               (select-keys (get-in frozen [:bindings writer]) [:id :ref-fn-id :scope-path])))
        (is (= #{[] [:state]} (set (keys (get-in built [:analysis :public-input :routes])))))
        programs))))


(deftest initializer-reads-its-caller-while-callback-reads-the-initializer
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})]
    (let [module "self-initializer"
          calls (atom [])
          items (atom ["a" "b"])
          forms (into (vec (fixtures/declarations "packages/core/hof/fns.edn" #{:map}))
                      (map #(assoc % :namespace module))
                      [{:name :observe :args {:value {:type :any :required true}} :return-type :any}
                       {:name :items :args {} :return-type [:list :text]}
                       {:name :pair :args {:item :text :chosen :any} :return-type :any}
                       {:name :read :parent :observe :args {:value {:as :state :type :any}}}
                       {:name :callback :parent :pair :args {:chosen :read} :lambda-params [:item]}
                       {:name :root :parent :map :args {:func :callback :coll :items :state :read} :lambda-params [:state]}])
          custom {:observe (fn [args _] (let [v (runtime/resolve-arg args :value)] (swap! calls conj v) [v]))
                  :items (fn [_ _] @items)
                  :pair (fn [args _] [(runtime/resolve-arg args :item) (runtime/resolve-arg args :chosen)])}
          natives (into {:map (:map @fixtures/web-base-definitions)}
                        (for [{:keys [name] :as form} forms :when (custom name)] [name (assoc form :impl (custom name))]))
          programs (programs-for module forms natives)]
      (doseq [invoke programs]
        (reset! items ["a" "b"])
        (doseq [value [nil false 42]]
          (reset! calls [])
          (is (= [["a" [[value]]] ["b" [[value]]]] (vec (invoke {:state value}))))
          (is (= 1 (count (filter #(= value %) @calls)))))
        (reset! calls [])
        (is (= [["a" [[nil]]] ["b" [[nil]]]] (vec (invoke {}))))
        (is (= 1 (count (filter nil? @calls))))
        (reset! calls [])
        (reset! items [])
        (is (= [] (vec (invoke {}))))
        (is (empty? @calls))))))


(deftest optional-list-input-preserves-absence-separately-from-an-explicit-nil
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})]
    (let [module "optional-list-initializer"
          items (atom ["a"])
          originals (concat (fixtures/declarations "packages/core/hof/fns.edn" #{:map})
                            (fixtures/declarations "packages/core/logic/fns.edn" #{:const})
                            (fixtures/declarations "packages/core/collections/fns.edn" #{:first}))
          forms (into (vec originals) (map #(assoc % :namespace module))
                      [{:name :items :args {} :return-type [:list :text]}
                       {:name :pair :args {:item :text :chosen :any} :return-type :any}
                       {:name :read :parent :const :args {:value {:as :state :type [:list :any]}}}
                       {:name :head :parent :first :args {:coll :read}}
                       {:name :callback :parent :pair :args {:chosen :head} :lambda-params [:item]}
                       {:name :root :parent :map :args {:func :callback :coll :items :state :read} :lambda-params [:state]}])
          custom {:items (fn [_ _] @items)
                  :pair (fn [args _] [(runtime/resolve-arg args :item) (runtime/resolve-arg args :chosen)])}
          natives (into (select-keys @fixtures/web-base-definitions [:const :map :first])
                        (for [{:keys [name] :as form} forms :when (custom name)]
                          [name (assoc form :impl (custom name))]))
          programs (programs-for module forms natives)]
      (doseq [invoke programs]
        (reset! items ["a"])
        (is (= [["a" nil]] (vec (invoke {}))))
        (is (= [["a" false]] (vec (invoke {:state [false]}))))
        (reset! items [])
        (doseq [args [{} {:state nil} {:state false}]]
          (is (= [] (vec (invoke args))))))
      (reset! items ["a"])
      (doseq [invoke (rest programs) value [nil false]]
        (is (= :execution-error/type-mismatch
               (:type (try {:value (vec (invoke {:state value}))}
                           (catch clojure.lang.ExceptionInfo e (ex-data e))))))))))
