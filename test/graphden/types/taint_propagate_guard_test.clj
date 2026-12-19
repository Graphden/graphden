;; CI reads this marker because load-native consumes impls.clj dynamically.
(ns ^:ci/package-impl-consumer graphden.types.taint-propagate-guard-test
  "Anti-drift guard for the `:secret` information-flow marker (SECRETS.md § T3).

   A base-fn that passes or transforms caller CONTENT must declare
   `:taint-propagate?` in its impls-map entry, so a `[:secret …]` input flows
   into the result. There is no structural \"content-passing\" predicate the
   checker can key off, so forgetting the flag on a new content-passing base-fn
   silently DECLASSIFIES — with no test to catch it (the exact gap the audit
   flagged).

   This guard pins the reviewed set of taint-propagating base-fns (and the
   full base-fn name set). Adding, removing, or re-flagging a base-fn trips
   it, forcing a conscious decision about the new fn's taint behaviour before
   the change can land. It loads packages as pure data (no DB), so it runs in
   the unit suite."
  (:require
    [clojure.set :as set]
    [clojure.test :refer [deftest is]]
    [graphden.crud.fn-execution.persist :as persist]
    [graphden.executor.registry.core :as registry]
    [graphden.test-infra.native-packages :as native-packages]
    [graphden.types.check :as check]
    [graphden.types.core :as types]))


(def ^:private package-set
  "The shipped first-party packages. Keep in sync with the prod package list."
  ["core" "storage" "web" "app-base" "app" "registry" "mcp"])


