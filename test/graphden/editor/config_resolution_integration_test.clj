(ns ^:integration ^:serial graphden.editor.config-resolution-integration-test
  (:require
    [cheshire.core :as json]
    [clojure.edn :as edn]
    [clojure.string :as str]
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.crud.type-check :as type-check]
    [graphden.crud.types-api :as types-api]
    [graphden.editor.component-config :as config]
    [graphden.editor.component-creation :as creation]
    [graphden.editor.config-activation :as activation]
    [graphden.editor.config-preparation :as preparation]
    [graphden.editor.config-receipts :as receipts]
    [graphden.editor.config-resolution :as resolution]
    [graphden.editor.config-undo :as undo]
    [graphden.editor.preference-write :as preferences]
    [graphden.executor.browser-snapshot :as snapshot]
    [graphden.executor.browser-source :as source]
    [graphden.executor.context :as context]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.source-contract :as source-contract]
    [graphden.executor.test-setup :as setup]
    [graphden.graph.metadata :as metadata]
    [graphden.input.access :as access]
    [graphden.input.rows :as rows]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.postgres.crud :as pg-crud]
    [graphden.storage.postgres.util :as pg]
    [graphden.storage.protocol.core :as sp]
    [graphden.system.branch-router.epoch :as epoch]
    [graphden.system.branch-router.recheck :as recheck]
    [graphden.tenancy.context :as tenancy]
    [graphden.test-infra.editor-inputs :as editor-inputs]
    [graphden.test-infra.golden-app :as ga]
    [graphden.types.check :as check]
    [graphden.types.check.literals :as literals]
    [graphden.types.check.provenance :as provenance]
    [graphden.types.core :as types]
    [graphden.util.ns-path :as ns-path]
    [graphden.versioning.storage.core :as versioned]
    [next.jdbc :as jdbc]))


(def ^:private default-component-roles
  #{:account-menu :account-methods :account-security :publish-form :org-switcher :authoring :fn-picker :recents :inspector :explorer :tutorial-catalog
    :execution-status :execution-path :feedback :keymap :appearance :canvas :canvas-values
    :canvas-inheritance :canvas-metadata :canvas-type-structure :canvas-bindings})


