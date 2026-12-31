(ns graphden.input.analysis-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.analysis :as analysis]
    [graphden.input.archived-alias-reads :as alias-reads]
    [graphden.input.checking :as checking]
    [graphden.input.context :as context]
    [graphden.packages.records.ids :as ids]))


(defn- fixture
  []
  (let [[owner root field] (repeatedly 3 random-uuid)]
    {:owner owner :field field
     :context (context/build-context
                {:fns {owner {:input-type-fn-id root}}
                 :members {root [{:id (random-uuid) :slot-id field :position 0}]}
                 :fields {field {:id field :name "name" :required true
                                 :type-fn-id (get (ids/primitive-fn-ids) :text)}}})}))


(defn- bind-row
  [owner field expression]
  (merge {:id (random-uuid) :fn-id owner :scope-path [] :target-path [field]} expression))


(deftest archived-alias-precedence-requires-the-exact-inherited-projection
  (let [[owner parent usage leaf field primary input-alias] (repeatedly 7 random-uuid)
        path [usage leaf]
        projection (fn [id from scope]
                     (assoc (bind-row id field {:expression-kind "projection"
                                                :projection-path [from]
                                                :projection-scope-path []
                                                :value-present false})
                            :scope-path scope))
        replacement (projection owner input-alias path)
        original (projection parent primary [leaf])
        receipt (alias-reads/declaration {(:id replacement) (:id original)})
        ctx {:fns {owner {:constraint receipt} parent {:constraint true}}
             :bindings (into {} (map (juxt :id identity)) [replacement original])}
        local [(assoc original :origin-fn-id parent :origin-use-path [usage])
               (assoc replacement :origin-fn-id owner :origin-use-path [])]
        select (fn [context scope rows] (alias-reads/with-precedence context [owner scope] rows))
        unrelated (assoc (first local) :id (random-uuid))]
    (is (= [(second local)] (select ctx path local)))
    (let [stored (fn [row]
                   (reduce #(update %1 %2 (partial mapv str)) row
                           [:scope-path :target-path :projection-scope-path :projection-path]))
          sql (update ctx :bindings #(update-vals % stored))]
      (is (= [(second local)] (select sql path local)))
      (is (= local (select (assoc-in sql [:bindings (:id original) :target-path] [(str (random-uuid))])
                           path local))))
    (is (= local (select ctx [leaf] local)))
    (is (= local (select (assoc-in ctx [:fns owner :constraint]
                                   (alias-reads/declaration {(:id replacement) (:id unrelated)}))
                         path local)))
    (is (= local (select (assoc-in ctx [:bindings (:id original) :required] true) path local)))
    (is (= (conj local unrelated) (select ctx path (conj local unrelated))))))


(deftest local-occupancy-does-not-claim-type-checking-without-adapter-test
  (let [{:keys [owner field context]} (fixture)
        row (bind-row owner field {:expression-kind "value" :value-present true :value "bound"})
        result (analysis/analyze-input (assoc-in context [:bindings (:id row)] row) owner)]
    (is (= [] (:required-addresses result)))
    (is (= :incomplete (:status result)))
    (is (= [{:code :type-checker-required :address [[owner []] [field]]}] (:diagnostics result)))
    (is (false? (get-in result [:coverage :type-checker])))))


(deftest unbound-required-input-is-distinct-from-a-type-error-test
  (let [{:keys [owner field context]} (fixture)
        result (analysis/analyze-input context owner)]
    (is (= [[[owner []] [field]]] (:required-addresses result)))
    (is (= :incomplete (:status result)))
    (is (= {} (:bindings result)))))


(deftest evaluated-ref-availability-is-an-explicit-coverage-gap-test
  (let [{:keys [owner field context]} (fixture)
        target (random-uuid)
        row (bind-row owner field {:expression-kind "ref" :ref-fn-id target})
        result (analysis/analyze-input
                 (-> context (assoc-in [:fns target] {:id target})
                     (assoc-in [:signatures target] {:return :text :args {:source :int} :effects #{:db}})
                     (assoc-in [:bindings (:id row)] row)) owner)]
    (is (nil? (:effective-contract result)))
    (is (false? (get-in result [:coverage :recursive-availability])))
    (is (contains? (set (map :code (:diagnostics result))) :reference-availability-required))
    (is (= target (get-in result [:bindings [[owner []] [field]] :expression :fn-id])))))


(deftest duplicate-supplied-binding-path-is-never-map-overwritten-test
  (let [{:keys [owner field context]} (fixture)
        a (bind-row owner field {:expression-kind "value" :value-present true :value "same"})
        b (assoc a :id (random-uuid))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid structured input binding"
          (analysis/analyze-input (assoc context :bindings {(:id a) a (:id b) b}) owner)))))


(deftest replayed-rows-belong-to-one-final-function-use
  (let [{:keys [owner field context]} (fixture)
        child (random-uuid)
        ctx (assoc-in context [:fns child] {:input-type-fn-id (get-in context [:fns owner :input-type-fn-id])
                                            :parent-ids [owner]})
        row (assoc (bind-row owner field {:expression-kind "value" :value-present true :value "parent"}) :kind :input-binding)
        replay (analysis/with-use-bindings ctx {owner [row]})
        bound (get-in (analysis/analyze-input replay owner) [:bindings [[owner []] [field]]])]
    (is (not= (:snapshot-id ctx) (:snapshot-id replay)))
    (is (= [owner (:id row)] ((juxt :origin-fn-id :binding-id) bound)))
    (is (= [[[child []] [field]]] (:required-addresses (analysis/analyze-input replay child))))
    (is (empty? (:bindings ctx)))
    (doseq [invalid [(assoc row :fn-id child) (assoc row :org-id (random-uuid))
                     (assoc row :required true) (assoc row :scope-path [(random-uuid)])]]
      (is (thrown? clojure.lang.ExceptionInfo (analysis/with-use-bindings ctx {owner [invalid]}))))
    (is (thrown? clojure.lang.ExceptionInfo (analysis/with-use-bindings ctx {owner [row row]})))
    (is (thrown? clojure.lang.ExceptionInfo (analysis/with-use-bindings replay {child [row]})))
    (let [existing (assoc row :id (random-uuid))
          stored (assoc-in ctx [:bindings (:id existing)] existing)]
      (is (thrown? clojure.lang.ExceptionInfo (analysis/with-use-bindings stored {owner [existing]})))
      (is (thrown? clojure.lang.ExceptionInfo
            (analysis/analyze-input (analysis/with-use-bindings stored {owner [row]}) owner))))))


(deftest nested-map-alias-does-not-expose-a-second-callback-parameter
  (let [[owner edge source inherited] (repeatedly 4 random-uuid)
        ctx {:fields {source {:source-slot-id inherited}}}
        domain [:union :null [:map :keyword :any]]
        contract {:fields [{:id source :type domain} {:id inherited :type domain}]}
        row {:id (random-uuid) :fn-id owner :origin-fn-id owner
             :scope-path [] :target-path [inherited] :value-present false
             :projection-scope-path [] :projection-path [source]}
        nested (fn [c d r] (#'analysis/nested-alias-binding c d [edge] r))]
    (is (= row (#'analysis/nested-alias-binding ctx contract [] row)))
    (is (= (assoc row :expression-kind "projection") (nested ctx contract row)))
    (is (= row (nested {} contract row)))
    (is (= row (nested ctx (assoc-in contract [:fields 0 :type] :any) row)))
    (doseq [changed [(assoc row :origin-fn-id edge) (assoc row :scope-path [edge])
                     (assoc row :projection-scope-path [edge]) (assoc row :expression-kind "value")]]
      (is (= changed (nested ctx contract changed))))))


(deftest empty-literals-leave-shared-element-variables-open
  (doseq [kind [:list :set]]
    (let [id (random-uuid)
          generic [kind 'a]
          empty-type [kind :never]
          target (fn [sibling mode]
                   (checking/literal-target
                     {:fields [{:id id :type generic} {:id (random-uuid) :type sibling}]}
                     [id] generic {:mode mode :actual-type empty-type}))]
      (is (= empty-type (target 'a :literal)))
      (is (= empty-type (target [:list 'a] :literal)))
      (is (= generic (target 'b :literal)))
      (is (= generic (target 'a :value))))))