(def ^:private golden-base-fns
  "Every base-fn name across `package-set`, pinned as a SET so a trip names
   exactly which fn appeared or disappeared (this used to be an integer
   count, which forced arithmetic plus a review-comment ledger here to
   explain each ±1). For each ADDED name ask \"does it pass/transform caller
   content?\" — if yes it needs `:taint-propagate?` and a `golden-tainted`
   entry; a REMOVED name just leaves both sets."
  #{:_branch-comment-limits :_safe-request-error :_csv-escape-cell :_form-canonical-type :_form-union-type? :_form-list-type? :_form-record-type? :_form-union-members :_form-list-element :_form-refinement-type? :_form-refinement-constraint :_form-literal-refinement-verdict :_form-refinement-base :_form-registry :_form-run-target :_fn-branch-local-seed :_fn-slot-seal-facts :sql-query-public
    ;; Service rows are server reads; the live endpoint uses their IDs to
    ;; query instance rows. Resolver seams also return server-owned endpoints.
    :_service-rows :_service-instance-facts
    ;; Token parsing derives a boolean from caller header content.
    :_encoding-acceptable?
    :_temporary-service-endpoint :_addon-service-endpoint
    ;; Parsing retains caller fields; deletion returns caller receipt IDs.
    :parse-fn-delete-receipts :delete-fn-receipts
    ;; Inheritance commands and their outcomes retain caller-selected content.
    :_preview-inheritance-model :_apply-inheritance-operation :_structured-input-command
    :_structured-input-mcp-command :_structured-lesson-available? :_attach-structured-lesson-templates
    ;; The selected function and binding determine the returned contract and type.
    :structured-input-contract :_structured-binding-type :_inspector-return-type :_inspector-effects
    ;; Callback selection, sequence adaptation and Ring continuation carry caller values.
    :_callback-envelope-value :concat-operand :proceed
    ;; Returns caller entry identities and their selected graph content;
    ;; the exporter is not a declassification boundary.
    :_ui-preview-export :_ui-preview-export-ids
    ;; Personal configuration receipts echo caller-selected graph identities and
    ;; binding values; the protected metadata lookup returns server-owned rows.
    :_editor-configuration-apply-outcome :_editor-configuration-cleanup-preview-outcome
    :_editor-server-call-facts :_editor-root-plan-facts :_editor-root-migration-preview-outcome :_editor-root-migration-apply-outcome
    :_editor-configuration-plan-facts :_editor-configuration-prepare-outcome
    :_editor-configuration-preview-outcome :_editor-configuration-reconcile-outcome
    :_editor-configuration-reconcile-undo-outcome :_editor-configuration-undo-outcome
    :find-function :ui-pref-store-status
    ;; Selected ordinary theme graph and args determine the validated payload.
    :_ui-theme-evaluate :fn-def-id
    ;; These commands return selected plans, derived manifests or normalized
    ;; caller fields. Their return values are not declassification boundaries.
    :_ui-components-create-preview-facts :_ui-components-create-apply-facts
    :_save-explorer-view-operation :_save-explorer-view-safe-error
    ;; Configuration only assembles four UUID identities from narrow :fn-ref
    ;; slots; it neither accepts marked values nor executes the targets.
    :ui-components
    :_apply-create-list-type-body :_apply-create-record-type-body
    :_apply-create-record-type-rollback :_create-secret-facts
    :_inline-secret-facts :_rollback-secret-failure
    :_apply-update-record-type-body :_apply-update-record-type-rollback
    :_execute-apply :_layout-build-apply :_layout-place-apply
    :_layout-safe-strip-facts :_layout-literal-previews :_load-graph-cached :_layout-read-json-body :_layout-parse-expansions :_layout-parse-uuid :_layout-value-class
    :_reconcile-services-apply :_rotate-secret-not-owned?
    ;; Rotation consumes a secret, but its result is a Vault version number;
    ;; history returns actor/status metadata only. Neither returns secret data.
    :_rotate-secret-write :_secret-rotation-rows :_secret-input-at :_secret-input-by-id :_delete-secret-input
    :_seq-append-load-binding :_seq-move-load-item :_seq-remove-load-item
    :_seq-update-load-item :_slot-effective-type-raw
    :_tests-discover :_tests-execute-selected :_tests-status-facts
    :_types-usages-facts :abs :add :all-rich-types :and
    :assert :assert-eq :assert-some :assoc :assoc-in :atom :auth-active?
    :ensure-type :encode-view :as-ui-view
    :authenticate-request :blank? :branch-diagnostics-flat
    ;; :branch-lint-raw-findings reads the branch's graph snapshot; its rows
    ;; carry fn names / ids / the engine's message — server-derived, and
    ;; the `suppressed` arg only FILTERS them, never flows through.
    :branch-lint-raw-findings
    ;; The readers have no caller payload. The mutation returns its supplied entry.
    :_plint-suppressed :_plint-structured-store? :_plint-change-suppressions
    ;; IDs, revision and CAS token select stored history. The preview/commit
    ;; enforce source ACL and redact resolver paths; their results are fresh
    ;; server data and do not echo caller argument content.
    :_load-fn-change-page :load-fn-history-diff
    :_preview-fn-history-restore :_commit-fn-history-restore
    ;; :_unresolved-failure-rows returns only scoped fn identity/name facts;
    ;; `days` is a window, not caller content.
    :_unresolved-failure-rows
    :_compat-local-name :_compat-fn-changes :brotli-bytes
    ;; Marketplace (docs/MARKETPLACE.md): identity + roster reads are
    ;; server-derived; :round / :url-encode / / :ui-pref-write!
    ;; return caller content and carry :taint-propagate?.
    ;; Registry remote / import primitives (the dials and the import
    ;; pipeline are fn-defs over these): the bearer + branch reads are
    ;; server-derived; the bundle filters / pick / store echo caller content.
    :semver-components :semver-satisfies? :_mirror-store-outcome :remote-auth-value
    :branch-by-name :_request-public-actor-facts :_create-request-branch :drop-orphan-anon-defs
    :adopt-bundle-identities! :_adopt-verified-bundle-identities! :prune-bundle-scope! :_structured-export-fn-defs
    :current-instant :current-user-id :current-branch-name :loaded-packages
    :round :_marketplace-version-components :ui-pref-write! :ui-pref-compare-write! :_ui-pref-rows :url-encode
    ;; the origin's marketplace card — remote, server-derived data, not the
    ;; caller's content

    ;; moderation: the flag and the queue are server-derived; the decision
    ;; answers the row with the operator's note (caller content) → tainted
    :moderation-on? :_moderation-pending-rows :_apply-marketplace-moderation
    ;; Cached read of the fixed build artifact — no caller content.
    :build-hashes-raw :byte-count
    :byte-len :cached-api-routes-js :server-call :call :call-noargs :call-noargs-traced
    :cancel-execution! :case :cell :chain-has-process-effect?
    :classify-literal :closed-enum-of :coalesce :comp
    :concat :cond :conj :cons :const
    :constant-time-equal? :constantly :contains? :count
    ;; The tutorial funnel — both bump a counter keyed by a VALIDATED
    ;; lesson id / step index and answer the counter's own name. No caller
    ;; content passes through, so no `:taint-propagate?`.
    :count-tour-event! :count-tour-step!
    :counters-snapshot :_create-branch-row :create-entity :cron-fire-after
    :cron-parse :current-branch-id :current-branch-router
    ;; /api/debug/catch — trap admin (runtime state, no caller content).
    :debug-catch-arm! :debug-catch-disarm! :debug-catch-status
    ;; Boot-snapshot read of a declared PUBLIC deployment setting — no
    ;; caller content passes through (like `:env`).
    :deploy-config
    :current-org-id :current-slot-value :current-time-ms :declarable-effect-categories
    :decode-row :delete-branch! :delete-entity :revive-entity :deref
    :_type-refined? :_type-primitive? :_type-refinement :_type-execution-known? :_type-execution-unknown? :_type-execution-profiles :_type-execution-compatible? :detect-conflicts :diff-branches
    ;; _diff-view-input returns previews of user-authored binding
    ;; values — same read-projection class as :diff-branches.
    :_diff-affected-facts :_diff-view-input
    :diff-value-against-type :digest-hex :dispatch-to-branch :dissoc
    :distinct :div :do :drop :empty? :env
    :encode-unreadable-kws :equal? :_error-boundary-catch :every? :ex-data :_execute-trace-facts :viewer-path-trace
    :ex-info :_entity-uri-params :_entity-type-from-string
    ;; :failure-ack / :failure-ack-all mutate acknowledged-at on audit
    ;; rows and return bool / count — no caller content in the return.
    :failure-ack :failure-ack-all
    :filter :filter-xf :find-first :fn-signature :fn-type? :first :fix :flatten
    ;; Callable argument projection derives from the supplied type expression.
    ;; Namespace paths come from the scoped graph snapshot.
    :fn-type-args :_candidate-ns-facts
    :fn-names-with-tag :fn-return-type :_form-decode-raw :fn-stats-raw :fn-type-bound-effects
    :fork-package-fns
    :_free-arg-facts :free-arg-slot-map :free-memory :future :get :get-entity
    :_execution-read-facts :get-in :graph-fn-defs :graph-rows :group-by :gt :gte :gzip-bytes
    :h-raw :heap-committed :heap-max :heap-used :hiccup
    :http-request :http-server :http-stop   :if :into
    :invalidate-after-write :invalidate-graph-cache :invoke :is-a?
    :json-to-type :jvm-uptime-ms :keys :list :_graph-tree-facts :_project-graph-cohort
    :_graph-index-facts :graph-subtree :graph-full :graph-fn-defs-subtree :fn-unread-bindings :log-warn
    ;; app/views — the Explorer's filter evaluation: light fn rows (ids,
    ;; names, roles) projected off the graph-cache, never the caller's
    ;; content. Same class as the :graph-* reads.
    :_project-view-cohort :_explorer-view-facts
    :loop-until-interrupted :lt :lte :map :map-xf
    :materialize-package-receipt :max-memory :merge :merge-branch!
    :merge-post-commit! :_merge-skipped-facts
    :middleware :_registry-dependency-name :_registry-dependency-rows :mod :mul :name
    :_namespace-external-dep-facts :neg :neq
    :nil? :not :notify-after-write :or :os-arch
    :os-load-average :os-name :os-processors :_package-pin-row
    :_remove-package-pin-outcome
    :_package-materialization-facts :pairs->map :parse-constraint
    :parse-edn :parse-graph-edn :parse-int :parse-json :parse-uuid :pg-execute
    :pg-notify :pg-query :pg-tx
    ;; :pkg-delete-guard-reason reads server rows (fn name via the
    ;; owned registry) — the reason string carries no caller content.
    :pkg-delete-guard-reason :pkg-write-guard-reason
    :position-in :postwalk
    :pprint-str :pr-str :publish-package-apply :query-entities :_query-param-raw :recent-executions
    :query-ref-many-owners :quot :range :re-find? :read-resource-bytes :read-resource-or-nil
    :re-replace :realize-request-body :_recent-failure-facts :reduce
    ;; :request-capabilities reads the request-scope SEAM (server-derived
    ;; capability names), never caller content — no taint to propagate.
    :request-capabilities
    :render-hiccup :_repr-canonical-declared-type :_repr-runtime-type :_repr-render-safe :repeat :reset :_branch-by-id :_branch-by-name :resolve-fn
    :resolve-fn-version-id
    ;;  returns a server-picked version string off
    ;; the remote list — no caller content flows into the return.

    :resolve-type-fn-id :rest :reverse
    :rewrite-refs-to-version
    :rich-type-of-id :ring-create-default-handler :ring-handler
    :ring-router
    :rule-owner-of-id :running-entry :running-state :secret-leaf :semver-compatible?
    :queue-publish :queue-take :queue-ack :queue-nack :queue-extend :queue-requeue
    :queue-stats :queue-dead-letters
    :call-with :call-traced :with-heartbeat :with-graph-load-memo :_current-execution-trace :_repr-registry
    :select-keys
    :service-blocking-free-args :_set-branch-archived-at :_set-branch-policy
    :set-branch-require-merge! :_set-branch-review-state
    ;; Cached, allow-listed read of a shipped frontend asset — no caller content.
    :shipped-asset
    :_patch-branch-review-policy :_branch-int-value :approve-proposal! :dismiss-my-approval!
    :branch-content-stamp :branch-approvals :_approval-rejection :count-valid-approvals
    :_create-branch-comment :list-branch-comments
    :delete-branch-comment! :sleep :sleep-until-ms
    :_slot-type-provenance-facts :slurp :some :some? :sort :sort-by :sql-exec
    ;; :sse-stream returns the adopted-channel response map; the
    ;; render callable's output goes to the WIRE, never into the
    ;; return value — no taint to propagate (same as :http-server).
    :sse-stream
    :sql-query :start-all :storage-query-identities :str :str-clip :str-contains? :str-join
    :str-len :str-lower :str-replace :str-split :str-starts-with?
    :str-to-keyword :str-trim :str-upper
    :stringify-response-headers :strip-hidden-impl
    :sub :subs :subtype? :svg-polyline-points
    :swap :sync-fn-defs-branch! :system-property :take :tenancy-active?
    ;; bool answers over the def's identity / the row's role — no content.
    :platform-owned-def? :slot-shaped-type-row? :fn-impl-visible? :self-approval-allowed?
    :thread-count
    :throw :throwable-class-name :throwable-message :to-json-pretty :to-json-string
    :to-set :to-str :total-memory :transduce :try :_apply-create-atomic
    ;; :_apply-seq-move-atomic returns only row ids + positions (never the
    ;; item's content) — no taint to propagate, like seq-update.
    :_apply-seq-append-atomic :_apply-seq-move-atomic :_apply-seq-update-atomic
    :try-apply-tighten
    :_apply-update-atomic
    :_type-name-entries :update-entity :update-in :update-keys
    :update-vals :url-decode :_usage-all-org-stats-raw
    :_usage-org-daily-raw :_usage-org-fn-stats-raw
    :usage-org-summary :utf8-bytes :vals :value-kinds :vault-delete
    :vault-get :vault-metadata-get :vault-metadata-put :vault-put :vec
    :version-qualified-ns :withdraw-package-apply :write-rej :zero? :zipmap :min :max :floor :ceil :sqrt :pow :re-groups :re-seq :str-index-of :str-pad-left :str-pad-right :last :partition :partition-by :frequencies :parse-float :base64-encode :base64-decode :random :random-uuid :log :instant-parse :instant-format :instant-plus :with-timeout})


