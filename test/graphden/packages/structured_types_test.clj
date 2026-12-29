(ns graphden.packages.structured-types-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.structured-types :as structured]))


(deftest marker-propagation-follows-native-ancestry
  (let [root (ids/fn-id "trusted" :collect)
        other (ids/fn-id "other" :collect)
        middle (random-uuid)
        child (random-uuid)
        graph {:fns {root {}
                     other {}
                     middle {:parent-ids [root]}
                     child {:parent-ids [other middle]}}}
        signatures {root {} child {:name :result} other {}}
        native {:collect {:namespace "trusted" :taint-propagate? true}}]
    (is (= {root {:taint-propagate? true}
            child {:name :result :primary-parent :collect :taint-propagate? true}
            other {}}
           (structured/linked-signatures graph signatures native)))
    (is (= signatures (structured/linked-signatures graph signatures {})))))


(deftest rule-ownership-requires-one-native-origin
  (let [left (ids/fn-id "app" :first-rule)
        right (ids/fn-id "app" :second-rule)
        child (random-uuid)
        graph {:fns {left {} right {} child {:parent-ids [left right]}}}
        signatures {child {:name :child}}
        definitions {:first-rule {:namespace "app"} :second-rule {:namespace "app"}}]
    (is (= signatures (structured/linked-signatures graph signatures definitions)))
    (is (= :first-rule
           (get-in (structured/linked-signatures graph signatures (dissoc definitions :second-rule))
                   [child :primary-parent])))))
