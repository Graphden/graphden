(ns graphden.input.offline-marketplace-cards-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-marketplace-cards :as cards]
    [graphden.packages.records.ids :as ids]))


(deftest category-reader-keys-are-recovered-only-for-the-matching-stock-history
  (let [base (ids/fn-id "core.logic" :const)
        field (ids/slot-id base :value)
        owner (ids/fn-id "app.marketplace" :listing-categories)
        id (ids/binding-id owner field)
        stamp (random-uuid)
        current {"theme" ["dark"] "fns" ["data"] "keymap" ["vim-like"]}
        previous (assoc current "theme" ["light"])
        writer {:id id :fn-id owner :slot-id field :value-present true :value current}
        target (assoc (dissoc writer :slot-id) :scope-path [] :target-path [field] :expression-kind "value")
        source {:fn [{:id owner :parent-ids [base]}] :binding [writer]
                :binding-version [(assoc writer :binding-id id :id stamp :value previous)]}
        other (assoc target :id (random-uuid) :fn-id (random-uuid))
        plan {:additions {:input-binding [target other]
                          :input-binding-version [(assoc target :input-binding-id id :id stamp :value previous)]}}
        result (cards/replay-item source plan)]
    (is (= ["dark"] (get-in result [:additions :input-binding 0 :value :theme])))
    (is (= ["light"] (get-in result [:additions :input-binding-version 0 :value :theme])))
    (is (= other (get-in result [:additions :input-binding 1])))
    (is (= result (cards/replay-item source result)))
    (doseq [changed [(assoc-in source [:fn 0 :org-id] "tenant")
                     (assoc-in source [:binding-version 0 :id] (random-uuid))
                     (assoc-in source [:binding 0 :value] previous)
                     (assoc-in source [:binding-version 0 :value] current)]]
      (is (= plan (cards/replay-item changed plan))))))
