(ns graphden.input.stored-route-scopes-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.stored-route-scopes :as scopes]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]))


(deftest secret-deletion-has-a-fixed-number-of-lookup-and-cleanup-partitions
  (let [secret (partial ids/fn-id "app.secrets")
        data (secret :_delete-secret-data)
        lookup (secret :_find-fn-usages-li-bindings)
        apply-id (secret :_delete-secret-apply)
        storage (secret :_delete-secret-apply-do-storage-cleanup)
        edge (fn [from to] {:id (random-uuid) :fn-id from :expression-kind "ref" :scope-path [] :ref-fn-id to})
        calls (repeatedly 4 #(edge data lookup))
        apply-edge (edge data apply-id)
        cleanup (edge apply-id storage)
        rows (concat calls [apply-edge cleanup])
        ids #{data lookup apply-id storage}
        ctx {:fns (zipmap ids (repeat {})) :bindings (into {} (map (juxt :id identity)) rows)}
        extra (edge data lookup)]
    (with-redefs [owned/owned-fn-id? ids]
      (is (= (into #{[(:id apply-edge)] [(:id apply-edge) (:id cleanup)]} (map (comp vector :id) calls))
             (scopes/partitions ctx data)))
      (is (nil? (scopes/partitions (update ctx :bindings dissoc (:id cleanup)) data)))
      (is (nil? (scopes/partitions (assoc-in ctx [:bindings (:id extra)] extra) data)))
      (is (nil? (scopes/partitions (assoc-in ctx [:fns data :parent-ids] [data]) data)))
      (is (nil? (scopes/partitions ctx (random-uuid)))))
    (with-redefs [owned/owned-fn-id? (disj ids lookup)]
      (is (nil? (scopes/partitions ctx data))))))
