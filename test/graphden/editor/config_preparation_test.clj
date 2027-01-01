(ns ^:serial graphden.editor.config-preparation-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.crud.entities.invalidation :as invalidation]
    [graphden.editor.cohort-preparation :as cohort]
    [graphden.editor.config-preparation :as preparation]
    [graphden.editor.config-templates :as templates]
    [graphden.executor.browser-input :as browser-input]
    [graphden.executor.browser-source :as source]
    [graphden.executor.context :as context]
    [graphden.executor.source-contract :as contract]
    [graphden.input.access :as access]
    [graphden.input.authority :as authority]
    [graphden.input.storage :as inputs]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.protocol.core :as sp]
    [graphden.system.branch-router.epoch :as epoch]))


(deftest unknown-storage-layout-cannot-reserve-resolved-absent-identities
  (is (= :unsupported-storage
         (try
           (preparation/prepared-records {} nil nil
                                         (fn [& _] (throw (ex-info "Unexpected source authorization" {})))
                                         nil (random-uuid))
           nil
           (catch clojure.lang.ExceptionInfo error (:reason (ex-data error)))))))


(deftest committed-preparation-keeps-cleanup-receipt-after-publication-failure
  (let [id (random-uuid)
        generated (random-uuid)
        namespace-id (random-uuid)
        receipt {:id id :created true :committed true :functions [id] :namespaces [namespace-id]}
        calls (atom [])
        result (with-redefs [context/invalidate-graph-cache!
                             (fn [_ ids]
                               (swap! calls conj ids)
                               (throw (ex-info "PRIVATE exception detail" {:private "PRIVATE data"})))]
                 (#'preparation/publish! {} nil (assoc receipt ::preparation/generated [generated])))]
    (is (= [[id generated]] @calls))
    (is (= receipt (dissoc result :publication-warnings)))
    (is (= [{:reason "Your editor configuration was created. Refresh the editor to reload its derived state."}]
           (:publication-warnings result)))))


(deftest namespace-only-home-setup-acknowledges-its-committed-epoch
  (let [id (random-uuid)
        result {:setup true :home {:id id :name "personal"} :changed-namespaces [id]}
        calls (atom [])]
    (with-redefs [context/invalidate-graph-cache! (fn [& _] (throw (ex-info "No function was created" {})))
                  invalidation/notify-after-write! (fn [& _] (throw (ex-info "No function was changed" {})))
                  epoch/note-graph-epoch-validated! (fn [storage]
                                                      (is (= ::storage storage))
                                                      (swap! calls conj :acknowledged))]
      (is (= result (#'preparation/publish! {} ::storage result)))
      (is (= [:acknowledged] @calls))
      (reset! calls [])
      (is (= {:setup true} (#'preparation/publish! {} ::storage {:setup true})))
      (is (empty? @calls)))))


(deftest personal-editor-inherits-only-the-approved-input
  (let [row (assoc (first (:records (templates/parse "editor-config.test" nil nil))) :namespace-id (random-uuid))
        parent (first (:parent-ids row))
        input (random-uuid)
        descriptor {:id input}
        base {:id parent :parent-ids [(random-uuid)] :input-type-fn-id input}
        external {:fns [base]}
        installed {:fns {parent base input descriptor} :members {} :bindings {}
                   :browser-inputs {parent {:fingerprint (get (contract/fingerprints external) parent)}}}
        child (assoc row :input-type-fn-id input)
        stored (dissoc child :kind)
        graph {:fns [stored]}
        collect (fn [owner entity]
                  (browser-input/collect installed [owner] (constantly nil)
                                         (fn [_ _] [descriptor])
                                         (fn [kind _] (if (= kind entity) [{:id (random-uuid) :fn-id (:id row)}] []))))]
    (binding [source/*installed-inputs* installed]
      (is (= [child] (cohort/inherit-input [row] external)))
      (is (thrown? clojure.lang.ExceptionInfo (cohort/inherit-input [child] external)))
      (is (thrown? clojure.lang.ExceptionInfo (cohort/inherit-input [row] {:fns []})))
      (with-redefs [sp/create-entities (fn [_ entity data]
                                         (is (= [:fn [stored]] [entity data]))
                                         (is (= {(:id row) input} access/*package-input-types*))
                                         data)]
        (is (= [(:id row)] (:functions (preparation/create-records! {} [child])))))
      (with-redefs [authority/operations (constantly {})
                    inputs/authorized-call (fn [_ facts f]
                                             (is (= {:operation :editor-declarations :phase :write :children {(:id row) stored}} facts))
                                             (f))
                    sp/create-entities (fn [_ entity data]
                                         (is (= [:fn [stored]] [entity data]))
                                         (is (= {(:id row) input} access/*package-input-types*))
                                         data)]
        (is (= [(:id row)] (:functions (preparation/create-records! {} [child])))))
      (is (= [[] [] []] (collect stored nil)))
      (is (= graph (browser-input/check! installed graph)))
      (doseq [changed [(assoc stored :constraint [:fn]) (assoc stored :parent-ids [parent parent])
                       (assoc stored :input-type-fn-id (random-uuid)) (dissoc stored :input-type-fn-id)]]
        (is (thrown? clojure.lang.ExceptionInfo (collect changed nil)))
        (is (thrown? clojure.lang.ExceptionInfo (browser-input/check! installed {:fns [changed]}))))
      (doseq [entity [:fn-slot :input-binding]]
        (is (thrown? clojure.lang.ExceptionInfo (collect stored entity))))
      (is (thrown? clojure.lang.ExceptionInfo
            (browser-input/check! installed (assoc graph :bindings [{:id (random-uuid) :fn-id (:id row)}])))))))


(deftest creation-requires-installed-contracts-before-writing
  (let [row {:kind :fn :id (random-uuid)}]
    (binding [source/*installed-inputs* nil]
      (doseq [prepare [#(cohort/inherit-input [row] {})
                       #(preparation/create-records! nil [row])]]
        (is (= :type-source-mismatch
               (try (prepare) (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))))
    (binding [source/*installed-inputs* {}]
      (is (= :type-source-mismatch
             (try (cohort/create-declarations! nil {:binding [row]})
                  (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))))))


(deftest decorated-declarations-group-writes-and-scope-each-child
  (let [input (random-uuid)
        descriptor {:kind :fn :id input}
        children (vec (repeatedly 5 #(hash-map :kind :fn :id (random-uuid) :input-type-fn-id input)))
        slots (vec (repeatedly 7 #(hash-map :kind :slot :id (random-uuid))))
        events (atom [])
        storage {}
        create! (fn [this entity rows]
                  (let [{:keys [children operation]} (authority/current this)]
                    (is (= :editor-declarations operation))
                    (is (= (into {} (keep (fn [row] (when-let [t (:input-type-fn-id row)] [(:id row) t]))) rows)
                           access/*package-input-types*))
                    (is (= (filterv :input-type-fn-id rows) (vec (keep #(get children (:id %)) rows))))
                    (swap! events conj [entity (count rows)])
                    rows))]
    (binding [source/*installed-inputs* {} sp/*max-batch-size* 3]
      (with-redefs [authority/operations (constantly {}) browser-input/inherited? (constantly true) sp/create-entities create!]
        (cohort/create-declarations! storage {:fn (conj children descriptor) :slot slots})))
    (is (= [[:fn 1] [:fn 3] [:fn 2] [:slot 3] [:slot 3] [:slot 1]] @events))
    (is (nil? (authority/current storage)))))


(deftest borrowed-input-operations-have-exact-source-proofs
  (let [parent (ids/fn-id "core.logic" :const)
        input (random-uuid)
        field (random-uuid)
        owner (random-uuid)
        base {:id parent :input-type-fn-id input}
        child {:id owner :parent-ids [parent] :input-type-fn-id input :namespace-id (random-uuid) :lambda-params []}
        member {:id (random-uuid) :fn-id input :slot-id field}
        installed {:fns {parent base input {:id input}} :members {input [member]} :slots {field {:id field}}
                   :bindings {}}
        edge {:id (random-uuid) :fn-id owner :scope-path [] :target-path [field]}
        literal (assoc edge :expression-kind "value" :value-present true :value nil)
        reference (assoc edge :expression-kind "ref" :value-present false :ref-fn-id (random-uuid))
        capture (fn [inputs]
                  (let [[_ operations _ functions]
                        (browser-input/collect installed [child] (constantly nil)
                                               (fn [kind ids] (mapv (if (= kind :fn) (:fns installed) (:slots installed)) ids))
                                               (fn [kind ids]
                                                 (if (= kind :input-binding) inputs (mapcat (:members installed) ids))))]
                    {:fns functions :bindings operations}))]
    (doseq [row [literal reference]]
      (let [graph (capture [row])]
        (is (= field (get-in graph [:bindings 0 :slot-id])))
        (is (= graph (browser-input/check! installed graph)))
        (is (thrown? clojure.lang.ExceptionInfo
              (browser-input/check! installed (assoc-in graph [:bindings 0 :value] "changed"))))
        (is (thrown? clojure.lang.ExceptionInfo
              (browser-input/check! installed (assoc graph :fns [child]))))))
    (doseq [inputs [[literal (assoc reference :id (random-uuid))]
                    [(assoc literal :resolver-fn-id (random-uuid))]
                    [(assoc literal :scope-path [(random-uuid)])]
                    [(assoc reference :target-path [(random-uuid)])]
                    [(assoc literal :target-path [field (random-uuid)])]]]
      (is (thrown? clojure.lang.ExceptionInfo (capture inputs))))))
