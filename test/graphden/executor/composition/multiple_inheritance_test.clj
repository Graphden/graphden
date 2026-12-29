(ns ^:integration graphden.executor.composition.multiple-inheritance-test
  "Ordered parent edges on a callable with an explicit input."
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.interface :as exec]
    [graphden.executor.test-setup :as setup]
    [graphden.storage.protocol.core :as sp]))


(use-fixtures :once (setup/create-container-fixture))


(use-fixtures :each
  (setup/create-clean-db-fixture)
  exec/with-clean-registry)


(deftest sync-multiple-parents-test
  (let [storage (setup/create-versioned-test-storage)]
    (try
      (let [parents (mapv #(:id (setup/create-base-fn! storage %)) ["base-a" "base-b"])
            child (setup/create-derived! storage {:id (random-uuid) :name "child" :parent-ids parents})
            stored (sp/read-entity storage :fn (:id child))]
        (is (vector? (:parent-ids stored)))
        (is (= parents (:parent-ids stored)))
        (is (uuid? (:input-type-fn-id stored))))
      (finally (sp/close storage)))))
