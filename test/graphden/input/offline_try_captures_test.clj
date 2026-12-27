(ns graphden.input.offline-try-captures-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.input.offline-try-captures :as captures]))


(deftest only-an-unchanged-empty-annotation-can-move
  (let [id (random-uuid)
        owner (random-uuid)
        slot (random-uuid)
        version-id (random-uuid)
        writer {:id id :fn-id owner :slot-id slot :value-present false}
        stamp (assoc writer :binding-id id :id version-id)
        row {:id id :fn-id owner :scope-path [] :target-path [slot] :expression-kind nil :value-present false}
        version (assoc row :input-binding-id id :id version-id)]
    (is (#'captures/unchanged? writer stamp row [version]))
    (testing "a literal nil, a type policy, or altered history must retain its diagnostic"
      (is (not (#'captures/unchanged? (assoc writer :value-present true) stamp
                                      (assoc row :value-present true) [version])))
      (is (not (#'captures/unchanged? writer stamp (assoc row :required false) [version])))
      (is (not (#'captures/unchanged? writer stamp row [(assoc version :id (random-uuid))])))
      (is (not (#'captures/unchanged? writer stamp row [version version]))))))


(deftest the-enclosing-projection-must-enter-the-same-physical-callback
  (let [owner (random-uuid)
        parent (random-uuid)
        body (random-uuid)
        rollback (random-uuid)
        item (random-uuid)
        by-id {parent {:ref-fn-id owner}}
        projection {:scope-path [parent body item]}]
    (is (#'captures/matches-reader? by-id owner [body item] projection))
    (is (not (#'captures/matches-reader? by-id owner [rollback item] projection)))
    (is (not (#'captures/matches-reader? by-id (random-uuid) [body item] projection)))
    (is (not (#'captures/matches-reader? by-id owner [item] projection)))))


(deftest relocation-keeps-version-and-origin-together
  (let [owner (random-uuid)
        id (random-uuid)
        slot (random-uuid)
        scope [(random-uuid)]
        row {:id id :fn-id owner :scope-path [] :target-path [slot]}
        version (assoc row :input-binding-id id :id (random-uuid))
        issue {:id id :code :other}
        plan {:exceptions [{:id id :code :cross-reference-input} issue]
              :mapping {:binding-origins {[[owner []] [slot]] id}}
              :additions {:input-binding [row] :input-binding-version [version]}}
        result (#'captures/relocate plan {id scope})]
    (is (= [issue] (:exceptions result)))
    (is (= {[[owner scope] [slot]] id} (get-in result [:mapping :binding-origins])))
    (is (= [(assoc row :scope-path scope)] (get-in result [:additions :input-binding])))
    (is (= [(assoc version :scope-path scope)] (get-in result [:additions :input-binding-version])))))


(deftest moving-captured-annotations-preserves-the-entire-public-input
  (let [[owner field edge id] (repeatedly 4 random-uuid)
        row {:id id :fn-id owner :scope-path [] :target-path [field]}
        target {:bindings {owner [row]} :by-id {id row}}
        port {:kind :input-field :address [[owner [edge]] [field]] :required true}
        check (fn [moved]
                (#'captures/capture-frame
                 {} (fn [t _]
                      {:status :checked
                       :public-input {:snapshot-id (random-uuid)
                                      :routes {[:arg] (if (get-in t [:by-id id]) moved port)}}})
                 target owner [row]))]
    (with-redefs-fn {#'captures/original-site (fn [_ _] {:scope-path [edge]})}
      (fn []
        (is (= {id {:scope-path [edge]}} (:edits (check port))))
        (is (nil? (check (assoc port :required false))))
        (is (nil? (check (assoc port :address [[owner []] [field]]))))))))
