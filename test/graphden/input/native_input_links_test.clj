(ns ^:serial graphden.input.native-input-links-test
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as compiled]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.migration :as migration]
    [graphden.input.native-input-links :as native-inputs]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-certification :as cert]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.sync :as sync]
    [graphden.test-infra.input-rows :as stored-rows]
    [graphden.types.core :as types]))


(use-fixtures :each
  (fn [run]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
              types/*type-aliases-override* (atom {})]
      (run))))


(defn- program
  [forms name implementations]
  (let [n "native-input-links"
        originals (mapv #(assoc % :namespace n) forms)
        _ (sync/register-type-aliases! originals)
        _ (doseq [base originals :when (implementations (:name base))]
            (registry/record-rich-types! (ids/fn-id n (:name base)) (:name base) (assoc base :impl (implementations (:name base)))))
        prepared (parse/prepare-module originals {} {})
        original (parse/parse-prepared-module prepared)
        signatures (native/with-physical-abis (:by-id @registry/*rich-types-override*) original)
        by-kind (group-by :kind original)
        graph (lookups/build-lookups {:fns (:fn by-kind) :slots (:slot by-kind) :fn-slots (:fn-slot by-kind)
                                      :bindings (:binding by-kind) :list-items (:binding-list-item by-kind)})
        result (cert/verify-plan prepared originals {:legacy-graph graph} signatures)
        owner (ids/fn-id n name)
        impls (into {} (map (fn [[name impl]] [(ids/fn-id n name) impl])) implementations)
        normal (execution/compile-package (:package result) owner signatures impls)
        frozen (:context (snapshot/freeze-invocation (:package result) owner signatures))
        records (concat (map #(assoc % :kind :fn) (vals (:fns frozen)))
                        (map #(assoc % :kind :slot) (vals (:fields frozen)))
                        (map #(assoc % :kind :fn-slot) (mapcat val (:members frozen)))
                        (map #(assoc % :kind :input-binding) (vals (:bindings frozen))))
        context (stored-rows/collect records owner (constantly nil))
        trusted (update-vals signatures #(hash-map :signature % :impl (get impls (:fn-id %))))]
    {:owner owner :original original :records records :context context :trusted trusted
     :normal (:invoke normal) :cold (:invoke (compiled/compile-stored context owner trusted))}))


(defn- narrowed
  [required]
  (program [{:name :nullable-text :union [:null :text]}
            {:name :base :args {:string {:type :nullable-text :required false} :use :bool} :return-type :bool}
            {:name :child :parent :base :args {:string {:type :text :required required}}}]
           :child {:base (fn [args _]
                           (if (runtime/resolve-arg args :use)
                             (str/blank? (runtime/resolve-arg args :string)) false))}))


(deftest narrowed-native-input-keeps-its-identity-and-optional-native-policy
  (doseq [required [false true]]
    (let [{:keys [owner original records context normal cold]} (narrowed required)
          field (ids/slot-id owner :string)
          emitted (into {} (map (juxt (juxt :kind :id) identity)) records)
          node (descriptor/find-node (descriptor/resolve-contract context owner) [field])]
      (is (= [:text required] ((juxt :type :required) node)))
      (doseq [row original :when (#{:slot :fn-slot} (:kind row))]
        (is (= row (get emitted [(:kind row) (:id row)]))))
      (doseq [invoke [normal cold]]
        (is (true? (invoke {:use true} {})))
        (is (true? (invoke {:use true :string ""} {})))
        (is (false? (invoke {:use true :string "x"} {})))
        (is (false? (invoke {:use false :string false} {}))))
      (if required
        (doseq [invoke [normal cold]] (is (true? (invoke {:use true :string nil} {}))))
        (doseq [invoke [normal cold] value [nil false]]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"required type" (invoke {:use true :string value} {}))))))))


(deftest native-port-aliases-require-exact-source-membership-and-trusted-abi
  (let [{:keys [owner context trusted]} (narrowed false)
        local (ids/slot-id owner :string)
        source (get-in context [:fields local :source-slot-id])
        input-id (get-in context [:fns owner :input-type-fn-id])
        base (ids/fn-id "native-input-links" :base)]
    (doseq [changed [(update-in context [:fields local] dissoc :source-slot-id)
                     (assoc-in context [:fields local :source-slot-id] (ids/fn-id "native-input-links" :another-port))
                     (update-in context [:members input-id] #(mapv (fn [row] (assoc row :id (random-uuid))) %))
                     (assoc-in context [:bindings (ids/binding-id owner source)] {:id (ids/binding-id owner source) :fn-id owner :scope-path [] :target-path [source]
                                                                                  :expression-kind "value" :value-present true :value "occupied"})]]
      (is (thrown? clojure.lang.ExceptionInfo (compiled/compile-stored changed owner trusted))))
    (is (thrown? clojure.lang.ExceptionInfo
          (compiled/compile-stored context owner (assoc-in trusted [base :signature :args :string] :int))))))


(deftest forwarded-owned-rich-domain-survives-the-source-fk-and-cold-read
  (let [{:keys [owner context normal cold original records]}
        (program [{:name :base :args {:coll {:type [:list :text] :required false}} :return-type [:list :text]}
                  {:name :reader :parent :base :args {:coll {:as :paths}}}
                  {:name :owner :parent :base :args {:coll :reader :paths {:type [:list :text]}}}
                  {:name :middle :parent :owner}
                  {:name :child :parent :middle}]
                 :child {:base (fn [args _] (runtime/resolve-arg args :coll))})
        field (ids/slot-id (ids/fn-id "native-input-links" :owner) :paths)]
    (doseq [row original :when (#{:slot :fn-slot} (:kind row))]
      (is (= row (some #(when (= [(:kind row) (:id row)] [(:kind %) (:id %)]) %) records))))
    (is (uuid? (get-in context [:fields field :source-slot-id])))
    (is (= [:list :text] (:type (descriptor/find-node (descriptor/resolve-contract context owner) [field]))))
    (doseq [invoke [normal cold]]
      (is (= ["ok"] (invoke {:paths ["ok"]} {})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"required type" (invoke {:paths ["ok" false]} {}))))))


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


(deftest generic-native-alias-keeps-the-checked-projection-and-binder
  (let [{:keys [owner context trusted normal cold]}
        (program [{:name :base :args {:coll {:type '[:list a]}} :return-type '[:list a]}
                  {:name :child :parent :base :args {:coll {:as :items}}}]
                 :child {:base (fn [args _] (runtime/resolve-arg args :coll))})
        base (ids/fn-id "native-input-links" :base)
        slot (ids/slot-id base :coll)
        projection (ids/binding-id owner slot)]
    (doseq [invoke [normal cold]]
      (is (= [false] (invoke {:items [false]} {})))
      (is (= ["text"] (invoke {:items ["text"]} {}))))
    (is (thrown? clojure.lang.ExceptionInfo
          (compiled/compile-stored (assoc-in context [:bindings projection :projection-path] [(random-uuid)]) owner trusted)))
    (let [unrouted (:invoke (compiled/compile-stored (update context :bindings dissoc projection) owner trusted))]
      (is (thrown? clojure.lang.ExceptionInfo (unrouted {:items ["text"]} {})))
      (is (= [false] (unrouted {:coll [false]} {}))))))


(deftest optional-native-omission-follows-an-explicit-canonical-alias-chain
  (let [{parent :owner :keys [normal context trusted]} (narrowed true)
        owner (ids/fn-id "native-input-links" :wrapper)
        input (migration/derived-id :input-type owner)
        local (ids/slot-id owner :text)
        source (ids/slot-id parent :string)
        binding (ids/binding-id owner source)
        linked (-> context
                   (assoc-in [:fns owner] {:id owner :name "wrapper" :namespace-id "native-input-links"
                                           :parent-ids [parent] :input-type-fn-id input})
                   (assoc-in [:fns input] {:id input :parent-ids []})
                   (assoc-in [:fields local] {:id local :name "text" :required true
                                              :type-fn-id (:text (ids/primitive-fn-ids)) :source-slot-id source})
                   (assoc-in [:members input] [{:id (migration/derived-id :membership owner (ids/fn-slot-id owner local))
                                                :fn-id input :slot-id local :position 0}])
                   (assoc-in [:bindings binding] {:id binding :fn-id owner :scope-path [] :target-path [source]
                                                  :expression-kind "projection" :projection-scope-path [] :projection-path [local]
                                                  :value-present false}))
        {invoke :invoke analysis :analysis} (compiled/compile-stored linked owner trusted)]
    (doseq [args [{:use true} {:use true :string nil} {:use true :string "value"} {:use false :string false}]]
      (is (= (normal args {}) (invoke (cond-> (dissoc args :string) (contains? args :string) (assoc :text (:string args))) {}))))
    (is (thrown? clojure.lang.ExceptionInfo
          (compiled/compile-stored (assoc-in linked [:fields local :source-slot-id] (random-uuid)) owner trusted)))
    (is (thrown? clojure.lang.ExceptionInfo
          (compiled/compile-stored (assoc-in linked [:fields local :type-fn-id] (:any (ids/primitive-fn-ids))) owner trusted)))
    (let [dormant (ids/fn-id "native-input-links" :dormant)
          polluted (assoc-in linked [:fns dormant] {:id dormant :input-type-fn-id (random-uuid)})
          lookup descriptor/resolve-contract
          calls (atom [])
          routes (update analysis :projections #(vec (mapcat (partial repeat 8) %)))]
      (with-redefs [descriptor/resolve-contract (fn [ctx id]
                                                  (swap! calls conj id)
                                                  (when (= dormant id) (throw (ex-info "Unrelated missing descriptor" {})))
                                                  (lookup ctx id))]
        (is (= {local source} (native-inputs/projection-links polluted routes)))
        (is (= #{owner parent} (set @calls)))
        (is (= 2 (count @calls)))
        (reset! calls [])
        (is (= {} (native-inputs/projection-links polluted {:scopes (:scopes analysis)})))
        (is (empty? @calls))))))


(deftest optional-alias-completes-only-at-a-null-admitting-port
  (let [observations (atom [])
        impl (fn [args _]
               (when (runtime/resolve-arg args :inspect)
                 (swap! observations conj [(contains? args :items) (runtime/resolve-arg args :items)]))
               true)
        {:keys [normal cold context trusted owner]} (program
                                                      [{:name :observe :args {:inspect :bool :items {:type [:union :null [:list :text]]}}
                                                        :return-type :bool}
                                                       {:name :alias :parent :observe :args {:items {:as :routes}}}]
                                                      :alias {:observe impl})]
    (doseq [invoke [normal cold]]
      (reset! observations [])
      (is (true? (invoke {:inspect true} {})))
      (is (true? (invoke {:inspect false :routes false} {})))
      (is (true? (invoke {:inspect true :routes ["present"]} {})))
      (is (true? (invoke {:inspect true :routes nil} {})))
      (is (= [[true nil] [true ["present"]] [true nil]] @observations))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"required type" (invoke {:inspect true :routes false} {}))))
    (let [field (ids/slot-id owner :routes)]
      (doseq [[changed code] [[(update-in context [:fields field] dissoc :source-slot-id) :runtime-obligations-required]
                              [(update-in context [:members owner] #(vec (remove (fn [row] (= field (:slot-id row))) %))) :missing-required-input]]]
        (is (= code (try ((:invoke (compiled/compile-stored changed owner trusted)) {:inspect true} {}) nil
                         (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))))))
