(ns graphden.test-infra.resolver-fixture
  "Create a branch-local resolver owner over a real installed input contract."
  (:require
    [graphden.input.access :as access]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.tx :as tx]))


(defn create!
  [storage owner parent field resolver value]
  (binding [access/*offline?* true]
    (tx/in-transaction
      storage
      (fn [st]
        (let [id (ids/fn-id (namespace owner) (keyword (name owner)))
              input (:input-type-fn-id (sp/read-entity st :fn parent))]
          (sp/create-entity st :fn {:id id :name (name owner) :parent-ids [parent] :input-type-fn-id input})
          (sp/create-entity st :input-binding
                            {:id (random-uuid) :fn-id id :scope-path [] :target-path [(ids/slot-id parent field)]
                             :expression-kind "value" :value-present true :value value :resolver-fn-id resolver}))))))
