(ns ^:serial graphden.editor.config-resolution-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.editor.component-config :as component-config]
    [graphden.editor.config-resolution :as resolution]
    [graphden.editor.entrypoints :as entries]
    [graphden.executor.browser-source :as source]
    [graphden.executor.source-contract :as contract]
    [graphden.graph.metadata :as metadata]
    [graphden.input.migration :as migration]
    [graphden.packages.owned :as owned]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]))


(deftest personal-action-metadata-checks-one-home-and-never-reads-role-bodies
  (let [home-id (random-uuid) own-id (random-uuid) denied-id (random-uuid) shared-id (random-uuid)
        walks (atom 0) checked (atom [])
        current {:home {:namespace-path "profile"}
                 :configuration {:fn-picker {:view own-id} :inspector {:view denied-id} :explorer {:view shared-id}}
                 :snapshot {:graph {:fns [{:id own-id :namespace-id home-id}
                                          {:id denied-id :namespace-id home-id}
                                          {:id shared-id :namespace-id (random-uuid)}]}}}]
    (with-redefs [metadata/namespace-row (fn [& _] (swap! walks inc) {:id home-id})
                  sp/read-entity (fn [& _] (throw (ex-info "Unexpected role read" {})))
                  sp/query-entities (fn [& _] (throw (ex-info "Unexpected role query" {})))
                  writer/assert-write-authorized! (fn [_ _ _ id]
                                                    (swap! checked conj id)
                                                    (when (= denied-id id)
                                                      (throw (ex-info "Denied" {:type :authz/forbidden}))))]
      (is (= (into {} (map (fn [component] [(name component) (= component :fn-picker)]))
                   (keys component-config/component-contracts))
             (resolution/owned-writable-components nil current)))
      (is (= 1 @walks))
      (is (= #{own-id denied-id} (set @checked)))
      (is (not (resolution/owned-writable-view? nil current :explorer)))
      (with-redefs [writer/assert-write-authorized! (fn [& _] (throw (ex-info "Storage failure" {:type :storage/failure})))]
        (is (= :storage/failure
               (try (resolution/owned-writable-view? nil current :fn-picker) nil
                    (catch clojure.lang.ExceptionInfo error (:type (ex-data error))))))))))


(deftest resolver-follows-declared-dependencies
  (let [module {:input-format 2 :namespace "example"
                :fns [{:name :choose :bind {:key [:value :fn-id] :coll [:ref :example/current]
                                            :default [:ref :example/shared]}}
                      {:name :current :bind {:name [:value "workspace"]}}
                      {:name :shared :bind {:value [:ref :example/default]}}]}
        result (entries/resolver module :choose)]
    (is (= "workspace" (:selection result)))
    (is (= 3 (count (:protected result))))
    (is (contains? (:protected result) (:resolver result)))
    (doseq [unsafe [(update module :fns conj (first (:fns module)))
                    (assoc-in module [:fns 0 :bind :coll] [:ref :other/current])
                    (assoc-in module [:fns 1 :bind :name] [:project [:request]])]]
      (is (thrown? clojure.lang.ExceptionInfo (entries/resolver unsafe :choose))))))


(deftest installed-root-requires-exact-generated-inputs
  (let [app (random-uuid)
        config (random-uuid)
        owners (:protected entries/root)
        functions (mapv (fn [id]
                          {:id id :namespace-id (:path entries/root) :parent-ids [(random-uuid)]
                           :input-type-fn-id (migration/derived-id :input-type id)}) owners)
        canonical {:fns functions
                   :input-bindings [{:id (random-uuid) :fn-id (:resolver entries/root)
                                     :scope-path [] :target-path [(random-uuid)]
                                     :expression-kind "value" :value "selected" :value-present true}]}
        proofs (update-vals (contract/fingerprints canonical) #(hash-map :resolver-fingerprint %))
        snapshot {:graph (update canonical :fns #(mapv (fn [row] (assoc row :namespace-id config)) %))
                  :namespaces [{:id app :name "app"} {:id config :name "ui-config" :parent-id app}]}]
    (with-redefs [owned/owned-fn-id? (partial contains? owners)]
      (binding [source/*installed-inputs* {:browser-inputs proofs}]
        (is (nil? (resolution/assert-protected-root-source! snapshot)))
        (doseq [bad [(assoc-in snapshot [:graph :input-bindings 0 :value] "different")
                     (assoc-in snapshot [:namespaces 1 :name] "other")
                     (update-in snapshot [:graph :fns] pop)
                     (assoc-in snapshot [:graph :fns 0 :input-type-fn-id] nil)
                     (assoc-in snapshot [:graph :fns 0 :input-type-fn-id] (random-uuid))
                     (assoc-in snapshot [:graph :fns 0 :input-type-fn-id] (:input-type-fn-id (second functions)))]]
          (is (thrown? clojure.lang.ExceptionInfo (resolution/assert-protected-root-source! bad)))))
      (doseq [installation [nil {:browser-inputs {}}]]
        (binding [source/*installed-inputs* installation]
          (is (thrown? clojure.lang.ExceptionInfo (resolution/assert-protected-root-source! snapshot))))))))