(defn- inherited-child!
  [storage namespace-row label parent]
  (let [id (random-uuid)
        input (:input-type-fn-id (sp/read-entity storage :fn parent))]
    (binding [access/*package-input-types* {id input}]
      (sp/create-entity storage :fn {:id id :name (name label) :namespace-id (:id namespace-row)
                                     :parent-ids [parent] :input-type-fn-id input}))))


(defn- create-picker!
  [ctx]
  (let [preview (creation/preview ctx {:owner (tenancy/current-user-id)
                                       :namespace-id nil :component "fn-picker"})
        result (creation/apply! ctx (:request preview))]
    (is (:committed result))
    (epoch/seed-watermark! (:storage ctx))
    (:manifest preview)))


(defn- activation-receipt
  [receipt]
  (cond-> {:current-id (:id receipt)
           :expected-configuration-revision (:configuration-revision receipt)
           :cohort-revision (:cohort-revision receipt)
           :previous (:previous receipt)
           :functions (:function-receipts receipt)}
    (:root receipt)
    (assoc :root {:current-id (get-in receipt [:root :id])
                  :cohort-revision (get-in receipt [:root :cohort-revision])
                  :restore-revision (get-in receipt [:root :restore-revision])
                  :previous (get-in receipt [:root :previous])
                  :functions (get-in receipt [:root :function-receipts])})))


(defn- activation-created-ids
  [receipt]
  (set (concat (:functions receipt) (get-in receipt [:root :functions]))))


(deftest explorer-optional-diff-preserves-a-stored-pinned-personal-child
  (let [storage (:storage ga/*bootstrap*)
        path (str "pinned-explorer-" (random-uuid))
        old-shape (->> (edn/read-string
                         (slurp "test/graphden/lint/explorer_toolbar_pre_dry.edn"))
                       :fns
                       (some #(when (= :_explorer-toolbar-inputs (:name %)) (:type %))))
        current-definitions (:fns (edn/read-string
                                    (slurp "resources/packages/app/ui-explorer/fns.edn")))
        current-shape (some #(when (= :_explorer-toolbar-inputs (:name %)) (:type %))
                            current-definitions)
        default-definition (some #(when (= :_explorer-diff-default (:name %)) %)
                                 current-definitions)
        definition {:name :view :namespace path
                    :parent :app.ui-explorer/_explorer-input-surface
                    :configure {[:inputs] {:type :app.ui-explorer/_explorer-toolbar-inputs}}}
        id (ids/fn-id path :view)]
    (is (= old-shape current-shape)
        "The shipped toolbar record keeps the old pinned personal contract")
    (setup/sync-and-invalidate! (:ctx ga/*bootstrap*) storage [definition])
    (let [stored (first (map rows/normalize (sp/query-entities storage :input-binding {:fn-id id})))]
      (is (= (ids/fn-id "app.ui-explorer" :_explorer-toolbar-inputs) (:type-override-fn-id stored)))
      (is (= "inputs" (:name (sp/read-entity storage :slot (first (:target-path stored))))))
      (is (some? (registry/rich-type-of :app.ui-explorer/_explorer-input-surface)))
      (is (true? (type-check/record-input-signature! (:ctx ga/*bootstrap*) id nil))
          "The stored old child still passes strict type checking"))
    (is (some? (registry/rich-type-of :app.ui-explorer/_explorer-diff-read)))
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"(?i)type-check failed"
          (check/check-fn-def! {:name :invalid-diff-default
                                :parent :app.ui-explorer/_explorer-diff-read
                                :args {:diff {:value "not a diff record"}}}))
        "The optional slot rejects a value outside nullable Diff")
    (let [value {:kind nil :title "" :summary nil :branch "" :counts {}}
          inferred (literals/classify-literal value)
          declared (types/resolve-alias :_explorer-diff-input)]
      (is (= {:kind :null :title :text :summary :null
              :branch :text :counts :empty-map}
             inferred))
      (is (= :_explorer-diff-input (:return-type default-definition)))
      (is (true? (:return-type-wide? default-definition)))
      (is (not= inferred declared)
          "The empty default has a narrower literal type")
      (is (types/subtype? inferred declared)
          "The explicit wide return is only the declared Diff record"))))


(deftest inspector-optional-compare-preserves-a-stored-pinned-personal-child
  (let [storage (:storage ga/*bootstrap*)
        path (str "pinned-inspector-" (random-uuid))
        old-inputs {:selected :bool :name :text :namespace :text :description :text
                    :parents [:list :text] :has-return :bool :narrow :bool :surface :text
                    :usages :_inspector-usages-payload}
        definitions (:fns (edn/read-string
                            (slurp "resources/packages/app/ui-inspector/fns.edn")))
        current-inputs (some #(when (= :_inspector-inputs (:name %)) (:type %)) definitions)
        definition {:name :surface :namespace path
                    :parent :app.ui-inspector/_inspector-surface
                    :configure {[:inputs] {:type :app.ui-inspector/_inspector-inputs}}}
        id (ids/fn-id path :surface)]
    (is (= old-inputs current-inputs)
        "The installed Inspector record is unchanged for explicitly pinned children")
    (setup/sync-and-invalidate! (:ctx ga/*bootstrap*) storage [definition])
    (let [stored (first (map rows/normalize (sp/query-entities storage :input-binding {:fn-id id})))]
      (is (= (ids/fn-id "app.ui-inspector" :_inspector-inputs) (:type-override-fn-id stored)))
      (is (= "inputs" (:name (sp/read-entity storage :slot (first (:target-path stored))))))
      (is (true? (type-check/record-input-signature! (:ctx ga/*bootstrap*) id nil))))
    (is (some? (registry/rich-type-of :app.ui-inspector/_inspector-diff-read)))
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"(?i)type-check failed"
          (check/check-fn-def! {:name :invalid-inspector-diff
                                :parent :app.ui-inspector/_inspector-diff-read
                                :args {:diff {:value "not a diff record"}}}))
        "The optional slot rejects a value outside nullable Inspector Diff")
    (let [view-id (ids/fn-id "app.ui-inspector" :inspector-view)
          authorized (tenancy/browser-source-policy storage)
          graph (binding [source/*installed-inputs* (source/installed-catalog (:ctx ga/*bootstrap*))]
                  (source/collect-manifest storage view-id authorized))
          namespaces (source/collect-namespaces storage graph)
          policy (snapshot/capture-policy @(registry/active-rich-types-atom))
          plan (binding [source/*installed-inputs* (source/installed-catalog (:ctx ga/*bootstrap*))]
                 (snapshot/export-snapshot {:graph graph :namespaces namespaces}
                                           {} {:view view-id} policy))
          inputs (get-in plan [:inputs (get-in plan [:entries "view"])])]
      (is (= ["diff" "inputs" "state"] (:accepted inputs))
          "Installed PostgreSQL source exports the compare projection")
      (is (= ["inputs" "state"] (:required inputs))))))


(use-fixtures :once (ga/fixture (ns-name *ns*)) editor-inputs/fixture)


(use-fixtures :each
  (fn [test-fn]
    ;; Tests in this namespace share one golden DB. The selected manifest
    ;; proof creates a components preference that must not select a source
    ;; in another test's fresh-home scenario.
    (let [storage (:storage ga/*bootstrap*)
          clear! #(doseq [row (sp/query-entities storage :ui-pref
                                                 {:owner-id (tenancy/current-user-id) :key "components"})]
                    (sp/delete-entity storage :ui-pref (:id row)))]
      (clear!)
      (try (test-fn) (finally (clear!))))))


(deftest first-use-http-setup-preview-apply-reconcile-and-undo-keep-no-baseline-editor
  (let [ctx (:ctx ga/*bootstrap*) storage (:storage ctx)
        home-name (str "first-use-profile-" (random-uuid))
        home-id (:id (sp/create-entity storage :ns {:name home-name}))
        submit (fn [operation body]
                 ;; Direct graph handlers omit the real router's epoch healing.
                 (epoch/seed-watermark! storage)
                 (let [response (ga/exec-handler
                                  (keyword (str "_editor-configuration-" operation "-handler"))
                                  {:request-method :post :uri (str "/api/ui/configuration/" operation)
                                   :headers {"content-type" "application/json"}
                                   :body (json/generate-string body)})]
                   {:status (:status response) :body (json/parse-string (:body response) true)}))]
    (binding [tenancy/*seams-override* (atom (tenancy/seams-isolation-seed))]
      ;; Configured tenancy homes are provisioned by account lifecycle. This
      ;; fresh authority has no editor root even when other randomly ordered
      ;; tests have created one in the shared golden DB.
      (tenancy/install-personal-namespace-fn!
        (constantly {:namespace-path home-name :source :fixture :isolated? false}))
      (is (empty? (sp/query-entities storage :fn {:namespace-id home-id})))
      (let [setup (submit "prepare" {:home true})
            initial (submit "plan" {:component "fn-picker"})
            preview (submit "preview" {:operation "personalize"
                                       :command {:component "fn-picker"
                                                 :expected-preference (get-in initial [:body :configuration-preference])
                                                 :expected-configuration-revision (get-in initial [:body :configuration-revision])}})
            original (get-in preview [:body :receipt])]
        (is (= 200 (:status setup) (:status initial) (:status preview)))
        (is (= (str home-id) (get-in setup [:body :home :id])))
        (is (true? (get-in setup [:body :setup])))
        (is (empty? (sp/query-entities storage :fn {:namespace-id home-id})))
        (is (nil? (:previous original)))
        (is (= (get-in initial [:body :configuration-revision]) (:restore-revision original)))
        (let [applied (submit "apply" (get-in preview [:body :request]))
              receipt (activation-receipt original)
              confirmed (submit "reconcile" receipt)
              undone (submit "undo" receipt)]
          (is (= 200 (:status applied) (:status confirmed) (:status undone)))
          (is (true? (get-in applied [:body :committed])))
          (is (true? (get-in confirmed [:body :confirmed])))
          (is (= (activation-created-ids original) (set (get-in undone [:body :deleted]))))
          (is (empty? (sp/query-entities storage :fn {:namespace-id home-id})))
          (is (some? (sp/read-entity storage :ns home-id)))
          (let [confirmation {:receipt receipt :scope (get-in preview [:body :request :scope])
                              :restore-revision (:restore-revision original)}
                outcome (submit "reconcile-undo" confirmation)]
            (is (= 200 (:status outcome)))
            (is (true? (get-in outcome [:body :undone])))
            (is (= (str resolution/defaults-id) (get-in outcome [:body :id])))
            (is (= 409 (:status (submit "reconcile-undo"
                                        (assoc confirmation :restore-revision (str/join (repeat 64 "a"))))))))
          (is (= (str resolution/defaults-id) (get-in (submit "plan" {:component "fn-picker"}) [:body :selection-id]))))))))


(defn- current-configuration
  [storage]
  (let [policy (snapshot/capture-policy @(registry/active-rich-types-atom))]
    (source/with-context-snapshot (:ctx ga/*bootstrap*) storage #(resolution/capture %1 %2 policy))))


(deftest reviewed-cleanup-keeps-original-receipts-and-rejects-edits-after-consent
  (let [ctx (:ctx ga/*bootstrap*) storage (:storage ctx)
        home-name (str "review-profile-" (random-uuid))
        home (sp/create-entity storage :ns {:name home-name})]
    (binding [tenancy/*seams-override* (atom (tenancy/seams-isolation-seed))]
      (tenancy/install-personal-namespace-fn!
        (constantly {:namespace-path home-name :source :fixture :isolated? false}))
      (epoch/seed-watermark! storage)
      (let [before (current-configuration storage)
            result (activation/personalize! ctx {:component "fn-picker" :expected-preference {:present false :value nil}
                                                 :expected-configuration-revision (:revision before)})
            original (activation-receipt result)
            input {:receipt original :scope (activation/request-scope (:scope before))
                   :restore-revision (:restore-revision result)}
            role-id (:entry-id result)]
        (sp/update-entity storage :fn role-id {:description "Intentional lesson edit"})
        (epoch/seed-watermark! storage)
        (is (= :stale-configuration
               (try (undo/undo! ctx original) nil
                    (catch clojure.lang.ExceptionInfo error (:reason (ex-data error))))))
        (epoch/seed-watermark! storage)
        (let [rows (sp/read-entities storage :fn (:functions result))
              review (receipts/cleanup-preview! ctx input)]
          (is (= rows (sp/read-entities storage :fn (:functions result))))
          (is (= original (:receipt input)))
          (is (= (activation-created-ids result) (set (map :id (:delete review)))))
          (is (not= (:cohort-revision original) (get-in review [:request :cohort-revision])))
          (is (= resolution/defaults-id (get-in review [:restore :id])))
          (let [parent (ids/fn-id "core.logic" :const)
                external (inherited-child! storage home :kept-caller parent)
                external-binding (setup/bind-ref! storage (:id external) (ids/slot-id parent :value) role-id)]
            (epoch/seed-watermark! storage)
            (is (= :graph-write/functions-in-use
                   (try (receipts/cleanup-preview! ctx input) nil
                        (catch clojure.lang.ExceptionInfo error (:type (ex-data error))))))
            (is (= rows (sp/read-entities storage :fn (:functions result))))
            (binding [access/*offline?* true]
              (sp/delete-entity storage :input-binding (:id external-binding)))
            (sp/delete-entity storage :fn (:id external)))
          (sp/update-entity storage :fn role-id {:description "Edited after visible review"})
          (epoch/seed-watermark! storage)
          (is (= :stale-configuration
                 (try (undo/undo! ctx (:request review)) nil
                      (catch clojure.lang.ExceptionInfo error (:reason (ex-data error))))))
          (is (= (set (:functions result)) (set (keys (sp/read-entities storage :fn (:functions result))))))
          (epoch/seed-watermark! storage)
          (let [review (receipts/cleanup-preview! ctx input)
                outcome (undo/undo! ctx (:request review))]
            (is (= (activation-created-ids result) (set (:deleted outcome))))
            (epoch/seed-watermark! storage)
            (is (:undone (receipts/reconcile-undo! ctx (assoc input :receipt (:request review)
                                                              :restore-revision (:restore-revision review)))))
            (is (some? (sp/read-entity storage :ns (:id home))))))))))


(deftest preview-stages-original-receipts-without-writing-and-apply-verifies-them
  (let [ctx (:ctx ga/*bootstrap*) storage (:storage ctx)
        home-name (str "preview-profile-" (random-uuid))
        home (sp/create-entity storage :ns {:name home-name})]
    (binding [tenancy/*seams-override* (atom (tenancy/seams-isolation-seed))]
      (tenancy/install-personal-namespace-fn!
        (constantly {:namespace-path home-name :source :fixture :isolated? false}))
      (epoch/seed-watermark! storage)
      (preparation/prepare! ctx {:create true})
      (epoch/seed-watermark! storage)
      (let [before (current-configuration storage)
            original (sp/query-entities storage :fn {:namespace-id (:id home)})
            preview (activation/preview!
                      ctx {:operation "personalize"
                           :command {:component "fn-picker" :expected-preference {:present false :value nil}
                                     :expected-configuration-revision (:revision before)}})
            request (:request preview)
            receipt (:receipt preview)]
        (is (= original (sp/query-entities storage :fn {:namespace-id (:id home)})))
        (is (= "editor" (:name (sp/read-entity storage :fn (:id before)))))
        (is (= 6 (count (:functions receipt))))
        (is (activation/revision? (:cohort-revision receipt)))
        (is (activation/revision? (:configuration-revision receipt)))
        (is (= :stale-configuration
               (try (activation/apply-proposal! ctx (assoc-in request [:scope :branch-id] (str (random-uuid)))) nil
                    (catch clojure.lang.ExceptionInfo error (:reason (ex-data error))))))
        (is (= original (sp/query-entities storage :fn {:namespace-id (:id home)})))
        (let [applied (activation/apply-proposal! ctx request)
              wire (json/parse-string (json/generate-string applied) true)]
          (is (true? (:committed applied)))
          (is (empty? (:publication-warnings applied)))
          (is (= receipt (dissoc wire :committed :changed-functions :publication-warnings)))
          ;; Direct fixture calls bypass the next request's router refresh.
          (epoch/seed-watermark! storage)
          (is (= :stale-configuration
                 (try (activation/apply-proposal! ctx request) nil
                      (catch clojure.lang.ExceptionInfo error (:reason (ex-data error))))))
          (epoch/seed-watermark! storage)
          (let [original-receipt (activation-receipt receipt)
                rows-before (sp/read-entities storage :fn (:functions applied))
                confirmed (receipts/reconcile! ctx original-receipt)
                role-id (:entry-id applied)
                original-description (:description (get rows-before role-id))]
            (is (true? (:confirmed confirmed)))
            (is (= (:cohort-revision receipt) (:cohort-revision confirmed)))
            (is (= rows-before (sp/read-entities storage :fn (:functions applied))))
            ;; An uncertain original receipt must never adopt later edits.
            (sp/update-entity storage :fn role-id {:description "Authored after APPLY"})
            (epoch/seed-watermark! storage)
            (is (= :stale-configuration
                   (try (receipts/reconcile! ctx original-receipt) nil
                        (catch clojure.lang.ExceptionInfo error (:reason (ex-data error))))))
            (is (= "Authored after APPLY" (:description (sp/read-entity storage :fn role-id))))
            (sp/update-entity storage :fn role-id {:description original-description})
            (epoch/seed-watermark! storage)
            (let [undone (undo/undo! ctx original-receipt)]
              (is (= (activation-created-ids applied) (set (:deleted undone))))
              (is (= (:id before) (:id (current-configuration storage))))))
          (epoch/seed-watermark! storage)
          (is (= :identity-collision
                 (try (activation/apply-proposal! ctx request) nil
                      (catch clojure.lang.ExceptionInfo error (:reason (ex-data error))))))
          (is (nil? (sp/read-entity storage :fn (:id applied)))))))))


(deftest shared-custom-view-is-inherited-into-the-current-personal-home
  (let [ctx (:ctx ga/*bootstrap*) storage (:storage ctx)
        first-name (str "shared-profile-" (random-uuid))
        second-name (str "consumer-profile-" (random-uuid))
        first-home (sp/create-entity storage :ns {:name first-name})
        second-home (sp/create-entity storage :ns {:name second-name})
        install-home! (fn [path]
                        (tenancy/install-personal-namespace-fn!
                          (constantly {:namespace-path path :source :fixture :isolated? false})))]
    (binding [tenancy/*seams-override* (atom (tenancy/seams-isolation-seed))]
      (install-home! first-name)
      (epoch/seed-watermark! storage)
      (preparation/prepare! ctx {:create true})
      (epoch/seed-watermark! storage)
      (let [first-current (current-configuration storage)
            shared (activation/personalize! ctx {:component "fn-picker" :expected-preference {:present false :value nil}
                                                 :expected-configuration-revision (:revision first-current)})]
        (is (= (:id first-home) (:namespace-id (sp/read-entity storage :fn (:entry-id shared)))))
        (install-home! second-name)
        (epoch/seed-watermark! storage)
        (preparation/prepare! ctx {:create true})
        (epoch/seed-watermark! storage)
        (activation/activate! ctx {:selection-id (:id shared) :expected-preference {:present false :value nil}
                                   :expected-configuration-revision (:revision (current-configuration storage))})
        (epoch/seed-watermark! storage)
        (let [before (current-configuration storage)
              personalized (activation/personalize! ctx {:component "fn-picker" :expected-preference {:present false :value nil}
                                                         :expected-configuration-revision (:revision before)})
              child (sp/read-entity storage :fn (:entry-id personalized))]
          (is (not (resolution/owned-writable-view? storage before :fn-picker)))
          (is (true? (:created personalized)))
          (is (= 6 (count (:functions personalized))))
          (is (= (:id second-home) (:namespace-id child)))
          (is (= [(:entry-id shared)] (:parent-ids child)))
          (is (empty? (sp/query-entities storage :input-binding {:fn-id (:id child)})))
          (is (some? (sp/read-entity storage :fn (:entry-id shared)))))))))


(deftest reserved-cohort-identities-cannot-be-recreated-after-tombstones
  (let [ctx (:ctx ga/*bootstrap*) storage (:storage ctx)
        home (sp/create-entity storage :ns {:name (str "reserved-profile-" (random-uuid))})
        nonce (random-uuid)
        policy (snapshot/capture-policy @(registry/active-rich-types-atom))
        authorize! (tenancy/browser-source-policy storage)]
    (binding [source/*installed-inputs* (source/installed-catalog ctx)]
      (writer/with-write [storage :graph]
                         (let [first-plan (preparation/prepared-records storage home {} authorize! policy nonce)
                               second-plan (preparation/prepared-records storage home {} authorize! policy nonce)]
                           (is (= (:records first-plan) (:records second-plan)))
                           (is (= (:id first-plan) (:id second-plan)))
                           (is (= [(:id first-plan)] (:functions (preparation/create-records! storage (:records first-plan)))))
                           (binding [versioned/*tombstone-delete?* true]
                             (sp/delete-entity storage :fn (:id first-plan)))
                           (is (nil? (sp/read-entity storage :fn (:id first-plan))))
                           (is (some? (sp/read-entity (versioned/unwrap storage) :fn (:id first-plan))))
                           (is (= :identity-collision
                                  (try (preparation/prepared-records storage home {} authorize! policy nonce) nil
                                       (catch clojure.lang.ExceptionInfo error (:reason (ex-data error))))))
                           (is (nil? (sp/read-entity storage :fn (:id first-plan)))))))))


(deftest inherited-personalization-retains-other-groups-and-protects-new-role-body-edits
  (let [ctx (:ctx ga/*bootstrap*) storage (:storage ctx)
        home-name (str "profile-" (random-uuid))
        home (sp/create-entity storage :ns {:name home-name})]
    (binding [tenancy/*seams-override* (atom (tenancy/seams-isolation-seed))]
      (tenancy/install-personal-namespace-fn!
        (constantly {:namespace-path home-name :source :fixture :isolated? false}))
      (epoch/seed-watermark! storage)
      (preparation/prepare! ctx {:create true})
      (epoch/seed-watermark! storage)
      (let [before (current-configuration storage)
            picker (activation/personalize! ctx {:component "fn-picker" :expected-preference {:present false :value nil}
                                                 :expected-configuration-revision (:revision before)})]
        (is (= 6 (count (:functions picker))))
        (is (= [(get-in before [:configuration :fn-picker :view])]
               (:parent-ids (sp/read-entity storage :fn (:entry-id picker)))))
        (is (empty? (sp/query-entities storage :input-binding {:fn-id (:entry-id picker)})))
        (epoch/seed-watermark! storage)
        (let [current (current-configuration storage)]
          (is (= (:configuration-revision picker) (:revision current)))
          (is (= (:entry-id picker) (get-in current [:configuration :fn-picker :view])))
          (is (= (dissoc (:configuration before) :fn-picker) (dissoc (:configuration current) :fn-picker)))
          (let [again (activation/personalize! ctx {:component "fn-picker" :expected-preference {:present false :value nil}
                                                    :expected-configuration-revision (:revision current)})]
            (is (false? (:created again)))
            (is (= (:entry-id picker) (:entry-id again)))
            (is (empty? (:functions again))))
          (let [recents (activation/personalize! ctx {:component "recents" :expected-preference {:present false :value nil}
                                                      :expected-configuration-revision (:revision current)})]
            (is (= 12 (count (:functions recents))))
            (epoch/seed-watermark! storage)
            (let [current (current-configuration storage)
                  receipts (:function-receipts recents)
                  undo-input {:current-id (:id recents) :expected-configuration-revision (:configuration-revision recents)
                              :cohort-revision (:cohort-revision recents) :previous (:previous recents) :functions receipts}]
              (is (= (:entry-id picker) (get-in current [:configuration :fn-picker :view])))
              (is (= (:configuration-revision recents) (:revision current)))
              ;; Change the stored role reference without changing any of the
              ;; identities in the receipt. An inherited value is already sealed.
              (let [entry (:entry-id recents)
                    edges (map rows/normalize (sp/query-entities storage :input-binding {:fn-id (:functions recents)}))
                    matches (filter #(= entry (:ref-fn-id %)) edges)
                    prior (get-in before [:configuration :recents :view])]
                (is (uuid? prior))
                (is (not= prior entry))
                (is (= 1 (count matches)))
                (binding [access/*offline?* true]
                  (sp/update-entity storage :input-binding (:id (first matches)) {:ref-fn-id prior}))
                (recheck/record-imported-fn-types! ctx (versioned/current-branch-id storage) [(:fn-id (first matches))]))
              (epoch/seed-watermark! storage)
              (is (= :stale-configuration
                     (try (undo/undo! ctx undo-input) nil
                          (catch clojure.lang.ExceptionInfo error (:reason (ex-data error))))))
              (is (= (set (:functions recents)) (set (keys (sp/read-entities storage :fn (:functions recents))))))
              (is (= (:id home) (:namespace-id (sp/read-entity storage :fn (:id recents))))))))))))


(deftest activation-replaces-versioned-name-without-changing-other-branch-identity
  (let [ctx (:ctx ga/*bootstrap*)
        storage (:storage ctx)
        home-name (str "profile-" (random-uuid))
        home (sp/create-entity storage :ns {:name home-name})]
    (binding [tenancy/*seams-override* (atom (tenancy/seams-isolation-seed))]
      (tenancy/install-personal-namespace-fn!
        (constantly {:namespace-path home-name :source :fixture :isolated? false}))
      (epoch/seed-watermark! storage)
      (let [initial (preparation/prepare! ctx {:create true})
            original (sp/read-entity storage :fn (:id initial))
            selected-id (parse-uuid (get-in (create-picker! ctx) [:roots :configuration-id]))
            branch (versioned/create-branch! storage (str "personal-" (random-uuid)))
            child (versioned/switch-branch storage (:id branch))
            child-ctx (assoc (context/create-context {:storage child}) :stock-application-source (source/installed-catalog ctx))
            policy (snapshot/capture-policy @(registry/active-rich-types-atom))
            current (source/with-context-snapshot (:ctx ga/*bootstrap*) child #(resolution/capture %1 %2 policy))
            input {:selection-id selected-id :expected-preference {:present false :value nil}
                   :expected-configuration-revision (:revision current)}]
        (epoch/seed-watermark! child)
        (let [visible-ids #(into #{} (map :id) (sp/query-entities child :fn {}))
              before (visible-ids)
              result (activation/activate! child-ctx input)
              created (into #{} (remove before) (visible-ids))
              old-active (sp/read-entity child :fn (:id initial))
              old-other (sp/read-entity storage :fn (:id initial))
              new-active (sp/read-entity child :fn (:id result))]
          (is (:created result))
          (is (not= (:id initial) (:id result)))
          (is (= "editor" (:name new-active)))
          (is (= "editor" (:name old-other)))
          (is (= (:name old-active) (get-in result [:previous :name])))
          (is (= (:parent-ids original) (:parent-ids old-active) (:parent-ids old-other)))
          (is (nil? (sp/read-entity storage :fn (:id result))))
          (is (not-any? #{(:id initial)} (:functions result)))
          (epoch/seed-watermark! child)
          (let [before (sp/query-entities child :fn {:namespace-id (:id home)})]
            (is (= :stale-configuration
                   (try (activation/activate! child-ctx input) nil
                        (catch clojure.lang.ExceptionInfo error (:reason (ex-data error))))))
            (is (= before (sp/query-entities child :fn {:namespace-id (:id home)}))))
          (let [policy (snapshot/capture-policy @(registry/active-rich-types-atom))
                current (source/with-context-snapshot (:ctx ga/*bootstrap*) child #(resolution/capture %1 %2 policy))
                undo-input (activation-receipt result)
                original-create pg-crud/create-entity
                deletes (atom []) denied-renames (atom 0)]
            (is (= (:revision current) (:configuration-revision result)))
            (let [another-branch (versioned/create-branch! child (str "inherited-" (random-uuid)))
                  another (versioned/switch-branch child (:id another-branch))
                  another-ctx (assoc (context/create-context {:storage another}) :stock-application-source (source/installed-catalog ctx))]
              (epoch/seed-watermark! another)
              (is (= :stale-configuration
                     (try (undo/undo! another-ctx undo-input) nil
                          (catch clojure.lang.ExceptionInfo error (:reason (ex-data error))))))
              (is (some? (sp/read-entity another :fn (:id result)))))
            (sp/update-entity child :fn (:id result) {:description "An edit after activation"})
            (epoch/seed-watermark! child)
            (is (= :stale-configuration
                   (try (undo/undo! child-ctx undo-input) nil
                        (catch clojure.lang.ExceptionInfo error (:reason (ex-data error))))))
            (is (= "An edit after activation" (:description (sp/read-entity child :fn (:id result)))))
            (sp/update-entity child :fn (:id result) {:description (:description new-active)})
            (epoch/seed-watermark! child)
            (binding [pg-crud/*create-entities-override*
                      (fn [ds entity rows fields]
                        (let [written (binding [pg-crud/*create-entities-override* nil]
                                        (pg-crud/create-entities ds entity rows fields))]
                          (when (= :fn-version entity)
                            (swap! deletes into (comp (filter :deleted-at) (map :fn-id)) written))
                          written))
                      pg-crud/*create-entity-override*
                      (fn [ds entity data fields]
                        (when (and (= :fn-version entity) (:deleted-at data)) (swap! deletes conj (:fn-id data)))
                        (when (and (= :fn-version entity) (= (:id initial) (:fn-id data)) (= "editor" (:name data)))
                          (swap! denied-renames inc)
                          (throw (ex-info "Injected rename refusal" {:type :authz/forbidden})))
                        (binding [pg-crud/*create-entity-override* nil]
                          (original-create ds entity data fields)))]
              (is (= :authz/forbidden
                     (try (undo/undo! child-ctx undo-input) nil
                          (catch clojure.lang.ExceptionInfo error (:type (ex-data error)))))))
            (is (= created (set @deletes)) "Undo covers the complete graph, including input types and list constructors")
            (is (= (count created) (count @deletes)))
            (is (= 1 @denied-renames))
            (is (= (:name old-active) (:name (sp/read-entity child :fn (:id initial)))))
            (is (= (set (:functions result)) (set (keys (sp/read-entities child :fn (:functions result))))))
            ;; PostgreSQL's graph sequence also advances on rolled-back writes.
            ;; A direct helper cannot skip the real router's policy healing.
            (is (= :policy-refresh-required
                   (try (undo/undo! child-ctx undo-input) nil
                        (catch clojure.lang.ExceptionInfo error (:reason (ex-data error))))))
            (epoch/seed-watermark! child)
            (let [restored (undo/undo! child-ctx undo-input)]
              (is (= (:id initial) (:id restored)))
              (is (= (activation-created-ids result) (set (:deleted restored))))
              (is (= before (visible-ids)))
              (is (= "editor" (:name (sp/read-entity child :fn (:id initial)))))
              (is (= (:parent-ids original) (:parent-ids (sp/read-entity child :fn (:id initial)))))
              (is (nil? (sp/read-entity child :fn (:id result))))
              (is (= "editor" (:name (sp/read-entity storage :fn (:id initial))))))))))))


(defn- changed-paths
  [before after]
  (letfn [(walk
            [path before after]
            (cond
              (= before after) []
              (and (map? before) (map? after))
              (mapcat #(walk (conj path %) (get before %) (get after %))
                      (set (concat (keys before) (keys after))))
              :else [path]))]
    (vec (walk [] before after))))


(defn- validate-with-safe-provenance-diagnostic!
  [storage captured id policy]
  (let [matches? provenance/matches?
        check! check/check-fn-def!
        mismatch (atom nil)]
    (try
      (with-redefs [check/check-fn-def!
                    (fn [definition]
                      (try (check! definition)
                           (catch clojure.lang.ExceptionInfo error
                             (println "Safe fresh checker diagnostic"
                                      (select-keys (ex-data error) [:type :expected :actual :declared :computed]))
                             (throw error))))
                    provenance/matches?
                    (fn [signature definition]
                      (let [result (matches? signature definition)]
                        (when-not result (reset! mismatch definition))
                        result))]
        (snapshot/validate-source! captured id policy))
      (catch clojure.lang.ExceptionInfo error
        (let [id (:fn-id (ex-data error))
              full-definition (when id (some-> (type-check/reconstruct-fn-def storage id) check/checker-view))]
          (println "Safe source proof diagnostic"
                   {:reason (:reason (ex-data error)) :fn-id id
                    :full-source-provenance? (matches? (get-in policy [:rich :by-id id]) full-definition)
                    :storage-witness? (provenance/matches-storage-input?
                                        (get-in policy [:rich :by-id id])
                                        (get (source-contract/fingerprints (:graph captured)) id))
                    :changed-input-paths (changed-paths full-definition @mismatch)}))
        (throw error)))))


(deftest installed-protected-resolver-and-default-configuration-pass-fresh-source-checks
  (let [ctx (:ctx ga/*bootstrap*)
        policy (snapshot/capture-policy
                 @(or (:rich-types-atom ctx) (registry/active-rich-types-atom)))]
    (source/with-context-snapshot (:ctx ga/*bootstrap*)
                                  (:storage ga/*bootstrap*)
                                  (fn [storage authorize!]
                                    (let [graph (source/collect-manifest storage resolution/resolver-id authorize!)
                                          captured {:graph graph :namespaces (source/collect-namespaces storage graph)}
                                          scope {:namespace-path nil :name "editor" :principal-id "anonymous"
                                                 :org "public" :branch-id (random-uuid)}
                                          capability (metadata/function-lookup storage authorize! scope)
                                          selected-reference (resolution/resolve-identity captured scope capability)
                                          defaults (source/collect-manifest storage (:id selected-reference) authorize!)
                                          default-snapshot {:graph defaults :namespaces (source/collect-namespaces storage defaults)}
                                          configuration (config/configuration defaults (:id selected-reference))]
                                      (is (= resolution/defaults-id (:id selected-reference)))
                                      (is (nil? (validate-with-safe-provenance-diagnostic! storage captured resolution/resolver-id policy)))
                                      (is (nil? (validate-with-safe-provenance-diagnostic! storage default-snapshot resolution/defaults-id policy)))
                                      (is (= default-component-roles (set (keys configuration)))))))))


(deftest installed-default-component-bodies-export-from-certified-storage-input
  (let [ctx (:ctx ga/*bootstrap*)
        policy (snapshot/capture-policy
                 @(or (:rich-types-atom ctx) (registry/active-rich-types-atom)))]
    (source/with-context-snapshot (:ctx ga/*bootstrap*)
                                  (:storage ga/*bootstrap*)
                                  (fn [storage authorize!]
                                    (let [resolved (resolution/capture storage authorize! policy)
                                          paths (atom #{})]
                                      (doseq [[component entries] (:configuration resolved)]
                                        (let [body (source/collect-closure storage (vals entries) authorize!)
                                              captured {:graph body :namespaces (source/collect-namespaces storage body)}
                                              check! check/check-fn-def!
                                              plan (with-redefs [check/check-fn-def!
                                                                 (fn [definition]
                                                                   (try (check! definition)
                                                                        (catch clojure.lang.ExceptionInfo error
                                                                          (println "Safe component checker diagnostic"
                                                                                   {:component component
                                                                                    :checker (select-keys (ex-data error)
                                                                                                          [:type :expected :actual :declared :computed])})
                                                                          (throw error))))]
                                                     (snapshot/export-snapshot captured (:base-fns ctx) entries policy))]
                                          (swap! paths into (vals (ns-path/path-map (:namespaces captured))))
                                          (is (map? plan) (name component))))
                                      ;; Audit the union of the same bounded component exports used by the
                                      ;; browser. One artificial all-component closure exceeds its per-call
                                      ;; safety limit as UI groups grow.
                                      (spit "/tmp/gd-personal-config-default-source-namespaces.edn" (pr-str (sort @paths)))
                                      (is (every? #(or (= % "core") (= % "web") (= % "app")
                                                       (str/starts-with? % "core.") (= % "web.html")
                                                       (str/starts-with? % "app.ui-")) @paths)))))))


(deftest actual-personal-editor-child-resolves-with-shared-default-dependencies
  (let [storage (:storage ga/*bootstrap*)
        capture (fn []
                  (let [policy (snapshot/capture-policy @(registry/active-rich-types-atom))]
                    (source/with-context-snapshot (:ctx ga/*bootstrap*) storage
                                                  (fn [storage authorize!]
                                                    (resolution/capture storage authorize! policy)))))
        defaults (capture)
        home (sp/create-entity storage :ns {:name "personal"})
        editor (inherited-child! storage home :editor resolution/defaults-id)]
    (recheck/record-imported-fn-types! (:ctx ga/*bootstrap*) (versioned/current-branch-id storage) [(:id editor)])
    (let [personal (capture)]
      (is (= resolution/defaults-id (:id defaults)))
      (is (= (:id editor) (:id personal)))
      (is (= (:configuration defaults) (:configuration personal)))
      (is (not= (:revision defaults) (:revision personal)))
      (is (= [resolution/defaults-id] (:parent-ids (sp/read-entity storage :fn (:id editor)))))
      (is (empty? (sp/query-entities storage :input-binding {:fn-id (:id editor)})))
      (is (empty? (sp/query-entities storage :fn-slot {:fn-id (:id editor)})))
      (sp/update-entity storage :fn (:id editor) {:description "Personal authored description"})
      (is (not= (:revision personal) (:revision (capture)))))
    ;; Historical matches are candidates, not the current selected identity.
    (sp/update-entity storage :fn (:id editor) {:name "old-editor"})
    (is (= resolution/defaults-id (:id (capture))))
    (sp/update-entity storage :fn (:id editor) {:name "editor"})
    (is (= (:id editor) (:id (capture))))
    (sp/delete-entity storage :fn (:id editor))
    (is (= resolution/defaults-id (:id (capture))))))


(deftest explicit-preparation-creates-only-an-inherited-ordinary-editor-root
  (let [ctx (:ctx ga/*bootstrap*)
        storage (:storage ctx)
        home-name (str "profile-" (random-uuid))
        home (sp/create-entity storage :ns {:name home-name})]
    (epoch/seed-watermark! storage)
    (binding [tenancy/*seams-override* (atom (tenancy/seams-isolation-seed))]
      (tenancy/install-personal-namespace-fn!
        (constantly {:namespace-path home-name :source :fixture :isolated? false}))
      (let [result (preparation/prepare! ctx {:create true})
            root (sp/read-entity storage :fn (:id result))]
        (is (:created result))
        (is (= [(:id result)] (:functions result)))
        (is (= "editor" (:name root)))
        (is (= (:id home) (:namespace-id root)))
        (is (= [resolution/defaults-id] (:parent-ids root)))
        (is (empty? (sp/query-entities storage :input-binding {:fn-id (:id root)})))
        ;; These direct helper calls bypass HTTP branch-router validation.
        ;; Publication checked the new root; absorb only that completed local
        ;; mutation before simulating the next request.
        (epoch/seed-watermark! storage)
        (is (= {:id (:id result) :created false :functions [] :namespaces []}
               (preparation/prepare! ctx {:create true})))
        (let [policy (snapshot/capture-policy @(or (:rich-types-atom ctx) (registry/active-rich-types-atom)))
              captured (source/with-context-snapshot (:ctx ga/*bootstrap*) storage #(resolution/capture %1 %2 policy))]
          (is (= (:id result) (:id captured)))
          (is (= default-component-roles (set (keys (:configuration captured))))))))))


(deftest preparation-retains-selected-manifest-and-observes-later-authored-field-edits
  (let [ctx (:ctx ga/*bootstrap*)
        storage (:storage ctx)
        home-name (str "manifest-profile-" (random-uuid))
        _home (sp/create-entity storage :ns {:name home-name})
        manifest (create-picker! ctx)
        old-id (parse-uuid (get-in manifest [:roots :configuration-id]))
        picker (parse-uuid (get-in manifest [:roots :picker-id]))
        preference (sp/create-entity storage :ui-pref
                                     {:owner-id (tenancy/current-user-id) :key "components"
                                      :org-id (tenancy/current-org)
                                      :value {:fn-id (str old-id) :org (tenancy/current-org)
                                              :branch-id (str (versioned/current-branch-id storage))}})
        capture (fn []
                  (let [policy (snapshot/capture-context-policy ctx)]
                    (source/with-context-snapshot (:ctx ga/*bootstrap*) storage #(resolution/capture %1 %2 policy))))]
    (epoch/seed-watermark! storage)
    (binding [tenancy/*seams-override* (atom (tenancy/seams-isolation-seed))]
      (tenancy/install-personal-namespace-fn!
        (constantly {:namespace-path home-name :source :fixture :isolated? false}))
      (let [result (preparation/prepare! ctx {})
            captured (capture)
            owners (mapv (comp parse-uuid :id) (:functions manifest))
            old-binding (some #(when (= picker (:ref-fn-id %)) %)
                              (map rows/normalize (sp/query-entities storage :input-binding {:fn-id owners})))
            installed (ids/fn-id "app.ui-fn-picker" :picker-view)]
        (is (:committed result))
        (is (not= old-id (:id result)))
        (is (not-any? #{old-id} (:functions result)))
        (is (empty? (:namespaces result)))
        (is (= preference (sp/read-entity storage :ui-pref (:id preference))))
        (is (= picker (get-in captured [:configuration :fn-picker :view])))
        (is (sp/read-entity storage :fn old-id))
        (is (some? old-binding))
        (binding [access/*offline?* true]
          (sp/update-entity storage :input-binding (:id old-binding) {:ref-fn-id installed}))
        (recheck/record-imported-fn-types! ctx (versioned/current-branch-id storage) [(:fn-id old-binding)])
        (is (= installed (get-in (capture) [:configuration :fn-picker :view])))
        (epoch/seed-watermark! storage)
        (is (= (:id result) (:id (preparation/prepare! ctx {:create true}))))))))


(deftest ordinary-default-and-personal-configuration-use-the-same-plan-handler
  (let [ctx (:ctx ga/*bootstrap*)
        storage (:storage ctx)
        home-name (str "plan-profile-" (random-uuid))
        _ (sp/create-entity storage :ns {:name home-name})
        submit (fn []
                 (let [response (ga/exec-handler
                                  :_editor-configuration-plan-handler
                                  {:request-method :post :uri "/api/ui/configuration/plan"
                                   :headers {"content-type" "application/json"}
                                   :body (json/generate-string {:component "fn-picker"})})]
                   {:status (:status response) :body (json/parse-string (:body response) true)}))]
    (epoch/seed-watermark! storage)
    (binding [tenancy/*seams-override* (atom (tenancy/seams-isolation-seed))]
      (tenancy/install-personal-namespace-fn!
        (constantly {:namespace-path home-name :source :fixture :isolated? false}))
      (let [default (submit)
            prepared (preparation/prepare! ctx {:create true})]
        (epoch/seed-watermark! storage)
        (let [personal (submit)]
          (is (= 200 (:status default) (:status personal)))
          (is (true? (get-in default [:body :ok])))
          (is (true? (get-in personal [:body :ok])))
          (is (= (str resolution/defaults-id) (get-in default [:body :selection-id])))
          (is (= (str (:id prepared)) (get-in personal [:body :selection-id])))
          (is (= (get-in default [:body :plan]) (get-in personal [:body :plan])))
          (is (string? (get-in personal [:body :configuration-revision]))))))))


(deftest stale-context-hint-cannot-select-an-obsolete-personal-configuration
  (let [ctx (:ctx ga/*bootstrap*) storage (:storage ctx)
        path (str "hint-profile-" (random-uuid))
        home (sp/create-entity storage :ns {:name path})
        old (inherited-child! storage home :editor resolution/defaults-id)
        hint (types-api/load-graph-entities-uncached storage)]
    (sp/update-entity storage :fn (:id old) {:name "obsolete-editor"})
    (let [current (inherited-child! storage home :editor resolution/defaults-id)]
      (recheck/record-imported-fn-types! ctx (versioned/current-branch-id storage) [(:id current)])
      (is (= (:input-type-fn-id old) (:input-type-fn-id current)))
      (binding [tenancy/*seams-override* (atom (tenancy/seams-isolation-seed))]
        (tenancy/install-personal-namespace-fn!
          (constantly {:namespace-path path :source :fixture :isolated? false}))
        (let [policy (snapshot/capture-context-policy ctx)
              capture (fn [context guard]
                        (source/with-context-snapshot (:ctx ga/*bootstrap*) storage
                                                      (fn [fixed authorize!]
                                                        (resolution/capture-for-context context fixed (or guard authorize!) policy))))
              ordinary (capture (assoc ctx :graph-cache (atom nil)) nil)
              queries (atom [])
              observe (fn [execute]
                        (fn [connection query opts]
                          (swap! queries conj query)
                          (execute connection query opts)))
              hinted (binding [pg/*jdbc-override* {:execute! (observe jdbc/execute!)
                                                   :execute-one! (observe jdbc/execute-one!)}]
                       (capture (assoc ctx :graph-cache (atom hint)) nil))
              obsolete-payload? (fn [query]
                                  (and (re-find #"(?:FROM|JOIN) (?:public\.)?\"(?:input_binding|fn_slot)(?:_version)?\"" (first query))
                                       (some #{(:id old)} (rest query))))]
          (is (= (:id current) (:id ordinary) (:id hinted)))
          (is (= (select-keys ordinary [:id :configuration :revision])
                 (select-keys hinted [:id :configuration :revision])))
          (is (not-any? obsolete-payload? @queries)
              "Old hint-owned bindings and slots are not loaded")
          (is (= :authz/forbidden
                 (try
                   (capture (assoc ctx :graph-cache (atom hint))
                            (fn [row & _]
                              (when (= (:id current) (:id row))
                                (throw (ex-info "Selected configuration denied" {:type :authz/forbidden})))))
                   nil
                   (catch clojure.lang.ExceptionInfo error (:type (ex-data error)))))))))))


(deftest read-only-preview-matches-the-writer-proposal-and-apply-rejects-a-later-root
  (let [ctx (:ctx ga/*bootstrap*) storage (:storage ctx)
        path (str "snapshot-preview-" (random-uuid))
        home (sp/create-entity storage :ns {:name path})
        ;; Other cases invalidate the shared context cache. Give this count
        ;; scenario its own complete advisory graph, independent of test order.
        ctx (assoc ctx :graph-cache (atom (types-api/load-graph-entities-uncached storage)))]
    (binding [tenancy/*seams-override* (atom (tenancy/seams-isolation-seed))]
      (tenancy/install-personal-namespace-fn!
        (constantly {:namespace-path path :source :fixture :isolated? false}))
      (epoch/seed-watermark! storage)
      (let [before (current-configuration storage)
            input {:operation "personalize"
                   :command {:component "fn-picker" :expected-preference {:present false :value nil}
                             :expected-configuration-revision (:revision before)}}
            nonce (random-uuid)
            writer-reads (atom 0)
            count-read (fn [execute]
                         (fn [connection query opts]
                           (swap! writer-reads inc)
                           (execute connection query opts)))
            writer-preview (with-redefs [activation/call-with-preview-snapshot activation/call-with-current-configuration
                                         random-uuid (constantly nonce)]
                             (binding [pg/*jdbc-override* {:execute! (count-read jdbc/execute!)
                                                           :execute-one! (count-read jdbc/execute-one!)}]
                               (activation/preview! (assoc ctx :graph-cache (atom nil)) input)))
            read-only? (atom [])
            observe (fn [execute]
                      (fn [connection query opts]
                        (swap! read-only? conj (java.sql.Connection/.isReadOnly connection))
                        (execute connection query opts)))
            preview (with-redefs [random-uuid (constantly nonce)
                                  writer/call-with-write
                                  (fn [& _] (throw (IllegalStateException. "Preview acquired a graph writer")))
                                  preferences/call-with-lock
                                  (fn [& _] (throw (IllegalStateException. "Preview acquired a preference lock")))]
                      (binding [pg/*jdbc-override* {:execute! (observe jdbc/execute!)
                                                    :execute-one! (observe jdbc/execute-one!)}]
                        (activation/preview! ctx input)))]
        (is (seq (:fns (context/cached-graph ctx))) "The reader exercises an existing advisory graph")
        (is (= writer-preview preview) "Fresh hinted source preserves the complete unhinted writer proposal")
        (is (< (count @read-only?) (* 0.75 @writer-reads))
            "Reusing snapshot batches removes at least one quarter of the original SQL reads")
        (is (seq @read-only?) "The proof observes actual PostgreSQL reads")
        (is (every? true? @read-only?) "Every observed storage read uses the decorated read-only transaction")
        (is (empty? (sp/query-entities storage :fn {:namespace-id (:id home)})))
        ;; Another request creates the ordinary personal root after preview.
        (preparation/prepare! ctx {:create true})
        (epoch/seed-watermark! storage)
        (let [refusal (try (activation/apply-proposal! ctx (:request preview)) nil
                           (catch clojure.lang.ExceptionInfo error (:reason (ex-data error))))]
          (is (= :stale-configuration refusal)))
        (let [rows (sp/query-entities storage :fn {:namespace-id (:id home)})
              editor (first (filter #(= "editor" (:name %)) rows))]
          (is (= 2 (count rows)))
          (is (uuid? (:input-type-fn-id editor)))
          (is (= #{(:id editor) (:input-type-fn-id editor)} (set (map :id rows)))))))))
