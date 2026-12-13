(ns graphden.input.offline-ui-operation-results-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.input.migration :as migration]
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
