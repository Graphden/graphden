(ns graphden.input.offline-preview-route-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.callback-map :as callback]
    [graphden.input.migration :as migration]
    [graphden.input.offline-preview-route :as preview]
    [graphden.input.raw-ring-lookup :as raw]
    [graphden.packages.records.ids :as ids]))


(deftest raw-request-must-only-reach-checked-ring-fields
  (let [[start pair uri query other] (repeatedly 5 random-uuid)
        reads {start [pair] pair [uri query]}
        both [[start #{start pair uri}] [start #{start pair query}]]
        approved #{start pair uri query}
        check #(#'raw/closed-trails %1 %2 #{} #{})]
    (is (= approved (check reads both)))
    (is (empty? (check reads (take 1 both))))
    (is (empty? (check (update reads pair conj other) both)))
    (is (= approved (#'raw/closed-trails (update reads start conj other) both #{other} #{})))
    (is (= (conj approved other) (#'raw/closed-trails (update reads start conj other) both #{} #{other})))
    (is (empty? (#'raw/closed-trails (update reads start conj other (random-uuid)) both #{} #{other})))))


(deftest html-inputs-must-lead-to-a-single-writer
  (is (= [:operand :label :title] (#'preview/chain {:operand :label :label :title} :operand)))
  (is (thrown? clojure.lang.ExceptionInfo (#'preview/chain {:a :b :b :a} :a))))


(deftest preview-selection-keeps-the-omitted-namespace-default
  (let [[id mount edge usage] (repeatedly 4 random-uuid)
        handler (ids/fn-id "app.editor" :_pv-handler)
        owner (ids/fn-id "app.lookups" :fn-ns-path)
        field (ids/slot-id (ids/fn-id "core.collections" :get) :default)
        stored {:id (migration/derived-id :archived-ns-path-default owner [usage] field)
                :fn-id owner :scope-path [usage] :target-path [field]
                :expression-kind "value" :value-present true :value nil}
        selection {:fn-id handler :id id :scope-path [edge usage] :target-path [field]
                   :expression-kind "ref" :ref-fn-id callback/selector-id :value-present false}
        operand (fn [port value]
                  {:id (migration/derived-id :callback-envelope-operand id port)
                   :fn-id handler :scope-path [edge usage id] :target-path [(ids/slot-id callback/selector-id port)]
                   :expression-kind "value" :value-present true :value value})
        proof (fn [row fallback key]
                (let [rows [selection (operand :preferred field) (operand :secondary key) (operand :fallback fallback)]]
                  (#'callback/preview-fallback? {:bindings (into {} (map (juxt :id identity)) rows)}
                                                (assoc selection :origin-use-path [mount] :origin-fn-id handler)
                                                {:origin-use-path [mount edge]} row)))]
    (is (proof stored nil :default))
    (is (not (proof stored false :default)))
    (is (not (proof stored nil :other)))
    (is (not (proof (assoc stored :value false) nil :default)))
    (is (not (proof (assoc stored :id (random-uuid)) nil :default)))))
