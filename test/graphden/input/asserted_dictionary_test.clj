(ns graphden.input.asserted-dictionary-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.asserted-dictionary :as asserted]
    [graphden.input.list-builder :as builder]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]))


(defn- native
  [module-ns name args result]
  (let [id (ids/fn-id module-ns name)]
    {:base-fn-id id :argument-paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))
     :root-entry {:fn-id id :name name :namespace module-ns :args args :return result :effects #{}}}))


(defn- bind-use
  [graph scope path binding-id owner target]
  (let [address [scope path]
        to [(first scope) (conj (second scope) binding-id)]]
    (-> graph
        (assoc-in [:scopes (second scope) :bindings address]
                  {:binding-id binding-id :origin-fn-id owner :reference {:mode :value}
                   :expression {:kind :ref :fn-id target}})
        (assoc-in [:scopes (second to) :fn-id] target)
        (update :dependencies conj {:from address :to to :mode :value :binding-id binding-id :target-fn-id target}))))


(defn- prefix
  [graph scope argument facts]
  (let [signature-source (get-in graph [:scopes (second scope) :signature-source])
        owner (get-in graph [:scopes (second scope) :fn-id])
        field (first (get-in signature-source [:argument-paths argument]))
        {:keys [builder-id binding-id]} (builder/origin owner field)
        items [:item-0 :item-1]
        node [:scopes (conj (second scope) binding-id)]]
    (-> (bind-use graph scope [field] binding-id owner builder-id)
        (assoc-in (conj node :signature-source)
                  {:base-fn-id builder-id :argument-paths (into {} (map #(vector % [(ids/slot-id builder-id %)])) items)
                   :generated-list {:owner-id owner :operands items :infer-return? true}})
        (assoc-in (conj node :signature :resolved-bindings) (zipmap items facts)))))


(deftest compare-a-keyword-record-with-its-checked-zipmap-prefix
  (let [root-id (random-uuid)
        root [root-id []]
        assertion (assoc-in (native "sample" :compare '{:actual a :expected a} 'a) [:root-entry :control-op] :assert-equal)
        zipped (assoc-in (native "core.collections" :zipmap '{:keys [:list k] :vals [:list v]} '[:map k v]) [:root-entry :collection-op] :pair-lists)
        selected (:argument-paths assertion)
        binding (random-uuid)
        child [root-id [binding]]
        actual [root (:actual selected)]
        expected [root (:expected selected)]
        narrow {:status :text :tags [:list :any]}
        domain '[:map [:union :keyword k] :any]
        variable (variables/type-in-scope root 'a)
        solution {variable narrow}
        graph (-> {:root-scope root :dependencies []
                   :scopes {[] {:signature-source assertion :configured-contract {:type {:actual variable :expected variable}}
                                :bindings {expected {:reference {:mode :literal :actual-type narrow}
                                                     :expression {:kind :value :value {:status "ok" :tags []}}}}}}}
                  (bind-use root (:actual selected) binding root-id (random-uuid))
                  (assoc-in [:scopes [] :bindings actual :reference :actual-type] domain)
                  (assoc-in [:scopes [binding] :signature :return] domain)
                  (assoc-in [:scopes [binding] :signature-source] zipped)
                  (prefix child :keys [{:value :status :value-present true :type :keyword}
                                       {:value :tags :value-present true :type :keyword}])
                  (prefix child :vals [{:type :text} {:type [:list :text]}]))]
    (is (= {variable domain} (asserted/reconcile solution graph)))
    (doseq [mutant [(assoc-in graph [:scopes [] :signature-source :base-fn-id] (random-uuid))
                    (assoc-in graph [:scopes [] :bindings actual :binding-id] (random-uuid))
                    (assoc-in graph [:scopes [] :bindings expected :expression :value] {:unrelated "ok" :tags []})
                    (assoc graph :dependencies [])]]
      (is (= solution (asserted/reconcile solution mutant))))
    (let [incorrect {variable (assoc narrow :status :int)}]
      (is (= incorrect (asserted/reconcile incorrect graph))))))


(deftest expected-literal-does-not-narrow-a-checked-producer
  (let [[owner target edge] (repeatedly 3 random-uuid)
        root [owner []]
        variable (variables/type-in-scope root 'a)
        assertion (assoc-in (native "sample" :compare '{:actual a :expected a} 'a) [:root-entry :control-op] :assert-equal)
        {:keys [actual expected]} (:argument-paths assertion)
        narrow [:list :int]
        wide [:list :numeric]
        graph (-> {:root-scope root :scopes {[] {:signature-source assertion
                                                 :configured-contract {:type {:actual variable :expected variable}}
                                                 :signature {:return wide}}}}
                  (bind-use root actual edge owner target)
                  (assoc-in [:scopes [edge] :signature :return] wide)
                  (assoc-in [:scopes [] :bindings [root actual] :reference :actual-type] wide)
                  (assoc-in [:scopes [] :bindings [root expected]]
                            {:expression {:kind :value :value [1 2]} :reference {:mode :literal :actual-type narrow}}))
        solve #(get (asserted/reconcile {variable narrow} %) variable)
        with-domain (fn [t]
                      (-> graph
                          (assoc-in [:scopes [] :signature :return] t)
                          (assoc-in [:scopes [edge] :signature :return] t)
                          (assoc-in [:scopes [] :bindings [root actual] :reference :actual-type] t)))]
    (is (= wide (solve graph)))
    (is (= narrow (solve (with-domain [:list :text]))))
    (is (= narrow (solve (with-domain [:list :any]))))
    (let [source (assoc-in (native "core.collections" :list {:items [:list :any]} [:list :any]) [:root-entry :collection-op] :build-list)
          constructor (assoc-in (with-domain [:list :any]) [:scopes [edge] :signature-source] source)]
      (is (= [:list :any] (solve constructor)))
      (is (= narrow (solve (assoc-in constructor [:scopes [edge] :signature-source :root-entry :effects] #{:db}))))
      (is (= narrow (solve (assoc-in constructor [:scopes [] :bindings [root expected] :reference :mode] :value)))))
    (is (= narrow (solve (assoc graph :dependencies []))))
    (is (= narrow (solve (assoc-in graph [:scopes [] :metadata-proofs] {:actual {}}))))
    (is (= narrow (solve (assoc-in graph [:scopes [edge] :signature :return] :int))))))


(deftest a-dynamic-record-is-checked-at-the-assertion-operand
  (let [[owner target edge] (repeatedly 3 random-uuid)
        root [owner []]
        source (assoc-in (native "sample" :compare '{:actual a :expected a} 'a) [:root-entry :control-op] :assert-equal)
        {:keys [actual expected]} (:argument-paths source)
        address [root actual]
        literal [root expected]
        value {:outer {:inner 1}}
        type {:outer {:inner :int}}
        graph (-> {:root-scope root :scopes {[] {:signature-source source}}}
                  (bind-use root actual edge owner target)
                  (assoc-in [:scopes [edge] :signature :return] :any)
                  (assoc-in [:scopes [] :bindings address :reference :actual-type] :any)
                  (assoc-in [:scopes [] :bindings address :expected-type] type)
                  (assoc-in [:scopes [] :bindings literal]
                            {:expression {:kind :value :value value} :reference {:mode :literal :actual-type type}}))
        cells {address {:op :invoke :scope [owner [edge]] :target-id target :binding-id edge :type type}
               literal {:op :literal :value value :type type}}
        check #(asserted/dynamic-record-read %1 %2 {root source} address type)]
    (is (= type (check graph cells)))
    (is (= type (asserted/dynamic-record-read graph cells {root source} literal type)))
    (is (nil? (check graph (assoc-in cells [address :target-id] (random-uuid)))))
    (is (nil? (check graph (assoc-in cells [literal :value] {:outer nil}))))
    (is (nil? (check (assoc graph :dependencies []) cells)))
    (is (nil? (check (assoc-in graph [:scopes [edge] :signature :return] :text) cells)))))


(deftest selected-assertion-fields-retain-count-refinements
  (let [source (assoc-in (native "core.collections" :select-keys
                                 '{:m [:union :null [:map a :any]] :ks [:list :keyword]} [:map :keyword :any]) [:root-entry :collection-op] :select-fields)
        domain {:count [:refine :int [:>= 0]] :items [:list :any]}
        literal {:count 1 :items ["ok"]}
        matches? @#'asserted/selected-record?]
    (is (matches? source domain literal))
    (is (not (matches? source domain (assoc literal :count -1))))
    (is (not (matches? source domain (assoc literal :other true))))
    (is (not (matches? source (assoc domain :items [:list :text]) literal)))
    (is (not (matches? (assoc source :base-fn-id (random-uuid)) domain literal)))))


(deftest collection-comparison-keeps-required-row-fields
  (let [source (assoc-in (native "core.collections" :vec '{:coll [:list a]} '[:list a]) [:root-entry :collection-op] :realize-vector)
        rows [:list {:count [:refine :int [:>= 0]] :fn-name :any}]
        literal [{:count 2 :fn-name "a" :fn-id (random-uuid)}]
        accepts? @#'asserted/selected-rows?]
    (is (accepts? source rows literal))
    (is (not (accepts? source rows (assoc-in literal [0 :count] -1))))
    (is (not (accepts? source rows [(dissoc (first literal) :fn-name)])))
    (is (not (accepts? source rows [])))
    (is (not (accepts? (assoc source :base-fn-id (random-uuid)) rows literal)))))
