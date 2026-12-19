(ns ^:integration ^:serial graphden.input.offline-route-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.composition.core :as composition]
    [graphden.executor.context :as context]
    [graphden.executor.interface :as executor]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.test-setup :as setup]
    [graphden.input.compile :as compiled]
    [graphden.input.migration :as migration]
    [graphden.input.offline :as offline]
    [graphden.input.read-view :as view]
    [graphden.input.source-package-fixtures :as fixtures]
    [graphden.input.stock-catalog :as stock-catalog]
    [graphden.input.stock-source :as stock-source]
    [graphden.packages.loader :as loader]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.structured-stock-capture :as capture]
    [graphden.storage.protocol.core :as sp]
    [graphden.system.init.exec]
    [graphden.tenancy.context :as tenancy]
    [graphden.types.core :as types]
    [graphden.versioning.storage.core :as vs]
    [integrant.core :as ig]))


(use-fixtures :once (setup/create-container-fixture))


(defn- calls-after-route-returns
  [run]
  (let [[path method-entries] (run)
        handler (get-in method-entries ["get" "handler"])]
    [path (set (keys method-entries)) (mapv (fn [request] @(future (handler request))) [nil false {:unrelated false}])]))


(deftest generated-owners-require-an-exact-public-source
  (let [[branch owner generated] (repeatedly 3 random-uuid)
        artifact {:source {:branch [{:id branch}] :fn [{:id owner}]}
                  :plan {:additions {:fn [{:id generated}]}}}
        admission {:branch-id branch :owner-ids #{owner} :include-generated-owners? true}
        owners #'stock-catalog/installation-owners]
    (is (= #{owner generated} (owners artifact admission)))
    (is (= #{owner} (owners artifact (dissoc admission :include-generated-owners?))))
    (doseq [changed [(update-in artifact [:source :branch] conj {:id (random-uuid)})
                     (assoc-in artifact [:source :fn 0 :org-id] (random-uuid))
                     (assoc-in artifact [:plan :additions :fn 0 :org-id] (random-uuid))
                     (assoc-in artifact [:plan :additions :fn 0 :id] owner)
                     (assoc-in artifact [:plan :additions :fn 0 :id] nil)]]
      (is (= :stock-installation-mismatch
             (try (owners changed admission)
                  (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))))


(deftest original-get-route-migrates-its-stored-handler
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})
            types/*type-aliases-override* (atom {:keyword-or-text [:union :keyword :text]})]
    (let [storage (setup/create-versioned-test-storage)]
      (try
        (let [forms (fixtures/route-declarations)
              natives (select-keys @fixtures/web-base-definitions [:assoc :list :const])
              packages {:base-fn-defs natives :fn-defs (filterv #(not (natives (:name %))) forms)}
              records (parse/parse-prepared-module (parse/prepare-module forms {} {}))
              _ (doseq [[name d] natives] (registry/record-rich-types! (ids/fn-id (:namespace d) name) name d))
              signatures (native/with-physical-abis (:by-id @registry/*rich-types-override*) records)
              implementations (update-vals natives :impl)
              trusted (update-vals signatures (fn [sig] {:signature sig :impl (implementations (:name sig))}))
              root (ids/fn-id "app.common.tests" :_t-get-route)
              method-map (ids/fn-id "app.common" :method-map)
              route (ids/fn-id "app.common" :route)
              bare-type (ids/primitive-fn-id :any)
              input-alias (ids/slot-id method-map :handler)
              member (ids/fn-slot-id method-map input-alias)
              new-ctx #(context/create-context {:storage storage :base-fns implementations})]
          (is (= "any" (get-in (sp/read-entities storage :fn [bare-type]) [bare-type :name])))
          (composition/write-records! storage records (loader/sync-namespaces! storage (set (map :namespace forms))))
          (let [before (calls-after-route-returns #(executor/execute-with-named-args (new-ctx) root {}))
                requests (atom [])
                handler (fn [request] (swap! requests conj request) request)
                legacy-args {:path "/open" :method "get" :handler handler}
                before-open (calls-after-route-returns #(executor/execute-with-named-args (new-ctx) route legacy-args))
                base (vs/unwrap storage)
                original (offline/snapshot base)]
            (is (= ["/t" #{"get"} [nil false {:unrelated false}]] before))
            (is (= ["/open" #{"get"} [nil false {:unrelated false}]] before-open))
            (is (= [nil false {:unrelated false}] @requests))
            (reset! requests [])
            (with-redefs [loader/load-packages (constantly packages)]
              (let [migrate #(offline/artifact % {:package-names ["core" "app-base"]})
                    artifact (migrate original)
                    plan (:plan artifact)
                    proof (get-in plan [:mapping :occupied-reference-aliases member])
                    usage (ids/binding-id method-map (ids/slot-id (ids/fn-id "core.collections" :assoc) :value))
                    inner (ids/slot-id (ids/fn-id "app.common" :assoc-handler) :handler)
                    [item] (filter #(= method-map (:ref-fn-id %)) (:binding-list-item original))
                    [history] (filter #(= (:id item) (:item-id %)) (:binding-list-item-version original))
                    changed (assoc history :id (random-uuid) :position 0 :change-revision (inc (:change-revision history)))
                    [projection] (filter #(and (= route (:fn-id %))
                                               (= [(:binding-id item) (:id item)] (:scope-path %))
                                               (= [(ids/slot-id method-map :method)] (:target-path %)))
                                         (get-in plan [:additions :input-binding]))]
                (is (= [[method-map [usage]] [inner]] (:reader-address proof)))
                (is (= [(ids/slot-id route :method)] (:projection-path projection)))
                (is (not-any? #(= input-alias (:slot-id %)) (get-in plan [:additions :fn-slot])))
                (is (not-any? #(= input-alias (:slot-id %)) (get-in plan [:additions :fn-slot-version])))
                (is (some #(= :list-item-structure-history-required (:code %))
                          (get-in (migrate (update original :binding-list-item-version conj changed)) [:plan :exceptions])))
                (let [write (assoc (first (:binding-version original)) :id (random-uuid) :slot-id input-alias)
                      altered (:plan (migrate (update original :binding-version conj write)))]
                  (is (nil? (get-in altered [:mapping :occupied-reference-aliases member])))
                  (is (some #(= [:rename-projection-required method-map] ((juxt :code :id) %)) (:exceptions altered))))
                (is (empty? (:exceptions plan)) (pr-str (:exceptions plan)))
                (when (empty? (:exceptions plan))
                  (let [branch (vs/current-branch-id storage)
                        owners (into #{} (map :id) (concat (:fn original) (get-in plan [:additions :fn])))
                        admission {:source-fingerprint (migration/fingerprint original)
                                   :package-names ["core" "app-base"] :branch-id branch :owner-ids owners}
                        fresh (assoc admission :include-generated-owners? true
                                     :owner-ids (into #{} (map :id) (:fn original)))
                        receipt (stock-catalog/installation-receipt (offline/decode (offline/encode artifact)) admission)
                        boot {:receipt (offline/decode (offline/encode receipt))
                              :expected-digest (stock-catalog/installation-digest receipt)
                              :package-names (:package-names admission)}
                        catalog (:catalog receipt)]
                    (is (= {:artifact artifact :receipt receipt}
                           (stock-catalog/prepare-installation original admission)))
                    (is (= {:artifact artifact :receipt receipt}
                           (stock-catalog/prepare-installation original fresh)))
                    (is (= :stock-installation-mismatch
                           (try (stock-catalog/prepare-installation original (update fresh :owner-ids disj root))
                                (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))))
                    (is (= :stock-installation-mismatch
                           (try (stock-catalog/prepare-installation original (assoc admission :source-fingerprint "changed"))
                                (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))))
                    (is (contains? (into #{} (map :id) (:fn catalog)) bare-type))
                    (is (= :stock-artifact-mismatch
                           (try (stock-catalog/from-checked-artifact (assoc artifact :target-fingerprint "changed") admission)
                                (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))))
                    (is (= :stock-main-branch-mismatch
                           (try (stock-catalog/from-checked-artifact artifact (assoc admission :branch-id (random-uuid)))
                                (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))))
                    (let [backup (java.io.File/createTempFile "route-rollback" ".edn.gz")]
                      (try
                        (is (= :restored (:status (#'capture/rehearse-storage! base (:package-names fresh) backup))))
                        (finally (.delete backup))))
                    (is (= {:artifact artifact :receipt receipt
                            :digest (:expected-digest boot) :status :applied}
                           (offline/install-stock! base original admission)))
                    (is (= {:status :already-applied} (offline/apply! base artifact)))
                    (is (= input-alias (:slot-id (sp/read-entity storage :fn-slot member))))
                    (let [reopened (vs/->VersionedStorage base branch)
                          config (assoc boot :storage reopened)
                          installed (ig/init-key :exec/stock-catalog config)
                          cold (assoc (new-ctx) :storage reopened :stock-source (stock-source/bind-catalog reopened installed))
                          frozen (stock-source/with-snapshot cold #(view/collect %1 root %2))
                          {:keys [invoke]} (compiled/compile-stored frozen root trusted)
                          open (view/collect storage route (tenancy/browser-source-policy storage))
                          run (:invoke (compiled/compile-stored open route trusted))
                          args {:path "/open" :method "get" :items {:item-1 {:value {:handler handler}}}}
                          result (run args cold)]
                      (is (= catalog installed))
                      (is (thrown? clojure.lang.ExceptionInfo
                            (ig/init-key :exec/stock-catalog (update-in config [:receipt :catalog :fn] pop))))
                      (is (thrown? clojure.lang.ExceptionInfo
                            (ig/init-key :exec/stock-catalog (assoc config :package-names ["core"]))))
                      (is (= before (calls-after-route-returns #(invoke {} cold))))
                      (is (empty? @requests))
                      (is (= before-open (calls-after-route-returns (constantly result))))
                      (is (= [nil false {:unrelated false}] @requests))
                      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"host callable contract"
                            (let [[_ method-entries] (run (assoc-in args [:items :item-1 :value :handler] {:value "map-IFn"}) cold)]
                              (get-in method-entries ["get" "handler"])))))))))))
        (finally (sp/close storage))))))


(deftest stock-slot-names-remain-text-in-every-read
  (let [storage (setup/create-versioned-test-storage)]
    (try
      (doseq [label ["text" "any"]]
        (let [id (random-uuid)]
          (sp/create-entity storage :slot {:id id :name label :type-fn-id (ids/primitive-fn-id :text)})
          (is (= label
                 (:name (sp/read-entity storage :slot id))
                 (get-in (sp/read-entities storage :slot [id]) [id :name])
                 (:name (first (sp/query-entities storage :slot {:id id})))))))
      (finally (sp/close storage)))))
