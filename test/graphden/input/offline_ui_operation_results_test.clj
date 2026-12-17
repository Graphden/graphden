(ns graphden.input.offline-ui-operation-results-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-ui-operation-results :as ui-results]
    [graphden.packages.records.ids :as ids]))


(deftest archived-result-reuses-the-complete-existing-projection-group
  (let [[owner writer callee entry left right field destination-a destination-b] (repeatedly 9 random-uuid)
        legacy-source [@#'ui-results/result-field]
        target-field [field]
        existing (fn [id path target]
                   {:id id :fn-id callee :scope-path [path] :target-path [target]
                    :expression-kind "projection" :projection-scope-path [] :projection-path target-field})
        rows [(existing (random-uuid) left destination-a) (existing (random-uuid) right destination-b)]
        legacy (fn [projection]
                 (assoc projection :id (random-uuid) :fn-id owner :projection-path legacy-source
                        :scope-path (into [entry] (:scope-path projection))))
        claim {:owner owner :writer writer :reads (mapv legacy rows)}
        context {:by-id {entry {:ref-fn-id callee}} :bindings {}}
        redirect (fn [context claim] (#'ui-results/upstream-projections context {callee rows} claim))]
    (let [[project & other] (:reads (redirect context claim))]
      (is (empty? other))
      (is (= {:fn-id owner :scope-path [entry] :target-path target-field
              :expression-kind "projection" :projection-scope-path [] :projection-path legacy-source}
             (dissoc project :id))))
    (testing "A writer must have reached each archived downstream consumer"
      (is (nil? (redirect context (update claim :reads pop)))))
    (testing "An occupied upstream port keeps its own writer"
      (is (nil? (redirect (assoc-in context [:bindings owner] [{:scope-path [entry] :target-path target-field}]) claim))))))


(deftest typed-map-rename-only-coalesces-the-original-scoped-forward
  (let [[owner target writer] (repeatedly 3 random-uuid)
        assoc-id (ids/fn-id "core.collections" :assoc)
        dissoc-id (ids/fn-id "core.collections" :dissoc)
        map-port (ids/slot-id dissoc-id :map)
        type-id (ids/fn-id "core.refinements" :keyword-map)
        field (ids/slot-id target :result)
        marker (ids/binding-id target map-port)
        scope [writer]
        row {:id (migration/derived-id :lexical-read writer scope [field])
             :fn-id owner :scope-path scope :target-path [field]}
        index {:fields {field {:name "result" :source-slot-id map-port :type-fn-id type-id}}
               :fns {owner {:parent-ids [assoc-id]} target {:parent-ids [dissoc-id]}}
               :by-id {writer {:fn-id owner :scope-path [] :expression-kind "ref" :ref-fn-id target}
                       marker {:fn-id target :scope-path [] :target-path [map-port]
                               :expression-kind "projection" :projection-scope-path [] :projection-path [field]
                               :type-override-fn-id type-id}}}
        proof #'ui-results/forwarded-map-rename?]
    (is (proof index row field))
    (is (not (proof index (assoc row :id (random-uuid)) field)))
    (is (not (proof (assoc-in index [:by-id marker :type-override-fn-id] (ids/primitive-fn-id :jsonb)) row field)))
    (is (not (proof (update index :by-id dissoc marker) row field)))))


(deftest shared-formatter-requires-complete-sibling-reader-agreement
  (let [parent (ids/fn-id "app.ui-components" :component-export-result)
        [left right input edge field branch change] (repeatedly 7 random-uuid)
        result @#'ui-results/result-field
        stamp {:branch-id branch :change-id change :change-revision 1}
        reader {:expression-kind "projection" :scope-path [edge] :target-path [field]
                :projection-scope-path [] :projection-path [result] :value-present false}
        claim (fn [id]
                {:owner id :stamp stamp :member {:slot-id result}
                 :reads [(assoc reader :fn-id id :id (random-uuid))]})
        claims (mapv claim [left right])
        graph {:fns {parent {:input-type-fn-id input} left {:parent-ids [parent]} right {:parent-ids [parent]}}}
        shared #(#'ui-results/shared-result graph {parent [stamp]} {parent #{left right}} parent %)
        port (shared claims)]
    (is (= {:fn-id input :slot-id result :id (ids/fn-slot-id input result)} (:member port)))
    (is (= [(assoc reader :fn-id parent)] (mapv #(dissoc % :id) (:reads port))))
    (is (= port (shared (reverse claims))))
    (is (nil? (shared (pop claims))))
    (is (nil? (shared (assoc-in claims [1 :stamp :change-revision] 2))))
    (is (nil? (shared (assoc-in claims [0 :reads 0 :target-path] [(random-uuid)]))))))


(deftest callers-cannot-certify-a-missing-public-result
  (let [owner (random-uuid)
        parent (ids/fn-id "app.ui-components" :component-export-result)
        field @#'ui-results/result-field
        source {:binding [{:fn-id owner :slot-id field :ref-fn-id (random-uuid)}]}
        plan {:exceptions [{:code :cross-reference-input}]}
        target {:fns {@#'ui-results/renderer {:namespace-id "ui"}
                      owner {:namespace-id "ui" :parent-ids [parent]}}
                :fields {field {:name "result" :source-slot-id @#'ui-results/native-map-field
                                :type-fn-id @#'ui-results/result-type}}
                :bindings {} :by-id {}}]
    (with-redefs [ordinary/index-target (constantly target)
                  ordinary/inherited-value-claims (constantly [{:owner owner :reads []}])
                  ordinary/install-group (fn [& _] (throw (ex-info "Unexpected caller-only installation" {})))]
      (is (= plan (ui-results/replay source plan {} {}))))))
