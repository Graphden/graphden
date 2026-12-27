(ns graphden.input.captured-effects-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.captured-effects :as captured]))


(deftest only-an-outer-clock-shared-by-checked-projections-is-reusable
  (let [[owner target clock slot tick a b] (repeatedly 7 random-uuid)
        root [owner []]
        timestamp [root [slot]]
        producer [owner [tick]]
        left [owner [a]]
        right [owner [b]]
        writer {:target-id target :root-entry {:effects #{:db}} :effects #{:db :time}}
        read-cell {:op :read :source timestamp}
        read-proof {:expression {:kind :projection :scope root :path [slot]}
                    :reference {:mode :projection :source timestamp}}
        plan {:scopes {producer {:root-entry {:effects #{:time}} :effects #{:time}} left writer right writer}
              :expressions {timestamp {:op :invoke :scope producer :target-id clock :binding-id tick}
                            [left [slot]] read-cell [right [slot]] read-cell}}
        analysis {:scopes {[] {:bindings {timestamp {:binding-id tick :expression {:kind :ref :fn-id clock}
                                                     :reference {:mode :value}}}}
                           [tick] {:fn-id clock}
                           [a] {:bindings {[left [slot]] read-proof}}
                           [b] {:bindings {[right [slot]] read-proof}}}}]
    (is (= {left [timestamp] right [timestamp]} (captured/time-inputs plan analysis)))
    (doseq [changed [(assoc-in plan [:scopes left :target-id] (random-uuid))
                     (assoc-in plan [:scopes left :root-entry :effects] #{:time :db})
                     (assoc-in plan [:scopes [owner [a (random-uuid)]] :root-entry :effects] #{:time})
                     (assoc-in plan [:expressions timestamp :resolver-call?] true)
                     (assoc-in plan [:expressions [left [slot]] :source] [left [slot]])
                     (assoc-in plan [:expressions [right [slot]] :default-source] timestamp)]]
      (is (empty? (captured/time-inputs changed analysis))))
    (is (empty? (captured/time-inputs plan (update-in analysis [:scopes [b]] dissoc :bindings))))))
