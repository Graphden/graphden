(ns graphden.input.offline-shared-readers-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.callback-map :as callback]
    [graphden.input.migration :as migration]
    [graphden.input.offline-shared-readers :as readers]))


(deftest a-mounted-projection-can-only-collapse-onto-the-same-source
  (let [[owner edge source port] (repeatedly 4 random-uuid)
        row {:id (random-uuid) :fn-id owner :scope-path [edge (random-uuid)] :target-path [(random-uuid)]
             :expression-kind "projection" :projection-scope-path [] :projection-path [source] :value-present false}
        moved (assoc row :scope-path [edge] :target-path [port])
        apply-edit #(#'readers/override {:bindings {owner %}} row [edge] {:projection-path [port]})]
    (is (= [:move [row moved]] (apply-edit [])))
    (is (= [:drop row] (apply-edit [(assoc moved :id (random-uuid))])))
    (doseq [changed [{:required true} {:projection-path [(random-uuid)]} {:projection-scope-path [edge]}]]
      (is (thrown? clojure.lang.ExceptionInfo (apply-edit [(merge moved changed)]))))))


(deftest packed-selection-must-fall-back-to-the-actual-inherited-writer
  (let [[owner parent edge via source port target dest] (repeatedly 8 random-uuid)
        id (migration/derived-id :callback-envelope-lookup owner [edge via] [target])
        selector {:fn-id owner :id id :ref-fn-id callback/selector-id :scope-path [edge via] :target-path [target]}
        decl {:id owner :constraint (callback/declaration (random-uuid) parent (random-uuid) #{id} {})}
        writer {:fn-id parent :scope-path [] :target-path [port] :expression-kind "projection"
                :projection-scope-path [] :projection-path [source] :value-present false}
        check (fn [key offset fallback]
                (let [choice [(str id) ["uuid" (str key)] nil [offset (str fallback)]]
                      idx {:fns {owner (callback/pack decl [choice])}
                           :by-id {edge {:ref-fn-id parent}} :bindings {parent [writer]}}]
                  (#'readers/override idx selector [edge] {:id dest :projection-path [port]})))]
    (is (= [:claim [owner id dest]] (check target 1 source)))
    (is (thrown? clojure.lang.ExceptionInfo (check source 1 source)))
    (is (thrown? clojure.lang.ExceptionInfo (check target 2 source)))
    (is (thrown? clojure.lang.ExceptionInfo (check target 1 port)))))


(deftest shared-port-requires-all-the-same-physical-readers
  (let [[child owner use-id port a b] (repeatedly 6 random-uuid)
        reads (mapv (fn [id] {:id (random-uuid) :fn-id child :scope-path [id] :target-path [port]
                              :expression-kind "projection" :projection-scope-path [] :projection-path [port]
                              :value-present false}) [a b])
        copies (mapv #(assoc % :id (random-uuid) :fn-id owner :scope-path [use-id (first (:scope-path %))]) reads)
        proposal (fn [rows]
                   (#'readers/duplicate-projections
                     {:by-id {use-id {:fn-id owner :ref-fn-id child :scope-path [] :id use-id}}
                      :bindings {child reads owner rows}} child port))]
    (is (= [[use-id] [port]] ((juxt :scope-path :target-path) (second (:move (first (proposal copies)))))))
    (doseq [changed [(pop copies) (conj copies (first copies))
                     (assoc-in copies [0 :required] true)
                     (assoc-in copies [0 :projection-path] [(random-uuid)])
                     (assoc-in copies [0 :projection-scope-path] [use-id])]]
      (is (empty? (proposal changed))))))
