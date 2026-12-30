(ns ^:serial graphden.crud.inheritance-reads-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.crud.inheritance :as inheritance]
    [graphden.crud.inheritance.plan :as plan]
    [graphden.crud.inheritance.snapshot :as snap]
    [graphden.storage.protocol.core :as sp]))


(defn- counting-storage
  [calls versions]
  #_{:clj-kondo/ignore [:missing-protocol-method]}
  (reify
    sp/StorageCRUD
    (query-entities
      [_ entity where]
      (swap! calls conj [entity where])
      [])

    (query-latest-per-group
      [_ entity where columns]
      (is (= :fn-version entity))
      (is (= [:fn-id :branch-id] columns))
      (swap! calls conj [entity where])
      (mapv versions (:fn-id where)))


    sp/StorageBatchCRUD

    (read-entities
      [_ entity ids]
      (swap! calls conj [entity ids])
      (into {} (map #(vector % {:id %})) ids))))


(defn- approved-plan
  [_ctx _storage _view command]
  (let [target {:id (:target-fn-id command)}]
    {:target target :rows {:fn [target]} :model {:allowed true :request command}}))


(deftest batch-fingerprints-share-reads-and-preserve-standalone-branch-scope
  (doseq [n [1 4 16]]
    (let [calls (atom [])
          ids (repeatedly n random-uuid)
          versions (into {} (map #(vector % {:id (random-uuid) :branch-id (random-uuid) :fn-id %})) ids)
          storage (counting-storage calls versions)
          commands (mapv #(hash-map :action "reparent" :target-fn-id %) ids)
          batch (with-redefs [plan/build approved-plan]
                  (#'inheritance/prepare-batch {} storage {:action "batch" :commands commands}))]
      (is (get-in batch [:model :allowed]))
      (is (= {:ns 1 :fn-version 1 :branch 1} (frequencies (map first @calls))))
      (is (= (set ids) (set (get-in @calls [1 1 :fn-id]))))
      (is (= n (count (:plans batch))))
      (doseq [{:keys [model rows]} (:plans batch)]
        (let [basis (snap/fingerprint-basis storage (snap/namespace-view storage) rows)]
          (is (= (snap/fingerprint basis (:request model) rows) (:expected-state model))))))))
