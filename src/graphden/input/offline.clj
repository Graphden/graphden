(ns graphden.input.offline
  "Operator-only snapshot rehearsal. Use a stopped, isolated database copy.
   The artifact retains raw history; applying it never stamps new history."
  (:require
    [graphden.executor.native-callback-maps :as callbacks]
    [graphden.input.access :as access]
    [graphden.input.artifact-edn :as artifact-edn]
    [graphden.input.migration :as migration]
    [graphden.input.offline-alias-families :as alias-families]
    [graphden.input.offline-annotations :as annotations]
    [graphden.input.offline-approval-report :as approval-report]
    [graphden.input.offline-borrowed-types :as borrowed]
    [graphden.input.offline-branch-chain :as branch-chain]
    [graphden.input.offline-branch-inputs :as branch-inputs]
    [graphden.input.offline-branch-popover :as branch-popover]
    [graphden.input.offline-branch-rows :as branch-rows]
    [graphden.input.offline-cache-value :as cache-value]
    [graphden.input.offline-callback-frames :as frames]
    [graphden.input.offline-callback-maps :as callback-maps]
    [graphden.input.offline-candidate-effects :as candidate-effects]
    [graphden.input.offline-catalog-rows :as catalog-rows]
    [graphden.input.offline-cdn-script :as cdn-script]
    [graphden.input.offline-command-inputs :as command-inputs]
    [graphden.input.offline-component-entries :as component-entries]
    [graphden.input.offline-component-inputs :as component-inputs]
    [graphden.input.offline-delete-guards :as delete-guards]
    [graphden.input.offline-descriptor-state :as descriptor-state]
    [graphden.input.offline-editor-page :as editor-page]
    [graphden.input.offline-execution-inputs :as execution-inputs]
    [graphden.input.offline-execution-items :as execution-items]
    [graphden.input.offline-execution-results :as execution-results]
    [graphden.input.offline-export-list-inputs :as export-list-inputs]
    [graphden.input.offline-feedback :as feedback]
    [graphden.input.offline-filter-predicates :as filter-predicates]
    [graphden.input.offline-form-branch :as form-branch]
    [graphden.input.offline-form-captures :as form-captures]
    [graphden.input.offline-form-render :as form-render]
    [graphden.input.offline-form-resolver-replay :as form-resolver]
    [graphden.input.offline-formatted-writes :as formatted-writes]
    [graphden.input.offline-forward :as forward]
    [graphden.input.offline-forwarded-inputs :as forwarded-inputs]
    [graphden.input.offline-function-versions :as function-versions]
    [graphden.input.offline-history-requests :as history-requests]
    [graphden.input.offline-history-restore :as history-restore]
    [graphden.input.offline-history-revision :as history-revision]
    [graphden.input.offline-html-page :as html]
    [graphden.input.offline-http-inputs :as http-inputs]
    [graphden.input.offline-identity-lists :as identity-lists]
    [graphden.input.offline-inheritance-command :as inheritance-command]
    [graphden.input.offline-inheritance-error :as inheritance-error]
    [graphden.input.offline-inheritance-presentation :as inheritance-presentation]
    [graphden.input.offline-inherited-selectors :as inherited-selectors]
    [graphden.input.offline-inline-secret :as inline-secret]
    [graphden.input.offline-inspector :as inspector]
    [graphden.input.offline-inspector-lint-routes :as inspector-lint-routes]
    [graphden.input.offline-inspector-lint-store :as inspector-lint-store]
    [graphden.input.offline-inspector-return :as inspector-return]
    [graphden.input.offline-install-step :as install-step]
    [graphden.input.offline-installed-forms :as installed-forms]
    [graphden.input.offline-json-readers :as json-readers]
    [graphden.input.offline-layout :as layout]
    [graphden.input.offline-layout-pipeline :as layout-pipeline]
    [graphden.input.offline-lexical-callbacks :as lexical-callbacks]
    [graphden.input.offline-list-reprs :as list-reprs]
    [graphden.input.offline-list-returns :as list-returns]
    [graphden.input.offline-lists :as lists]
    [graphden.input.offline-login :as login]
    [graphden.input.offline-marketplace :as marketplace]
    [graphden.input.offline-marketplace-cards :as marketplace-cards]
    [graphden.input.offline-marketplace-filters :as marketplace-filters]
    [graphden.input.offline-mcp-trace :as mcp-trace]
    [graphden.input.offline-namespace-filter :as namespace-filter]
    [graphden.input.offline-namespace-path :as namespace-path]
    [graphden.input.offline-native-links :as native-links]
    [graphden.input.offline-nested-aliases :as nested-aliases]
    [graphden.input.offline-operand-domains :as operand-domains]
    [graphden.input.offline-ordinary-captures :as ordinary-captures]
    [graphden.input.offline-package-frames :as package-frames]
    [graphden.input.offline-paired-lists :as paired-lists]
    [graphden.input.offline-parsed-writes :as parsed-writes]
    [graphden.input.offline-parser-wrappers :as parser-wrappers]
    [graphden.input.offline-picker :as picker]
    [graphden.input.offline-positional :as positional]
    [graphden.input.offline-positional-callbacks :as positional-callbacks]
    [graphden.input.offline-preview-cards :as preview-cards]
    [graphden.input.offline-preview-pages :as preview-pages]
    [graphden.input.offline-preview-route :as preview-route]
    [graphden.input.offline-public-aliases :as public-aliases]
    [graphden.input.offline-public-inputs :as public-inputs]
    [graphden.input.offline-query :as query]
    [graphden.input.offline-query-parser :as query-parser]
    [graphden.input.offline-queue :as queue]
    [graphden.input.offline-recent-failures :as recent-failures]
    [graphden.input.offline-record-updates :as record-updates]
    [graphden.input.offline-reference-alias :as reference-alias]
    [graphden.input.offline-reference-owners :as reference-owners]
    [graphden.input.offline-refinements :as refinements]
    [graphden.input.offline-registry-dependencies :as registry-dependencies]
    [graphden.input.offline-registry-dependency-calls :as registry-dependency-calls]
    [graphden.input.offline-registry-export :as registry-export]
    [graphden.input.offline-registry-hub :as registry-hub]
    [graphden.input.offline-registry-import :as registry-import]
    [graphden.input.offline-registry-install :as registry-install]
    [graphden.input.offline-registry-mirror :as registry-mirror]
    [graphden.input.offline-registry-publish :as registry-publish]
    [graphden.input.offline-registry-relays :as registry-relays]
    [graphden.input.offline-registry-remote :as registry-remote]
    [graphden.input.offline-registry-semver :as registry-semver]
    [graphden.input.offline-registry-semver-replay :as semver-replay]
    [graphden.input.offline-registry-update :as registry-update]
    [graphden.input.offline-registry-versions :as registry-versions]
    [graphden.input.offline-rendered-page :as rendered-page]
    [graphden.input.offline-rendered-values :as rendered-values]
    [graphden.input.offline-representation-dispatch :as representations]
    [graphden.input.offline-request-aliases :as request-aliases]
    [graphden.input.offline-request-relays :as request-relays]
    [graphden.input.offline-retry :as retry]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-root-readers :as root-readers]
    [graphden.input.offline-route-assembly :as route-assembly]
    [graphden.input.offline-routed-writers :as routed-writers]
    [graphden.input.offline-router-inputs :as router-inputs]
    [graphden.input.offline-run-effects :as run-effects]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-server-handlers :as server-handlers]
    [graphden.input.offline-service-calls :as service-calls]
    [graphden.input.offline-service-indexes :as service-indexes]
    [graphden.input.offline-service-popover :as service-popover]
    [graphden.input.offline-shared-readers :as shared-readers]
    [graphden.input.offline-stylesheet :as stylesheet]
    [graphden.input.offline-test-results :as test-results]
    [graphden.input.offline-test-selection :as test-selection]
    [graphden.input.offline-theme-create :as theme-create]
    [graphden.input.offline-transport :as transport]
    [graphden.input.offline-try-captures :as try-captures]
    [graphden.input.offline-type-picker :as type-picker]
    [graphden.input.offline-typed-aliases :as typed-aliases]
    [graphden.input.offline-types :as types]
    [graphden.input.offline-ui-operation-inputs :as ui-operation-inputs]
    [graphden.input.offline-ui-operation-results :as ui-operation-results]
    [graphden.input.offline-uninstall :as uninstall]
    [graphden.input.offline-usage-csv :as usage-csv]
    [graphden.input.offline-usage-optionality :as usage-optionality]
    [graphden.input.offline-usage-rollups :as usage-rollups]
    [graphden.input.offline-usage-targets :as usage-targets]
    [graphden.input.offline-verified-aliases :as verified-aliases]
    [graphden.input.offline-version-resolution :as version-resolution]
    [graphden.input.offline-view-members :as view-members]
    [graphden.input.offline-view-save :as view-save]
    [graphden.input.offline-whole-export :as whole-export]
    [graphden.input.package-identity :as package-identity]
    [graphden.input.stock-catalog :as stock]
    [graphden.packages.loader :as loader]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.config :as storage-config]
    [graphden.storage.protocol.core :as sp]
    [graphden.ui.migration-targets :as targets]
    [graphden.versioning.storage.input :as input-storage]
    [graphden.versioning.storage.resolution :as resolution])
  (:import
    (java.io
      StringReader
      StringWriter)
    (java.util
      IdentityHashMap)))


