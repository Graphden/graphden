(ns ^:serial graphden.crud.ref-many-owners-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.crud.entities.delete-batch :as delete]
    [graphden.crud.entities.input-references :as input-refs]
    [graphden.crud.inheritance.overlay :as overlay]
    [graphden.crud.inheritance.snapshot :as snap]
    [graphden.storage.postgres.core :as pg]
    [graphden.storage.postgres.util :as util]
    [graphden.storage.protocol.core :as sp]
    [graphden.versioning.storage.core :as vs]
    [graphden.versioning.storage.resolution :as resolution]))


(deftest postgres-reads-one-indexed-union-per-parameter-budget
  (let [storage (pg/map->PostgresStorage {:pool (Object.)})
        plans (atom [])
        ids (vec (repeatedly 64 random-uuid))
        owner (random-uuid)]
    (binding [util/*jdbc-override*
              {:execute! (fn [ds query _]
                           (swap! plans conj (util/current-read-plan ds query))
                           [{:owner_id owner}])}]
      (is (= [] (sp/query-ref-many-owners-batch storage :fn :parent-ids [])))
      (is (empty? @plans))
      (doseq [n [2 8 64]]
        (reset! plans [])
        (let [targets (subvec ids 0 n)]
          (is (= [owner] (sp/query-ref-many-owners-batch storage :fn :parent-ids (into targets targets))))
          (is (= [{:select-distinct [:owner_id] :from [:fn_parent_ids] :where [:in :target_id targets]}]
                 @plans))))
      (reset! plans [])
      (binding [util/*max-statement-params* 21]
        (is (= [owner] (sp/query-ref-many-owners-batch storage :fn :parent-ids ids)))
        (is (= 4 (count @plans)))
        (is (= [:= :target_id (peek ids)] (:where (last @plans))))))))


(deftest versioned-owners-resolve-one-visible-union-on-the-requested-branch
  (let [calls (atom [])
        base #_{:clj-kondo/ignore [:missing-protocol-method]}
        (reify
          sp/StorageRefManyOwners
          (read-ref-many-owners
            [_ entity field ids]
            (swap! calls conj [entity field ids])
            [1 2 3])


          sp/StorageBatchCRUD

          (read-entities
            [_ entity ids]
            (swap! calls conj [entity ids])
            {1 {:id 1} 2 {:id 2}}))
        resolve-live (fn [storage entity rows branch]
                       (is (identical? storage base))
                       (swap! calls conj [entity branch (set (map :id rows))])
                       {branch {:id branch}})]
    (with-redefs [resolution/resolve-entities-batch resolve-live]
      (doseq [branch [1 2]]
        (reset! calls [])
        (is (= [branch] (sp/query-ref-many-owners-batch (vs/->VersionedStorage base branch)
                                                        :fn :parent-ids [10 11])))
        (is (= [[:fn :parent-ids [10 11]] [:fn [1 2 3]] [:fn branch #{1 2}]] @calls))))))


(deftest projected-owners-honor-changes-and-scalar-decorators
  (let [calls (atom [])
        decorated #_{:clj-kondo/ignore [:missing-protocol-method]}
        (reify sp/StorageBatchCRUD
          (query-ref-many-owners
            [_ entity field target]
            (swap! calls conj [entity field target])
            [1 2 3]))
        storage (overlay/project decorated {:fn {1 {:id 1 :parent-ids [12]}
                                                 4 {:id 4 :parent-ids [10 11]}}}
                                 {:fn #{2}})]
    (is (= #{3 4} (set (sp/query-ref-many-owners-batch storage :fn :parent-ids [10 11 10]))))
    (is (= [[:fn :parent-ids 10] [:fn :parent-ids 11]] @calls))))


(deftest descendant-reads-scale-with-depth-and-delete-reads-the-set-once
  (doseq [n [2 16 64]]
    (let [roots (set (range n))
          children (set (range n (* 2 n)))
          calls (atom [])
          storage (reify sp/StorageRefManyOwners
                    (read-ref-many-owners
                      [_ _ _ ids]
                      (swap! calls conj (set ids))
                      (if (some roots ids) (vec children) [])))
          visited (atom [])
          checked (atom [])]
      (with-redefs [snap/collect (fn [_ ids] ids)
                    input-refs/assert-unused! (fn [_ ids] (swap! checked conj ids))]
        (snap/visit-descendants! storage roots (fn [_ ids] (swap! visited into ids)))
        (is (= [roots children] @calls))
        (is (= children (set @visited)))
        (is (= n (count @visited)))
        (reset! calls [])
        (is (thrown? clojure.lang.ExceptionInfo (#'delete/validate-references! storage roots)))
        (is (= [roots] @calls))
        (is (empty? @checked))
        (reset! calls [])
        (let [all (into roots children)]
          (#'delete/validate-references! storage all)
          (is (= [all] @calls @checked)))))))
