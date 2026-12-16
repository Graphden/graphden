(ns graphden.input.offline-reference-type-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-reference-type :as reference-type]
    [graphden.input.offline-revisions :as revisions]))


(deftest type-replay-is-atomic-across-history
  (let [[reader port writer result route target] (repeatedly 6 random-uuid)
        source {:branch [{}] :binding [{:id writer :ref-fn-id target}]}
        binding {:fn-id reader :scope-path [] :target-path [port] :expression-kind "ref" :ref-fn-id target}
        plan {:additions {:input-binding [(assoc binding :id writer)]
                          :input-binding-version [(assoc binding :input-binding-id writer)]}}
        history {:births {reader 2 route 2} :cuts (sorted-set 1 2 3) :graph identity}
        proof {:reader reader :port port :writer writer :result-type result :route route
               :matches? (fn [cut id] (and (<= 2 cut) (= target id)))}
        apply-plan #(reference-type/replay source %1 history {} %2)
        checked (atom [])]
    (with-redefs [revisions/structured-target-at (fn [_ _] identity)
                  reference-type/checked? (fn [cut _ spec] (swap! checked conj cut) (not= cut (:reject spec)))]
      (let [updated (apply-plan plan proof)]
        (is (= [2 3] @checked))
        (doseq [kind [:input-binding :input-binding-version]]
          (is (= result (get-in updated [:additions kind 0 :type-override-fn-id])))))
      (is (identical? plan (apply-plan plan (assoc proof :reject 3))))
      (is (identical? plan (apply-plan plan (assoc proof :matches? (fn [cut _] (= 2 cut))))))
      (doseq [changed [(update-in plan [:additions :input-binding-version] #(into % %))
                       (assoc-in plan [:additions :input-binding 0 :ref-fn-id] (random-uuid))
                       (assoc-in plan [:additions :input-binding-version 0 :deleted-at] 2)]]
        (is (identical? changed (apply-plan changed proof)))))))