(defn snapshot
  "Raw rows, including tombstones and merge cutoffs. Never use a versioned
   decorator here: it would irreversibly discard the historical source."
  [storage]
  (when (:base-storage storage)
    (throw (ex-info "Offline capture requires the raw storage"
                    {:type :input/raw-storage-required})))
  (let [entities (sp/current-entities storage)]
    (into {} (map (fn [entity]
                    [entity (if (contains? entities entity)
                              (vec (sort-by (comp str :id) (sp/query-entities storage entity {}))) [])]))
          migration/snapshot-entities)))


(defn- list-plan
  [plan list-result]
  (if-let [{:keys [issue issues bindings versions additions]} list-result]
    (if issue
      (update plan :exceptions conj issue)
      (let [accounted (into bindings (map :id) issues)
            ;; A positional reader that becomes a lookup also emits a
            ;; public label below the operand. The parser needs its own
            ;; stable identity, without displacing an existing writer.
            address (juxt (juxt :fn-id :scope-path) :target-path)
            origins (into {} (comp (filter (comp bindings :id)) (map (juxt address :id))) (:input-binding additions))
            ;; A permutation label follows a reader across operands and
            ;; has no single address. Only index address-derived labels.
            fixed-label? (fn [{:keys [public-root id fn-id scope-path target-path]}]
                           (and public-root (= id (migration/derived-id :public-root fn-id scope-path target-path))))
            labels (into {} (comp (filter fixed-label?) (map (juxt address :id))) (:input-binding additions))]
        (-> plan
            (update :exceptions #(filterv (fn [{:keys [code id]}]
                                            (not (and (= :list-builder-required code) (accounted id)))) %))
            (update :exceptions into issues)
            (update-in [:additions :input-binding] #(filterv (comp not bindings :id) %))
            (update-in [:additions :input-binding-version] #(filterv (comp not versions :id) %))
            (update :additions #(merge-with into % additions))
            (update-in [:mapping :binding-origins]
                       #(into (into labels (remove (comp bindings val)) %) origins)))))
    plan))


(defn- install-scoped-writers
  [source plan packages with-schema history field-domains forwards reader-history reserved-writers]
  (let [cross-references (into #{} (keep (fn [{:keys [code id]}]
                                           (when (and (= :cross-reference-input code) (not (reserved-writers id))) id)))
                               (:exceptions plan))
        {:keys [addresses additions borrowed-types implicit-members]}
        (scoped/replay source plan cross-references packages with-schema history
                       (:fields field-domains) forwards (:prepared field-domains) reader-history)]
    (if (seq addresses)
      (let [locate (fn [id row]
                     (if-let [[scope path] (addresses id)]
                       (assoc row :scope-path scope :target-path path)
                       row))]
        (-> plan
            (update :exceptions #(filterv (fn [{:keys [code id]}]
                                            (not (and (= :cross-reference-input code) (addresses id)))) %))
            (update-in [:additions :input-binding] #(mapv (fn [row] (locate (:id row) row)) %))
            (update-in [:additions :input-binding-version] #(mapv (fn [row] (locate (:input-binding-id row) row)) %))
            (update :additions #(merge-with into % additions))
            (borrowed/attach implicit-members borrowed-types)
            (update-in [:mapping :binding-origins]
                       #(into {} (map (fn [[[[owner _] _ :as address] id]]
                                        (if-let [[scope path] (addresses id)]
                                          [[[owner scope] path] id]
                                          [address id]))) %))
            (scoped/defer-readers (:input-binding additions))))
      plan)))


(defn- reserve-grouped-writers
  "A local proof cannot establish the enclosing route's argument types.
   Leave grouped writers pending until their callers are checked too."
  [history]
  (when history
    (assoc history ::ordinary-captures/reserved-writers
           (conj inline-secret/guarded-writers theme-create/parent-writer))))


(defn- package-plan
  [source packages field-domains with-schema reader-history reserved-writers]
  (let [structural-aliases (when field-domains (types/structural-aliases field-domains source))
        form-aliases (select-keys structural-aliases annotations/form-parser-fields)
        structural-aliases (apply dissoc structural-aliases annotations/form-parser-fields)
        row-fields (when field-domains (types/function-row-additions field-domains source))
        nominals (when field-domains
                   (merge-with into (types/canonical-nominals field-domains source)
                               (types/canonical-record-domains field-domains (merge-with into source row-fields))))
        inline-records (when field-domains (merge-with into row-fields (types/missing-inline-records field-domains source)))
        canonical (if (or nominals (seq inline-records))
                    (migration/target-snapshot source {:changes nominals :additions inline-records})
                    source)
        list-result (when field-domains (lists/plan source field-domains))
        forwards (forward/claims source with-schema {:lists list-result :domains field-domains})
        aliases (reference-alias/claims source (:prepared field-domains) with-schema)
        history (frames/original-history source forward/history)
        replacements (when field-domains
                       (if history
                         (native-links/claims source field-domains with-schema history)
                         (native-links/installed-claims source field-domains with-schema)))
        plan (-> (migration/plan canonical structural-aliases forwards aliases replacements)
                 (assoc :source-fingerprint (migration/fingerprint source))
                 (update :changes #(merge-with into % nominals))
                 (update :additions #(merge-with into % inline-records))
                 (types/attach-aliases structural-aliases)
                 (types/attach-type-values field-domains source))
        plan (list-plan plan list-result)
        ;; Query bindings can be dependencies of the scoped callback writers.
        plan (query/replay source plan with-schema history)
        plan (annotations/replay source plan field-domains with-schema history)
        plan (annotations/replay-installed-parser source plan with-schema)
        scoped-writers #(install-scoped-writers source % packages with-schema history field-domains forwards reader-history reserved-writers)
        verified (forward/verify-addresses (scoped-writers plan) forwards)
        annotated (annotations/replay source verified field-domains with-schema history)
        request-wrappers (parser-wrappers/replay source annotated with-schema history)
        branch-inputs (annotations/replay-branch-reference
                        source (positional/replay source request-wrappers field-domains with-schema history)
                        field-domains with-schema history)
        response-inputs (annotations/replay-action-response source branch-inputs field-domains with-schema history)
        route-inputs (callback-maps/replay source response-inputs with-schema
                                           (get-in packages [:base-fn-defs :_callback-envelope-value]))
        route-inputs (callback-maps/replay-positional source route-inputs with-schema @reader-history)
        physical (native-links/replay-direct-writers source route-inputs field-domains with-schema)
        ;; Later passes can make an original nested reader available to its writer.
        replayed (if (= (count (:exceptions verified)) (count (:exceptions physical)))
                   physical
                   (scoped-writers physical))
        typed (annotations/replay-form-inputs source replayed field-domains form-aliases with-schema history)
        typed (callback-maps/replay-form-forwarding source replayed typed)
        typed (callback-maps/replay-shared-execute-validation source typed)
        formatted (formatted-writes/replay source typed packages with-schema)
        typed (callback-maps/replay-lexical-forwarding source typed formatted)
        original (reserve-grouped-writers @reader-history)
        typed (branch-chain/replay source typed packages with-schema original)
        typed (if (and packages original)
                (with-schema
                  #(let [trusted (native-links/stored-native-roots packages)
                         callbacks (html/replay source typed (:prepared field-domains) original trusted)
                         closed (html/closed-pages source callbacks original trusted)
                         editor (html/editor-page source closed original trusted)]
                     (html/public-page source editor original trusted
                                       (get-in packages [:base-fn-defs :concat-operand]))))
                typed)
        inherited (inheritance-error/replay source typed with-schema original)]
    (if (and packages original)
      (with-schema
        #(let [trusted (native-links/stored-native-roots packages)
               compared (branch-rows/replay source inherited original trusted)
               decoded (json-readers/replay source compared original trusted)
               annotated (list-returns/replay source decoded field-domains)
               positioned (route-assembly/replay source annotated original trusted)
               defaults (route-assembly/replay-default-responses source positioned original trusted)
               mounted (route-assembly/replay-route-mount source defaults original trusted)
               headers (route-assembly/replay-header-defaults source mounted original trusted)
               shell (route-assembly/replay-application-shell source headers original trusted)
               application (route-assembly/replay-application-backend source shell original)
               transport (transport/replay source application original trusted)
               cache-store (cache-value/replay source transport original trusted)
               server (server-handlers/replay source cache-store original trusted)
               ordinary (ordinary-captures/replay source server original trusted)
               ;; Each formatter must be checked with its refusal records in
               ;; scope. Otherwise its callers acquire separate copies of the
               ;; same result reads and the public formatter loses its input.
               ui-outcomes (ui-operation-results/replay-outcomes source ordinary original trusted)
               ui-results (ui-operation-results/replay source ui-outcomes original trusted)
               ui-inputs (ui-operation-inputs/replay source ui-results original trusted)
               server-request (ui-operation-inputs/replay-server-request source ui-inputs original trusted)
               sidebar (ordinary-captures/replay-sidebar-counts source server-request original trusted)
               named (ordinary-captures/replay-free-argument-names source sidebar original trusted)
               relayed (ordinary-captures/replay-argument-relays source named original trusted)
               row-lookups (ordinary-captures/replay-function-row-lookups source relayed original trusted)
               filters (filter-predicates/replay source row-lookups original)
               effects (run-effects/replay source filters original trusted)
               layout-plan (layout/replay source effects original trusted (:prepared field-domains))
               namespaces (namespace-path/replay source layout-plan original trusted)
               gallery-request (preview-cards/replay-gallery-request source namespaces original trusted)
               graph-routes [(ids/fn-id "app.routes" :api-entities)]
               lexical (lexical-callbacks/replay source gallery-request original trusted graph-routes)
               positional (positional-callbacks/replay source lexical original trusted
                                                       (conj graph-routes
                                                             (ids/fn-id "web.crud" :api-rich-types)
                                                             (ids/fn-id "app.ui-components" :api-editor-configuration-plan)))
               queries (callback-maps/replay-query source positional with-schema
                                                   (get-in packages [:base-fn-defs :_callback-envelope-value]))
               instances (ordinary-captures/replay-service-instances source queries original trusted)
               usages (ordinary-captures/replay-type-usages source instances original trusted)
               validation (ordinary-captures/replay-request-validation source usages original trusted)
               forms (form-captures/replay source validation original trusted)
               lint (inspector/replay source forms original trusted)
               results (execution-inputs/replay source lint original trusted)
               grouped (execution-items/replay source results original)
               dispatched (representations/replay source grouped original trusted)
               dictionaries (execution-items/replay-dictionaries source dispatched original trusted)
               child-rows (execution-items/replay-code-attrs source dictionaries original)
               compatibility (ordinary-captures/replay-compatibility-reason source child-rows original trusted (:prepared field-domains))
               picked (picker/replay source compatibility original)
               private-refs (form-captures/replay-private-references source picked original trusted)
               private-values (form-captures/replay-remaining-private-values source private-refs original trusted)
               refinements (form-captures/replay-refinement-values source private-values original trusted)
               named (form-captures/replay-empty-inputs source refinements original trusted)
               counted (execution-inputs/replay-signed-counts source named original trusted)
               copied (types/attach-record-field-copies source counted)
               resolved (version-resolution/replay source copied original trusted)
               indexed (reference-owners/replay source resolved original trusted)
               owner-queries (reference-owners/replay-query-owner-ids source indexed original)
               target-queries (reference-owners/replay-query-targets source owner-queries original trusted)
               dispatch (parser-wrappers/replay-form-dispatch source target-queries original)
               delete-ports (delete-guards/replay source dispatch original)
               delete-request (callback-maps/replay-delete-request source delete-ports)
               forwarded (callback-maps/replay-branch-forwarding source delete-request)
               trace-inputs (forward/replay-native-reader-paths
                              source forwarded with-schema
                              {:lists list-result :domains field-domains
                               :owners #{(ids/fn-id "app.execution" :execute-trace-rows)}})
               editor-callbacks (positional-callbacks/replay
                                  source trace-inputs original trusted
                                  (conj (mapv (partial ids/fn-id "app.routes")
                                              [:partial-provenance :partial-mismatch-explainer
                                               :partial-type-name-datalist :partial-execute-trace])
                                        (ids/fn-id "app.forms" :slot-type-provenance)))
               search (positional-callbacks/replay-search-cohort source editor-callbacks original trusted)
               searched (if (identical? editor-callbacks search) search
                            (callback-maps/replay source search with-schema
                                                  (get-in packages [:base-fn-defs :_callback-envelope-value])
                                                  #{(ids/fn-id "app.mcp" :mcp-route)}))
               branch-rows (annotations/replay-branch-row-input source searched field-domains with-schema history)
               branch-rows (if (identical? searched branch-rows) searched
                               (->> branch-rows
                                    (branch-rows/replay-renderer-aliases source)
                                    (callback-maps/replay-branch-forwarding source)))
               presentation (inheritance-presentation/replay source branch-rows original trusted)
               preview (rendered-page/replay-ui-preview source presentation original trusted)
               streams (rendered-page/replay-streams source preview original trusted)
               test-index (test-selection/replay-index source streams trusted)
               mcp-returns (execution-inputs/replay-mcp-row-return source test-index trusted (:prepared field-domains))
               defaults (parser-wrappers/replay-mounted-parser-defaults source mcp-returns original trusted)
               mcp-request (parser-wrappers/replay-mcp-request source defaults original)
               mcp-result (ordinary-captures/replay-mcp-result-member source mcp-request original)]
           (forward/replay-checked-native-reader-families source mcp-result with-schema trusted
                                                          {:lists list-result :domains field-domains})))
      (if packages
        (with-schema
          #(let [trusted (native-links/stored-native-roots packages)
                 reserved (conj (into inline-secret/guarded-writers reserved-writers) theme-create/parent-writer)
                 writers (ordinary-captures/replay-immutable source inherited reserved trusted)
                 aliases (alias-families/replay source writers trusted)
                 labels (public-inputs/replay-literal-labels source aliases trusted)]
             (installed-forms/replay source labels trusted)))
        inherited))))


(defn- guarded-origins
  "Guarded calls need their original address before the first transition.
   Leave other operands to the final pass after list rewrites."
  [source plan]
  (let [calls (filter (comp inline-secret/guarded-attempts :ref-fn-id) (:binding-list-item source))]
    (revisions/list-operand-origins {:binding-list-item calls} plan)))


(defn- source-plan
  [source package-names]
  (binding [callbacks/*implementation-calls* (IdentityHashMap.)
            migration/*target-tables* (atom {})]
    (let [packages (when (seq package-names) (loader/load-packages package-names))
          field-domains (when packages (types/package-fields packages source))
          archived-packages (when packages (types/archived-native-packages packages field-domains source))
          archived-domains (if (= archived-packages packages) field-domains (types/package-fields archived-packages source))
          with-schema (scoped/original-schema archived-packages)
          reader-history (scoped/original-revisions source archived-packages)
          reserved (or (when packages (with-schema #(rendered-page/pending-writers source @reader-history))) #{})
          build #(package-plan source archived-packages archived-domains with-schema reader-history %)
          candidate (build reserved)
          ;; If the family cannot be installed atomically, keep the general
          ;; replay available for any writers it can independently prove.
          fallback? (some (fn [{:keys [code id]}] (and (= :cross-reference-input code) (reserved id)))
                          (:exceptions candidate))
          plan (->> (if fallback? (build #{}) candidate)
                    (callback-maps/remove-redundant-callback-projections source)
                    (callback-maps/replay-execution-forwarding source)
                    (callback-maps/compact-selectors source))
          ;; Replay package history only when revisions form a verified graph.
          ;; Keep the structural plan and its unresolved exceptions otherwise.
          plan (if (and field-domains @reader-history)
                 ((scoped/original-schema packages)
                  #(let [original (reserve-grouped-writers @reader-history)
                         trusted (native-links/stored-native-roots packages)
                         versions (registry-semver/replay source plan original field-domains)
                         operands (operand-domains/replay source versions field-domains trusted)
                         dependencies (registry-dependencies/replay source operands original field-domains trusted)
                         calls (registry-dependency-calls/replay source dependencies original trusted)
                         typed (operand-domains/replay source calls field-domains trusted {:graph-arguments? true})
                         updated (registry-update/replay source typed original)
                         attributes (html/replay-omitted-hiccup-attributes source updated original trusted)
                         ports (ordinary-captures/replay-optional-callback-ports
                                 source attributes original with-schema trusted form-captures/public-arguments)
                         recursive (ordinary-captures/replay-recursive-captures source ports original with-schema trusted)
                         installed (registry-install/replay source recursive original with-schema trusted)
                         publish-values (ordinary-captures/replay-reachable-value-captures
                                          source installed original with-schema trusted
                                          [(ids/fn-id "app.registry" :api-packages-publish)])
                         publish-inputs (registry-publish/replay-inputs source publish-values original with-schema trusted)
                         exported (registry-export/replay source publish-inputs original with-schema trusted)
                         previous (registry-publish/replay-previous-inputs source exported original with-schema trusted)
                         json (registry-publish/replay-json-mount source previous original with-schema trusted)
                         panel (registry-publish/replay-panel-mount source json original with-schema trusted)
                         relayed (registry-relays/replay source panel original with-schema trusted)
                         try-values (try-captures/replay source relayed original with-schema trusted
                                                         [(ids/fn-id "app.routes" :api-secrets-root)
                                                          (ids/fn-id "app.routes" :api-secret-delete)
                                                          (ids/fn-id "app.routes" :api-secret-inline-binding)
                                                          (ids/fn-id "app.routes" :api-secret-rotate-value)
                                                          (ids/fn-id "app.routes" :api-secret-binding-rotate)
                                                          (:api-ui-theme-create-template targets/theme)])
                         hub (registry-hub/replay source try-values original with-schema trusted)
                         parsed (query-parser/replay source hub original with-schema trusted)
                         resolved (form-resolver/replay source parsed original with-schema trusted)
                         list-inputs (export-list-inputs/replay source resolved original with-schema trusted)
                         graph-export (whole-export/replay source list-inputs original with-schema trusted)
                         selectors (semver-replay/replay source graph-export original with-schema trusted)
                         imported (registry-import/replay source selectors original with-schema trusted)
                         pulled (registry-hub/replay-pull source imported original with-schema trusted)
                         rendered (rendered-page/replay-closed-callback-literals source pulled original with-schema trusted)
                         paired (paired-lists/replay source rendered original with-schema trusted)
                         forwarded (forwarded-inputs/replay source paired original with-schema trusted)
                         assets (cdn-script/replay source forwarded original with-schema trusted)
                         services (service-indexes/replay source assets original with-schema trusted)
                         resolved (service-indexes/replay-resolver source services original with-schema trusted)
                         popover (service-popover/replay source resolved original with-schema trusted)
                         history-inputs (history-revision/replay source popover original with-schema trusted)
                         branched (branch-inputs/replay source history-inputs original with-schema trusted)
                         imported (registry-import/replay-verified source branched original trusted)
                         inspected (inspector-return/replay source imported original trusted)
                         contacted (rendered-page/replay-contact source inspected original with-schema trusted (:prepared field-domains))
                         history-mounted (history-requests/replay source contacted original with-schema trusted)
                         rollups (usage-rollups/replay source history-mounted original with-schema trusted)
                         optional (usage-optionality/replay source rollups original with-schema trusted)
                         lint-routes (inspector-lint-routes/replay source optional original trusted)
                         secrets (inline-secret/replay source lint-routes original with-schema trusted)
                         lists (list-reprs/replay source secrets original with-schema trusted)
                         rendered (rendered-values/replay source lists original with-schema trusted)
                         commands (inheritance-command/replay source rendered original with-schema trusted)
                         themes (theme-create/replay source commands original with-schema trusted)
                         aliases (verified-aliases/replay source themes original with-schema trusted)
                         requests (request-relays/replay source aliases original with-schema trusted)
                         direct (ordinary-captures/replay-direct-captures source requests original with-schema trusted)
                         queues (queue/replay source direct original with-schema trusted)
                         targets (reference-owners/replay-inherited-targets source queues original with-schema trusted)
                         refined (refinements/replay source targets original with-schema trusted)
                         rooted (root-readers/replay source original with-schema trusted refined)
                         local (verified-aliases/replay-local source rooted original with-schema trusted)
                         shared (callback-maps/remove-redundant-callback-projections source rooted local)
                         revived (delete-guards/replay-revive source shared original with-schema trusted)
                         picker (type-picker/replay source revived original with-schema trusted)
                         results (test-results/replay source picker original trusted)
                         updated (record-updates/replay source results original trusted)
                         branches (branch-popover/replay source updated original with-schema trusted)
                         selectors (inherited-selectors/replay source branches original with-schema trusted)
                         nested (nested-aliases/replay source selectors original with-schema trusted)
                         closed (ordinary-captures/replay-closed source nested original with-schema trusted)
                         routed (routed-writers/replay source closed original with-schema trusted)
                         cleanup (inline-secret/replay-cleanup source routed original with-schema trusted)
                         deleted (inline-secret/replay-delete source cleanup original with-schema trusted)
                         mounted (callback-maps/replay source deleted with-schema
                                                       (get-in packages [:base-fn-defs :_callback-envelope-value])
                                                       #{(ids/fn-id "app.routes" :api-secret-delete)} true)
                         routers (router-inputs/replay source mounted original with-schema trusted)
                         components (component-inputs/replay source routers original with-schema trusted)
                         styles (stylesheet/replay source components original with-schema trusted)
                         reviews (marketplace/replay source styles original with-schema trusted)
                         cards (marketplace-cards/replay source reviews original with-schema trusted)
                         filtered (marketplace-filters/replay source cards original with-schema trusted)
                         uninstalled (uninstall/replay source filtered original with-schema trusted)
                         preview (preview-route/replay source uninstalled original with-schema trusted
                                                       (get-in packages [:base-fn-defs :_callback-envelope-value]))
                         public (public-aliases/replay source preview original with-schema trusted)
                         requests (request-aliases/replay source public original with-schema trusted)
                         shared (shared-readers/replay source requests original with-schema trusted)
                         returned (shared-readers/replay-returned source shared original with-schema trusted)
                         ordered (verified-aliases/replay-order source returned original with-schema trusted)
                         writes (parsed-writes/replay source ordered original with-schema trusted)
                         pages (public-aliases/replay-pages source writes original with-schema trusted)
                         search (positional-callbacks/verify-search source pages original with-schema trusted)
                         commands (command-inputs/replay source search original with-schema trusted)
                         ;; Sort keys can read materialized service rows. Check them after
                         ;; the staged native result and list domains are installed.
                         sorted (with-schema (fn [] (ordinary-captures/replay-sort-captures source commands original trusted)))
                         services (service-calls/replay source sorted original with-schema trusted)
                         typed (typed-aliases/replay source services original with-schema trusted)
                         install (install-step/replay source typed original with-schema trusted)
                         restored (history-restore/replay source install original with-schema trusted)
                         lookups (registry-versions/replay source restored original with-schema trusted)
                         verified (registry-dependencies/verify-input source lookups original with-schema trusted)
                         published (registry-export/replay-panel source verified original with-schema trusted)
                         materialized (registry-update/verify-materialization source published original with-schema trusted (:fields field-domains))
                         pinned (registry-versions/replay-pin source materialized original with-schema trusted)
                         lookup (registry-dependencies/replay-lookup source pinned original with-schema trusted)
                         removed (uninstall/replay-row source lookup original with-schema trusted)
                         exported (registry-export/verify-filters source removed original with-schema trusted)
                         mirrored (registry-mirror/replay source exported original with-schema trusted)
                         listed (function-versions/replay source mirrored original with-schema trusted)
                         failures (recent-failures/replay source listed original with-schema trusted)
                         traces (mcp-trace/replay source failures original with-schema trusted field-domains)
                         descriptors (descriptor-state/replay source traces original with-schema trusted)
                         resolved (registry-remote/replay source descriptors original with-schema trusted)
                         forms (theme-create/replay-presence source resolved original with-schema trusted)
                         results (execution-results/replay source forms original with-schema trusted)
                         branches (form-branch/replay source results original with-schema trusted)
                         items (inheritance-command/verify-item source branches original with-schema trusted)
                         approvals (approval-report/replay source items original with-schema trusted)
                         filtered-ns (namespace-filter/replay source approvals original with-schema trusted)
                         render (form-render/replay source filtered-ns original with-schema trusted)
                         http (http-inputs/replay source render original with-schema trusted)
                         previews (inheritance-command/verify-previews source http original with-schema trusted)
                         retried (retry/replay source previews original with-schema trusted)
                         saved (view-save/replay source retried original with-schema trusted)
                         reported (feedback/replay source saved original with-schema trusted)
                         candidates (candidate-effects/replay source reported original with-schema trusted)
                         layouts (layout-pipeline/replay source candidates original with-schema trusted)
                         csv (usage-csv/replay source layouts original with-schema trusted)
                         members (view-members/replay source csv original with-schema trusted)
                         explorer (view-members/replay-explorer source members original with-schema trusted)
                         auth-page (login/replay source explorer original with-schema trusted)
                         editor (editor-page/replay source auth-page original with-schema trusted)
                         preview (preview-pages/replay source editor original with-schema trusted)
                         catalog (catalog-rows/replay source preview original with-schema trusted)
                         usage (usage-targets/replay source catalog original with-schema trusted)
                         listing (shared-readers/replay-listing source usage original with-schema trusted)
                         cards (marketplace-cards/replay-item source listing)
                         children (public-aliases/replay-closed-children source cards original with-schema trusted)]
                     (component-entries/replay source children original with-schema trusted (:prepared field-domains))))
                 plan)
          plan (scoped/relay-shared-reads plan)
          plan (if (and field-domains @reader-history (empty? (:exceptions plan)))
                 ((scoped/original-schema packages)
                  #(let [trusted (native-links/stored-native-roots packages)
                         projected (public-inputs/replay source plan @reader-history trusted)]
                     (registry-install/replay-shared-installs source projected trusted)))
                 plan)
          plan (if (and packages (package-frames/enabled?))
                 (package-identity/verify-with-packages
                   field-domains
                   (fn []
                     (with-schema #(package-frames/replay source (guarded-origins source plan) (native-links/stored-native-roots packages)
                                                          (get-in packages [:base-fn-defs :concat-operand])))))
                 plan)
          plan (if archived-domains
                 (with-schema #(identity-lists/replay source plan archived-domains (native-links/stored-native-roots packages)))
                 plan)
          collisions (for [[entity rows] (sort-by key (:additions plan))
                           [id _] (sort-by key (filter #(< 1 (val %)) (frequencies (map :id rows))))]
                       {:code :duplicate-migration-addition :entity entity :id id})]
      (scoped/index-final-readers
        (revisions/list-operand-origins source (revisions/align-list-projections source (update plan :exceptions into collisions)))))))


(defn artifact
  "Capture an additive plan. Use the supplied shipped package set to recover
   the original list element declarations behind erased storage types."
  ([source] (artifact source nil))
  ([source {:keys [package-names]}]
   (let [plan (source-plan source package-names)]
     (cond-> {:plan plan :source source
              :target-fingerprint (when (empty? (:exceptions plan))
                                    (migration/fingerprint (migration/target-snapshot source plan)))}
       (seq package-names) (assoc :package-names (vec package-names))))))


(defn encode
  "Safe EDN retains Instant precision; reader evaluation is never enabled."
  [migration-artifact]
  (let [out (StringWriter.)]
    (artifact-edn/write-one! out migration-artifact)
    (str out)))


(defn decode
  [text]
  (artifact-edn/read-one (StringReader. text)))


(defn- check-artifact!
  [{:keys [plan source target-fingerprint package-names]}]
  (when (seq (:exceptions plan))
    (throw (ex-info "Migration has unsupported definitions"
                    {:type :input/migration-incomplete :exceptions (:exceptions plan)})))
  (when-not (and (= :graphden/structured-input-storage-v2 (:format plan))
                 (= (:source-fingerprint plan) (migration/fingerprint source))
                 (= target-fingerprint (migration/fingerprint (migration/target-snapshot source plan)))
                 ;; Regenerate the plan: callers cannot smuggle extra mutations
                 ;; behind checksums that they recomputed themselves.
                 (= plan (source-plan source package-names)))
    (throw (ex-info "Migration artifact failed its source/plan checks"
                    {:type :input/invalid-artifact}))))


(def ^:private addition-order
  [:fn :fn-version :slot :fn-slot :fn-slot-version :input-binding :input-binding-version])


(defn- editable-function-fields
  [plan entity rows & [source]]
  (let [parent-changes (when (= entity :fn)
                         (into (into (or (inspector-lint-routes/verified-writer-parents source plan) #{})
                                     (rendered-values/verified-parents source plan))
                               (keep #(% source plan))
                               [registry-import/verified-parent inspector-return/verified-parent
                                inspector-lint-store/verified-parent service-indexes/verified-parent inline-secret/verified-list-parent]))
        proved (when (seq parent-changes)
                 (into #{} (filter (comp parent-changes :id)) (concat (:fn source) (get-in plan [:changes :fn]))))
        origins (get-in plan [:mapping :return-type-origins])
        handlers (into (get-in plan [:mapping :inferred-nullary-handlers] #{})
                       (get-in plan [:mapping :inferred-request-handlers]))
        retry-step (retry/verified-step source plan)
        request-handler (inspector-lint-routes/verified-request-handler source plan)
        owner (case entity :fn :id :fn-version :fn-id)
        return-ids (case entity
                     :fn (set (keys origins))
                     :fn-version (into #{} (mapcat (comp keys :source-versions)) (vals origins)))]
    (mapv (fn [row]
            (cond-> (assoc (select-keys row [:id :constraint]) :input-type-fn-id (:input-type-fn-id row))
              (contains? proved row) (assoc :parent-ids (:parent-ids row))
              (return-ids (:id row)) (assoc :return-type-fn-id (:return-type-fn-id row))
              (or (handlers (owner row)) (= retry-step (owner row)) (= request-handler (owner row))) (assoc :lambda-params (:lambda-params row)))) rows)))


(defn- write-changes!
  [storage plan changes source]
  ;; PostgreSQL gives every row in one batch the same update columns.
  (doseq [entity [:fn :fn-version :slot]
          :let [rows (get changes entity)
                edits (if (= :slot entity)
                        (mapv #(select-keys % [:id :type-fn-id]) rows)
                        (editable-function-fields plan entity rows source))]
          [_ matching] (group-by (comp set keys) edits)
          batch (partition-all storage-config/*max-batch-size* matching)]
    (sp/update-entities storage entity (vec batch))))


(defn- insert-rows
  "Resolved readers can carry nil placeholders from the other half of a
   versioned entity. Keep ownership on identities and authors on versions."
  [entity rows]
  (let [foreign (case entity
                  (:fn-slot :input-binding) [:author-id :author-label]
                  (:fn-slot-version :input-binding-version) [:org-id]
                  nil)]
    (if foreign
      (mapv (fn [row]
              (when (some #(some? (get row %)) foreign)
                (throw (ex-info "Misplaced version metadata" {:type :input/invalid-row :entity entity})))
              (apply dissoc row foreign)) rows)
      (vec rows))))


(defn- write-plan!
  ([storage plan]
   (write-plan! storage plan (when (some #(get-in plan [:mapping %]) [:registry-adoption :inspector-return :inspector-lint-store :service-resolver])
                               (snapshot storage))))
  ([storage {:keys [changes additions] :as plan} source]
   (doseq [entity addition-order
           rows (partition-all storage-config/*max-batch-size* (get additions entity))]
     (sp/create-entities storage entity (insert-rows entity rows)))
   (write-changes! storage plan changes source)))


(defn- assert-fingerprint!
  [expected actual]
  (when-not (= expected actual)
    (throw (ex-info "Database changed since the migration snapshot"
                    {:type :input/stale-snapshot}))))


(defn- apply-generated!
  [storage {:keys [plan target-fingerprint] :as migration-artifact}]
  (binding [access/*offline?* true]
    (writer/with-write [storage :fn]
                       (let [current (migration/fingerprint (snapshot storage))]
                         (if (= current target-fingerprint)
                           {:status :already-applied}
                           (do
                             (assert-fingerprint! (:source-fingerprint plan) current)
                             (write-plan! storage plan (:source migration-artifact))
                             (resolution/call-with-fresh-memos
                               (fn []
                                 (doseq [branch (sp/query-entities storage :branch {})]
                                   (input-storage/validate-view! (input-storage/read-view storage (:id branch))))))
                             (assert-fingerprint! target-fingerprint (migration/fingerprint (snapshot storage)))
                             {:status :applied}))))))


(defn apply!
  "Apply one checked artifact atomically. Exact target retries are no-ops.
   The writer rechecks the storage fingerprint under its global lock."
  [storage migration-artifact]
  (check-artifact! migration-artifact)
  (apply-generated! storage migration-artifact))


(defn install-stock!
  "Build and install an approved snapshot in one pass. Only the internally
   generated plan reaches the writer. Keep the returned artifact for recovery
   and the receipt and its independent digest for subsequent boots."
  [storage source admission]
  (let [{:keys [receipt] local-artifact :artifact :as installation} (stock/prepare-installation source admission)
        digest (stock/installation-digest receipt)]
    (assoc installation :digest digest :status (:status (apply-generated! storage local-artifact)))))


(defn restore!
  "Exact rehearsal rollback. Refuse to erase any edits made after migration."
  [storage {:keys [plan source target-fingerprint] :as migration-artifact}]
  (check-artifact! migration-artifact)
  (binding [access/*offline?* true]
    (writer/with-write [storage :fn]
                       (assert-fingerprint! target-fingerprint (migration/fingerprint (snapshot storage)))
                       (write-changes! storage plan
                                       (reduce-kv (fn [originals entity rows]
                                                    (let [ids (set (map :id rows))]
                                                      (assoc originals entity (filterv (comp ids :id) (get source entity)))))
                                                  {} (:changes plan))
                                       source)
                       (doseq [entity (reverse addition-order)
                               ids (partition-all storage-config/*max-batch-size* (map :id (get-in plan [:additions entity])))]
                         (sp/delete-entities storage entity (vec ids)))
                       (assert-fingerprint! (:source-fingerprint plan) (migration/fingerprint (snapshot storage)))
                       {:status :restored})))