(def ^:private golden-tainted
  "The base-fns that propagate marker taint (`:secret` &c.) — the reviewed
   SECRETS.md § T3 set. Before changing this, for each ADDED name ask \"does it
   pass/transform caller content? then it needs `:taint-propagate?`\"; for each
   REMOVED name confirm it genuinely no longer handles content."
  #{:_project-view-cohort :_create-request-branch :_create-branch-row
    :_marketplace-version-components :_create-branch-comment :_set-branch-policy
    :_safe-request-error :_csv-escape-cell :_encoding-acceptable?
    :_form-canonical-type :_form-union-type? :_form-list-type? :_form-record-type?
    :_form-union-members :_form-list-element :_form-refinement-type? :_form-refinement-constraint :_form-literal-refinement-verdict :_form-refinement-base
    :_form-registry :_form-run-target

    :fork-package-fns :materialize-package-receipt
    ;; Exact identity validation is not a declassification boundary.
    :parse-fn-delete-receipts :delete-fn-receipts
    ;; Uninstall receipts echo the caller's package name.
    :_package-pin-row :_remove-package-pin-outcome :rewrite-refs-to-version
    ;; Parsing echoes command fields; preview/apply derive descriptors and
    ;; outcomes from those fields. None is a declassification boundary.
    :_preview-inheritance-model :_apply-inheritance-operation :_structured-input-command
    :_structured-input-mcp-command :_structured-lesson-available? :_attach-structured-lesson-templates
    ;; The selected function and binding determine the returned contract and type.
    :structured-input-contract :_structured-binding-type :_inspector-return-type :_inspector-effects
    ;; Callback selection, sequence adaptation and Ring continuation carry caller values.
    :_callback-envelope-value :concat-operand :proceed
    ;; Entry identities select the exported content and also appear in it.
    :_ui-preview-export :_ui-preview-export-ids
    ;; The configuration operations and preference status return caller graph
    ;; identities, values or receipt fields; none declassifies marked content.
    :_editor-configuration-apply-outcome :_editor-configuration-cleanup-preview-outcome
    ;; Migration proposals and receipts carry caller-selected graph identity;
    ;; validation is not a declassification boundary.
    :_editor-root-migration-preview-outcome :_editor-root-migration-apply-outcome
    :_editor-server-call-facts :_editor-configuration-plan-facts :_editor-configuration-prepare-outcome
    :_editor-configuration-preview-outcome :_editor-configuration-reconcile-outcome
    :_editor-configuration-reconcile-undo-outcome :_editor-configuration-undo-outcome
    :ui-pref-store-status
    ;; Selected ordinary theme graph and args determine the validated payload.
    :_ui-theme-evaluate :fn-def-id
    ;; Component plans/manifests and view parse/save outcomes derive from
    ;; caller input, including content inside their wide record slots.
    :_ui-components-create-preview-facts :_ui-components-create-apply-facts
    :_save-explorer-view-operation :_save-explorer-view-safe-error
    ;; Wide-slot audit: conservatively propagate every content-derived result.
    :_apply-create-list-type-body :_apply-create-record-type-body :_apply-create-record-type-rollback :_rollback-secret-failure :_apply-update-record-type-body :_apply-update-record-type-rollback :_execute-apply :_layout-build-apply :_layout-place-apply :_layout-safe-strip-facts :_layout-literal-previews :_layout-read-json-body :_layout-parse-expansions :_layout-parse-uuid :_layout-value-class :_rotate-secret-not-owned? :_seq-append-load-binding :_seq-move-load-item :_seq-update-load-item :_tests-execute-selected :_approval-rejection :authenticate-request :_compat-fn-changes :_compat-local-name :branch-lint-raw-findings :brotli-bytes :byte-count :fn-type-args :classify-literal :closed-enum-of :count-tour-event! :count-tour-step! :count-valid-approvals :create-entity :cron-fire-after :decode-row :_type-refined? :_type-primitive? :_type-refinement :_type-execution-known? :_type-execution-unknown? :_type-execution-profiles :_type-execution-compatible? :diff-value-against-type :dispatch-to-branch :_error-boundary-catch :_entity-uri-params :_entity-type-from-string :fix :fn-type-bound-effects :gzip-bytes :json-to-type :merge-branch! :middleware :_registry-dependency-name :_registry-dependency-rows :pg-execute :pg-query :pg-tx :pkg-delete-guard-reason :pkg-write-guard-reason :platform-owned-def? :publish-package-apply :query-entities :_query-param-raw :realize-request-body :resolve-fn :ring-create-default-handler :ring-handler :ring-router :_set-branch-archived-at :set-branch-require-merge! :_patch-branch-review-policy :_branch-int-value :_set-branch-review-state :slot-shaped-type-row? :sql-exec :sql-query :sse-stream :storage-query-identities :stringify-response-headers :strip-hidden-impl :subtype? :sync-fn-defs-branch! :_apply-create-atomic :_apply-seq-append-atomic :_apply-seq-move-atomic :_apply-seq-update-atomic :try-apply-tighten :_apply-update-atomic :update-entity :utf8-bytes :viewer-path-trace :write-rej
    :round :ui-pref-write! :ui-pref-compare-write! :url-encode :_apply-marketplace-moderation ; marketplace: answer caller content
    :_plint-change-suppressions
    ;; Registry parse/match results derive from caller version/constraint text.
    :semver-components :semver-satisfies? :_package-materialization-facts
    ;; registry: the store / import filters echo caller content
    :_mirror-store-outcome :drop-orphan-anon-defs
    :adopt-bundle-identities! :_adopt-verified-bundle-identities! :prune-bundle-scope! :_structured-export-fn-defs
    :server-call :abs :add :and :assert :assert-eq :assert-some :assoc :assoc-in :atom :blank? :byte-len :call-with :call :call-traced :with-heartbeat :with-graph-load-memo
    :call-noargs :call-noargs-traced :case :cell :coalesce :comp :concat :cond :conj :cons :const
    :constant-time-equal? :constantly :contains? :count :deref :dissoc :distinct :div :do :drop
    :empty? :equal? :every? :ex-data :ex-info :filter :filter-xf :find-first
    :first :flatten :fn-signature :fn-type? :_form-decode-raw :get :get-in :gt
    :gte :group-by :hiccup   :if :into :invoke :is-a? :ensure-type :encode-view :as-ui-view :keys :list :lt :lte
    :map :map-xf :merge :mod :mul :name :neg :neq :nil? :not :or :pairs->map
    :list-branch-comments :parse-edn :parse-graph-edn
    :parse-int :parse-json :parse-uuid
    :position-in :postwalk :pprint-str :pr-str
    :quot :range
    :re-find? :re-replace :reduce :render-hiccup :_repr-canonical-declared-type :_repr-runtime-type :_repr-render-safe :repeat :reset :rest :reverse :select-keys :digest-hex
    :slurp :some :some? :sort :sort-by :str :str-clip :str-contains? :str-join :str-len :str-lower
    :swap
    :str-replace :str-split :str-starts-with? :str-to-keyword :str-trim
    :str-upper :sub :subs :take :throw :throwable-class-name :throwable-message
    :to-json-pretty :to-json-string :to-str :transduce :try :update-in :update-keys :update-vals
    :url-decode :vals :vec :zero? :zipmap
    :min :max :floor :ceil :sqrt :pow :re-groups :re-seq :str-index-of :str-pad-left :str-pad-right :last :partition :partition-by :frequencies :parse-float :base64-encode :base64-decode :instant-parse :instant-format :instant-plus :with-timeout})


