(ns ^:serial graphden.crud.delete-batch-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.crud.entities.delete-batch :as batch]
    [graphden.crud.entities.function-batch-budget :as budget]
    [graphden.crud.entities.input-references :as input-refs]
    [graphden.crud.entities.invalidation :as invalidation]
    [graphden.crud.type-check :as type-check]
    [graphden.executor.browser-input :as browser-input]
    [graphden.executor.browser-source :as source]
    [graphden.executor.compile-runtime :as runtime]
    [graphden.input.migration :as migration]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.tx :as tx]
    [graphden.tenancy.context :as tenancy]))


(deftest transaction-local-delete-requires-live-writer-test
  (let [connection (Object.)
        other-connection (Object.)
        context {:connection connection :active? (atom true) :writer-scope (atom :global)}
        reads (atom 0)]
    (with-redefs [sp/read-entities (fn [& _] (swap! reads inc) {})]
      (doseq [[active token datasource]
              [[nil nil connection]
               [context nil connection]
               [context context other-connection]
               [(assoc context :active? (atom false)) context connection]
               [(assoc context :writer-scope (atom nil)) context connection]]]
        (binding [tx/*transaction-context* active]
          (with-redefs [tx/datasource (constantly datasource)
                        tx/writer-context (constantly token)]
            (is (= :graph-write/transaction-required
                   (try (batch/delete-locked! {} []) nil
                        (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))))
      (is (zero? @reads)))))


(deftest deletion-publication-refuses-uncommitted-transaction-test
  (binding [tx/*transaction-context* {:connection (Object.) :active? (atom true)}]
    (is (= :graph-write/commit-boundary-required
           (try (batch/publish! {} nil {}) nil
                (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))))


(deftest parse-exact-receipts-test
  (let [row {:id (str (random-uuid)) :name "owned" :namespace-id (str (random-uuid))}
        parsed (batch/parse-receipts {:functions [row]})]
    (is (= [(-> row (update :id parse-uuid) (update :namespace-id parse-uuid))] parsed))
    (is (= parsed (batch/parse-receipts {:functions parsed})))
    (doseq [input [nil false 1 "functions" [] {} {:functions nil} {:functions []}
                   {:functions row} {:functions [row row]} {:functions [row] :extra true}
                   {:functions (vec (repeat (inc budget/max-functions) row))}
                   {:functions [nil]} {:functions [42]}
                   {:functions [(assoc row :id "bogus")]}
                   {:functions [(assoc row :namespace-id [])]}
                   {:functions [(assoc row :name " ")]}
                   {:functions [(dissoc row :namespace-id)]}
                   {:functions [(assoc row :extra "not allowed")]}]]
      (is (= :validation-error/delete-receipts
             (try (batch/parse-receipts input) nil
                  (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))))


(deftest exact-receipt-count-boundary-test
  (let [namespace-id (str (random-uuid))
        rows (mapv (fn [index]
                     {:id (str (random-uuid)) :name (str "owned-" index)
                      :namespace-id namespace-id})
                   (range (inc budget/max-functions)))]
    (is (= budget/max-functions
           (count (batch/parse-receipts {:functions (pop rows)}))))
    (is (= :validation-error/delete-receipts
           (try (batch/parse-receipts {:functions rows}) nil
                (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))))


(deftest bulk-delete-rechecks-surviving-diamond-once-test
  (let [[a b c d] (repeatedly 4 random-uuid)
        checked (atom [])]
    (with-redefs [runtime/ctx-reverse-deps (constantly {a #{b c} b #{c} c #{d}})
                  type-check/type-check-fn-after-mutation!
                  (fn [_ id {:keys [record-structured!]}] (is (fn? record-structured!)) (swap! checked conj id) nil)]
      (is (= #{c d} (type-check/recheck-deleted-fns! {} nil #{a b})))
      (is (= [c d] @checked)))))


(deftest compound-invalidation-retains-exact-seeds-test
  (let [ids (set (repeatedly 3 random-uuid))]
    (is (= ids (invalidation/affected-fn-ids nil :fn {:ids ids})))
    (is (= #{} (invalidation/affected-fn-ids nil :fn {:ids []})))
    (is (nil? (invalidation/affected-fn-ids nil :fn {})))))


(deftest full-component-cleanup-authorizes-each-generated-owner-in-bounded-reads
  (let [home (random-uuid)
        rows (into {} (repeatedly 2594 #(let [id (random-uuid)]
                                          [id {:id id :namespace-id home :input-type-fn-id (random-uuid)}])))
        calls (atom [])
        policy (constantly nil)
        installed {:branch (random-uuid)}]
    (with-redefs [tenancy/browser-source-policy (constantly policy)
                  browser-input/implementation-owners (fn [_ functions _] (map :id functions))
                  source/capture-nodes (fn [_ ids authorize!]
                                         (is (identical? policy authorize!))
                                         (swap! calls conj (vec ids))
                                         {:fns (mapv rows ids)})
                  browser-input/generated-owners (fn [catalog graph]
                                                   (is (identical? installed catalog))
                                                   (into {} (map (juxt :input-type-fn-id :namespace-id)) (:fns graph)))]
      (binding [source/*installed-inputs* installed]
        (with-redefs-fn {#'batch/validate-identities! (fn [_ expected] (into {} (map (juxt :id identity)) expected))}
          #(let [all (#'batch/include-implementations {} rows)]
             (is (= (* 2 (count rows)) (count all)))
             (is (= (set (keys rows)) (set (mapcat identity @calls))))
             (is (every? (fn [ids] (<= (count ids) 512)) @calls))))))))


(deftest generated-input-retirement-batches-reads-and-preserves-shared-targets
  (let [owners (mapv (fn [_]
                       (let [row {:id (random-uuid)}]
                         (assoc row :input-type-fn-id (:id (migration/input-type-record row))))) (range 64))
        [shared linked typed inherited] (map :input-type-fn-id owners)
        live (random-uuid)
        rows {:fn [{:id live :input-type-fn-id shared}
                   {:id (random-uuid) :return-type-fn-id typed}]
              :input-binding [{:fn-id live :resolver-fn-id linked}
                              {:fn-id (random-uuid) :ref-fn-id (:input-type-fn-id (last owners))}]
              :slot [{:type-fn-id inherited}]}
        calls (atom [])
        authorized (atom #{})
        removed (atom #{})]
    (with-redefs [tenancy/current-platform-tier? (constantly true)
                  tenancy/tenancy-addon-active? (constantly false)
                  sp/read-entities (fn [_ entity ids]
                                     (swap! calls conj entity)
                                     (into {} (map (fn [id] [id {:id id}])) ids))
                  sp/query-entities (fn [_ entity where]
                                      (let [[field ids] (first where)
                                            wanted (set ids)]
                                        (swap! calls conj [entity field])
                                        (filterv #(wanted (field %)) (rows entity))))
                  writer/assert-write-authorized! (fn [_ _ _ id] (swap! authorized conj id))
                  sp/delete-entity (fn [_ _ id] (swap! removed conj id))]
      (binding [sp/*max-batch-size* 64]
        (input-refs/retire-inputs! {} owners))
      (is (= 10 (count @calls)))
      (is (= (set (map :input-type-fn-id (drop 4 owners))) @removed))
      (is (= @authorized @removed)))))
