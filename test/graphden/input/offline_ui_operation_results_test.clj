(ns graphden.input.offline-ui-operation-results-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.input.offline-ui-operation-results :as ui-results]))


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