(deftest taint-propagate-set-has-not-drifted
  (let [defs (:base-fn-defs (native-packages/load-native package-set))
        names (set (keys defs))
        tainted (set (keep (fn [[nm d]] (when (:taint-propagate? d) nm)) defs))]
    (is (= golden-base-fns names)
        (str "base-fn set changed. Added (review taint behaviour — does it "
             "pass/transform caller content? if yes it needs "
             ":taint-propagate? + a golden-tainted entry): "
             (sort (set/difference names golden-base-fns))
             ". Removed: " (sort (set/difference golden-base-fns names))
             ". Then update golden-base-fns."))
    (is (= golden-tainted tainted)
        (str "taint-propagate set drifted — this can silently (de)classify "
             "secrets. Newly-tainted (verify intended): "
             (sort (set/difference tainted golden-tainted))
             ". No-longer-tainted (a content-passing fn that LOST the flag is a "
             "leak): " (sort (set/difference golden-tainted tainted))
             ". See docs/SECRETS.md § T3, then update the golden set."))))


(deftest exact-deletion-receipts-preserve-argument-taint
  (let [definitions (:base-fn-defs (native-packages/load-native ["web"]))]
    (doseq [[primitive slot input-type]
            [[:parse-fn-delete-receipts :input :jsonb]
             [:delete-fn-receipts :receipts [:list {:id :uuid :name :text :namespace-id :uuid}]]]]
      (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
                registry/*per-org-rich-override* (atom {})]
        (let [definition (get definitions primitive)
              result (:return-type definition)]
          (registry/record-rich-types! primitive definition)
          (is (= result (check/rule-return primitive {slot {:type input-type}} result)))
          (is (= [:secret result]
                 (check/rule-return primitive {slot {:type [:secret input-type]}} result))))))))


(deftest preview-export-preserves-argument-taint
  (let [definitions (:base-fn-defs (native-packages/load-native ["app"]))]
    (doseq [[primitive input-type] [[:_ui-preview-export :fn-ref]
                                    [:_ui-preview-export-ids :uuid]]]
      (let [plain (zipmap [:initial :update :view] (repeat {:type input-type}))]
        (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
                  registry/*per-org-rich-override* (atom {})]
          ;; Production return-rule dispatch must preserve taint for both
          ;; graph identity bindings and the HTTP parsed-UUID signature.
          (registry/record-rich-types! primitive (get definitions primitive))
          (is (= :jsonb (check/rule-return primitive plain :jsonb)))
          (doseq [slot [:initial :update :view]]
            (is (= [:secret :jsonb]
                   (check/rule-return primitive
                                      (assoc-in plain [slot :type] [:secret input-type])
                                      :jsonb))
                (str primitive " secret " slot " must taint the selected plan"))))))))


(deftest personal-theme-evaluation-preserves-input-taint
  (let [definitions (:base-fn-defs (native-packages/load-native ["app"]))]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
              registry/*per-org-rich-override* (atom {})]
      (registry/record-rich-types! :_ui-theme-evaluate (get definitions :_ui-theme-evaluate))
      (is (= :keyword-map
             (check/rule-return :_ui-theme-evaluate {:input {:type :jsonb}} :keyword-map)))
      (is (= [:secret :keyword-map]
             (check/rule-return :_ui-theme-evaluate
                                {:input {:type [:secret :jsonb]}} :keyword-map))))))


(deftest fn-definition-identity-does-not-declassify-its-source
  (let [definition (get (:base-fn-defs (native-packages/load-native ["core"])) :fn-def-id)]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
              registry/*per-org-rich-override* (atom {})]
      (registry/record-rich-types! :fn-def-id definition)
      (is (= :uuid (check/rule-return :fn-def-id {:fn-def {:type :keyword-map}} :uuid)))
      (is (= [:secret :uuid]
             (check/rule-return :fn-def-id {:fn-def {:type [:secret :keyword-map]}} :uuid))))))


(deftest inheritance-intents-preserve-argument-taint
  (let [definitions (:base-fn-defs (native-packages/load-native ["app"]))]
    (doseq [[primitive plain]
            [[:_preview-inheritance-model {:command {:type :keyword-map}
                                           :request {:type :ring-request-shape}}]
             [:_apply-inheritance-operation {:command {:type :keyword-map}
                                             :request {:type :ring-request-shape}}]]]
      (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
                registry/*per-org-rich-override* (atom {})]
        (registry/record-rich-types! primitive (get definitions primitive))
        (is (= :keyword-map (check/rule-return primitive plain :keyword-map)))
        (doseq [[slot {:keys [type]}] plain]
          (is (= [:secret :keyword-map]
                 (check/rule-return primitive
                                    (assoc-in plain [slot :type] [:secret type])
                                    :keyword-map))
              (str primitive " must preserve secret " slot " taint")))))))


(deftest component-and-view-commands-preserve-and-redact-input-taint
  (let [definitions (:base-fn-defs (native-packages/load-native ["app"]))]
    (doseq [primitive [:_editor-configuration-plan-facts :_ui-components-create-preview-facts
                       :_ui-components-create-apply-facts :_save-explorer-view-operation
                       :_save-explorer-view-safe-error]]
      (let [definition (get definitions primitive)
            plain (:args definition)]
        (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
                  registry/*per-org-rich-override* (atom {})]
          (registry/record-rich-types! primitive definition)
          (is (= :keyword-map (check/rule-return primitive plain :keyword-map)))
          (doseq [[slot {:keys [type]}] plain
                  marked-type [[:secret type] {:private-field [:secret :text]}]]
            (let [result-type (check/rule-return primitive
                                                 (assoc-in plain [slot :type] marked-type)
                                                 :keyword-map)
                  id (random-uuid)]
              (is (= [:secret :keyword-map] result-type)
                  (str primitive " must preserve the marker from " slot))
              (registry/record-rich-types-raw! id :reviewed-command-result {:return result-type})
              (is (= {:status :succeeded :result nil :tainted? true}
                     (persist/redact-outcome id {:status :succeeded
                                                 :result {:private-field "must-not-escape"}}))
                  (str primitive " must hide content-derived results")))))))))


(deftest component-configuration-only-assembles-function-identities
  (let [definition (get (:base-fn-defs (native-packages/load-native ["app"])) :ui-components)
        slots #{:menu-initial :menu-update :menu-view :picker-view}
        identities (zipmap slots (repeatedly 4 random-uuid))]
    (is (= (zipmap slots (repeat :fn-ref))
           (update-vals (:args definition) :type))
        "The identity-only classification must be revisited if a value slot is added")
    (is (false? (types/subtype? [:secret :fn-ref] :fn-ref))
        "Marked values cannot enter the unmarked identity slots")
    (is (= identities ((:impl definition) identities nil))
        "Configuration returns the selected identities without executing their graph")))


(deftest typed-server-boundaries-preserve-every-argument-marker
  (let [definitions (:base-fn-defs (native-packages/load-native ["app"]))]
    (doseq [[primitive plain return-type]
            [[:server-call {:func {:type [:fn {:arg :text} :text :any #{:jvm-server}]}
                            :arg {:type :text}} :text]
             [:_editor-server-call-facts (:args (get definitions :_editor-server-call)) :keyword-map]]]
      (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
                registry/*per-org-rich-override* (atom {})]
        (registry/record-rich-types! primitive (get definitions primitive))
        (is (= return-type (check/rule-return primitive plain return-type)))
        (doseq [[slot {:keys [type]}] plain]
          (let [result-type (check/rule-return primitive (assoc-in plain [slot :type] [:secret type]) return-type)
                id (random-uuid)]
            (is (= [:secret return-type] result-type) (str primitive " must preserve secret " slot))
            (registry/record-rich-types-raw! id :server-boundary-result {:return result-type})
            (is (= {:status :succeeded :result nil :tainted? true}
                   (persist/redact-outcome id {:status :succeeded :result "must-not-escape"})))))))))


(deftest typed-server-callback-return-markers-are-preserved
  (let [definition (get (:base-fn-defs (native-packages/load-native ["core"])) :server-call)]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
              registry/*per-org-rich-override* (atom {})]
      (registry/record-rich-types! :server-call definition)
      (is (= [:secret :text]
             (check/rule-return :server-call
                                {:func {:type [:fn {:arg :text} [:secret :text] :any #{:jvm-server}]}
                                 :arg {:type :text}}
                                :text))))))


(deftest active-branch-name-is-a-context-reader-without-caller-content
  (let [definition (get (:base-fn-defs (native-packages/load-native ["storage"])) :current-branch-name)]
    (is (empty? (:args definition)))
    (is (= :text (:return-type definition)))
    (is (not (:taint-propagate? definition)))))


(deftest compatibility-boundaries-preserve-bundle-markers
  (let [definitions (:base-fn-defs (native-packages/load-native ["registry"]))]
    (doseq [primitive [:_compat-local-name :_compat-fn-changes]
            :let [definition (get definitions primitive)
                  plain (:args definition)
                  return-type (:return-type definition)]]
      (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
                registry/*per-org-rich-override* (atom {})]
        (registry/record-rich-types! primitive definition)
        (doseq [[slot {:keys [type]}] plain]
          (is (= [:secret return-type]
                 (check/rule-return primitive
                                    (assoc-in plain [slot :type] [:secret type])
                                    return-type))
              (str primitive " preserves marked " slot)))))))


(deftest vault-receipts-consume-only-the-payload-marker
  (let [defs (:base-fn-defs (native-packages/load-native package-set))
        receipt {:id :uuid :path :text}
        secret [:secret :text]
        parsed {:value secret :path :text}]
    (doseq [name [:_create-secret-facts :_inline-secret-facts]]
      (let [rule (get-in defs [name :return-type-rule])]
        (is (= receipt (rule {:parsed {:type parsed}} receipt)))
        (doseq [inputs [{:parsed {:type (assoc parsed :path secret)}}
                        {:parsed {:type [:secret parsed]}}
                        {:parsed {:type parsed} :journal {:type secret}}]]
          (is (= [:secret receipt] (rule inputs receipt))))))))
