(ns ^:integration ^:serial graphden.packages.storage.resolve-versioned-rows-test
  "End-to-end tests for `:resolve-versioned-rows` — pure graph
   composition equivalent of `versioning.storage.resolution/
   resolve-all-entities`. Verifies the graph output matches the
   Clojure source-of-truth on the same isolated main branch."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.executor.test-setup :as setup]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.exec-harness :as eh :refer [*storage*]]
    [graphden.versioning.storage.core :as vs]
    [graphden.versioning.storage.resolution :as res]))


(use-fixtures :once
  (setup/create-container-fixture)
  (eh/exec-fixture (str (ns-name *ns*)) ["core" "web"]))


(deftest resolve-versioned-rows-matches-storage
  (let [storage (vs/unwrap *storage*)
        branch (:id (first (sp/query-entities *storage* :branch {:name "main"})))
        resolve-rows (eh/prepare-stock "resolve-versioned-rows")]
    (doseq [entity [:fn :fn-slot :input-binding]]
      (testing (name entity)
        (let [{:keys [version-entity version-id-field version-data-fields]} (res/entity-config entity)
              ;; Constraints can contain executable predicates outside the data argument domain.
              fields (filterv #(not= :constraint %) version-data-fields)
              data-row #(dissoc % :constraint)
              versions (group-by version-id-field (map data-row (sp/query-entities storage version-entity {:branch-id branch})))
              comparable #(select-keys % (conj fields :id))
              ;; Keep every version of an identity together, within the argument size budget.
              resolve-batch (fn [batch]
                              (resolve-rows {:identities (mapv data-row batch)
                                             :version-rows (into [] (mapcat (comp versions :id)) batch)
                                             :branch-chain [branch]
                                             :version-id-field version-id-field
                                             :version-data-fields fields}))
              actual (into [] (mapcat resolve-batch) (partition-all 64 (sp/query-entities storage entity {})))
              expected (res/resolve-all-entities storage entity branch {})]
          (is (= (count expected) (count actual)))
          (is (= (set (map comparable expected)) (set (map comparable actual)))))))))
