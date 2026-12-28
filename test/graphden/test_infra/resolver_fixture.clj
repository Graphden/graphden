(ns graphden.test-infra.resolver-fixture
  "Create a branch-local resolver owner over a real installed input contract."
  (:require
    [graphden.executor.test-setup :as setup]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.graph-writer :as writer]))


(defn create!
  [storage owner parent field resolver value]
  (let [id (ids/fn-id (namespace owner) owner)]
    (writer/with-write [storage :graph]
                       (setup/create-derived! storage {:id id :name (name owner) :parent-ids [parent]})
                       (setup/create-input! storage id [(ids/slot-id parent field)]
                                            {:expression-kind "value" :value-present true :value value :resolver-fn-id resolver}))))
