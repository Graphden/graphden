(ns graphden.input.offline-router-inputs-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-router-inputs :as router]))


(deftest router-memberships-retain-identity-across-reordering
  (let [owner (random-uuid)
        input (migration/derived-id :input-type owner)
        fields @#'router/fields
        original {:id (random-uuid) :fn-id input :slot-id (peek fields) :position 0}
        version (assoc original :id (random-uuid) :fn-slot-id (:id original))
        index {:fns {owner {:input-type-fn-id input}}
               :members {input [original {:position 0 :slot-id (random-uuid)} {:position 1 :slot-id (random-uuid)}]}}
        proposal (#'router/memberships index owner)
        plan {:additions {:fn-slot [original] :fn-slot-version [version]}}
        branch (random-uuid)
        source {:branch [{:id branch}] :fn-version [{:id (random-uuid) :fn-id owner :branch-id branch
                                                    :change-id (random-uuid) :change-revision 7}]}
        install #(changes/install source % index proposal [owner] :router-member-version)
        result (:additions (install plan))]
    (is (= fields (mapv :slot-id (sort-by :position (:fn-slot result)))))
    (is (= fields (mapv :slot-id (sort-by :position (:fn-slot-version result)))))
    (is (= (assoc original :position 5) (first (:fn-slot result))))
    (is (= (assoc version :position 5) (first (:fn-slot-version result))))
    (is (thrown? clojure.lang.ExceptionInfo (install (assoc-in plan [:additions :fn-slot-version 0 :position] 1))))))


(deftest only-identical-generated-router-projections-can-be-replaced
  (let [owners [@#'router/application @#'router/fixture (peek @#'router/presets)]
        row {:scope-path [(random-uuid)] :target-path [(random-uuid)] :projection-scope-path []
             :projection-path [(random-uuid)] :value-present false :expression-kind "projection"}
        rows (mapv #(assoc row :id (random-uuid) :fn-id %) owners)
        plan {:additions {:input-binding rows
                          :input-binding-version (mapv #(assoc % :input-binding-id (:id %)) rows)}}
        remove-copies #(#'router/remove-duplicates plan {:bindings (group-by :fn-id %)} [row])]
    (is (empty? (get-in (remove-copies rows) [:additions :input-binding])))
    (is (empty? (get-in (remove-copies rows) [:additions :input-binding-version])))
    (is (thrown? clojure.lang.ExceptionInfo (remove-copies (assoc-in rows [0 :projection-path] [(random-uuid)]))))
    (is (thrown? clojure.lang.ExceptionInfo (remove-copies (assoc-in rows [1 :required] true))))))
