(ns graphden.input.offline-package-frames
  "Reuse the routes of an independently approved package conversion.
   Installation IDs and historical events always come from local storage."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.ambient-method :as method]
    [graphden.input.callback-map :as callback-map]
    [graphden.input.compile :as compile]
    [graphden.input.list-builder :as builder]
    [graphden.input.migration :as migration]
    [graphden.input.offline-action-frames :as action-frames]
    [graphden.input.offline-ambient-methods :as ambient-methods]
    [graphden.input.offline-bound-predicates :as bound-predicates]
    [graphden.input.offline-branch-chain :as branch-chain]
    [graphden.input.offline-branch-overrides :as branch-overrides]
    [graphden.input.offline-branch-popover :as branch-popover]
    [graphden.input.offline-callback-maps :as callback-maps]
    [graphden.input.offline-cdn-script :as cdn-script]
    [graphden.input.offline-child-writers :as child-writers]
    [graphden.input.offline-collection-history :as collections]
    [graphden.input.offline-component-inputs :as components]
    [graphden.input.offline-component-update :as component-update]
    [graphden.input.offline-conditional-inputs :as conditional-inputs]
    [graphden.input.offline-conditional-requests :as conditional-requests]
    [graphden.input.offline-constant-readers :as constant-readers]
    [graphden.input.offline-contact :as contact]
    [graphden.input.offline-declared-aliases :as declared]
    [graphden.input.offline-delegates :as delegates]
    [graphden.input.offline-delete-guards :as delete-guards]
    [graphden.input.offline-editor-page :as editor-page]
    [graphden.input.offline-editor-queries :as editor-queries]
    [graphden.input.offline-equality-captures :as equality]
    [graphden.input.offline-execution-history :as execution-history]
    [graphden.input.offline-execution-items :as execution-items]
    [graphden.input.offline-execution-list :as execution-list]
    [graphden.input.offline-execution-results :as execution-results]
    [graphden.input.offline-feedback-inputs :as feedback-inputs]
    [graphden.input.offline-filtered-collections :as filtered]
    [graphden.input.offline-form-aliases :as form-aliases]
    [graphden.input.offline-form-branch :as form-branch]
    [graphden.input.offline-form-captures :as form-captures]
    [graphden.input.offline-form-dispatch :as dispatch]
    [graphden.input.offline-form-records :as form-records]
    [graphden.input.offline-form-resolver-replay :as form-resolver]
    [graphden.input.offline-forwarded-defaults :as forwarded]
    [graphden.input.offline-graph-index :as graph-index]
    [graphden.input.offline-header-paths :as headers]
    [graphden.input.offline-history-requests :as history-requests]
    [graphden.input.offline-html-page :as html-page]
    [graphden.input.offline-http-inputs :as http-inputs]
    [graphden.input.offline-inheritance-command :as inheritance-command]
    [graphden.input.offline-inheritance-intent :as inheritance-intent]
    [graphden.input.offline-inheritance-presentation :as inheritance-presentation]
    [graphden.input.offline-inherited-writers :as inherited-writers]
    [graphden.input.offline-inline-secret :as inline-secret]
    [graphden.input.offline-inspector :as inspector-lint]
    [graphden.input.offline-inspector-actions :as inspector-actions]
    [graphden.input.offline-inspector-arguments :as inspector]
    [graphden.input.offline-install-worklist :as install-worklist]
    [graphden.input.offline-installed-exports :as exports]
    [graphden.input.offline-installed-filters :as filters]
    [graphden.input.offline-installed-forms :as forms]
    [graphden.input.offline-layout :as layout]
    [graphden.input.offline-layout-pipeline :as layout-pipeline]
    [graphden.input.offline-marketplace-cards :as cards]
    [graphden.input.offline-marketplace-items :as marketplace-items]
    [graphden.input.offline-marketplace-readers :as marketplace-readers]
    [graphden.input.offline-mcp-diff :as mcp-diff]
    [graphden.input.offline-mcp-route :as mcp-route]
    [graphden.input.offline-mcp-upsert :as mcp-upsert]
    [graphden.input.offline-method-captures :as method-captures]
    [graphden.input.offline-method-queries :as method-queries]
    [graphden.input.offline-method-readers :as method-readers]
    [graphden.input.offline-mismatch :as mismatch]
    [graphden.input.offline-namespace-path :as namespace-path]
    [graphden.input.offline-native-links :as native-links]
    [graphden.input.offline-native-readers :as native-readers]
    [graphden.input.offline-native-returns :as native-returns]
    [graphden.input.offline-nested-aliases :as nested-aliases]
    [graphden.input.offline-nullable-types :as nullable-types]
    [graphden.input.offline-operand-readers :as operand-readers]
    [graphden.input.offline-optional-routes :as optional-routes]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-paired-lists :as paired-lists]
    [graphden.input.offline-positional-callbacks :as positional-callbacks]
    [graphden.input.offline-preview-cards :as preview-cards]
    [graphden.input.offline-preview-errors :as preview-errors]
    [graphden.input.offline-preview-pages :as preview-pages]
    [graphden.input.offline-preview-route :as preview-route]
    [graphden.input.offline-public-inputs :as public]
    [graphden.input.offline-public-readers :as public-readers]
    [graphden.input.offline-publication-inputs :as publication]
    [graphden.input.offline-query :as query]
    [graphden.input.offline-query-parser :as query-parser]
    [graphden.input.offline-reader-history :as reader-history]
    [graphden.input.offline-recent-failures :as recent-failures]
    [graphden.input.offline-record-renderer :as record-renderer]
    [graphden.input.offline-record-updates :as record-updates]
    [graphden.input.offline-reference-owners :as reference-owners]
    [graphden.input.offline-refinements :as refinements]
    [graphden.input.offline-registry-dependencies :as dependencies]
    [graphden.input.offline-registry-forks :as forks]
    [graphden.input.offline-registry-hub :as hub]
    [graphden.input.offline-registry-panels :as panels]
    [graphden.input.offline-registry-publish :as publish]
    [graphden.input.offline-registry-pull :as registry-pull]
    [graphden.input.offline-registry-remote :as registry-remote]
    [graphden.input.offline-registry-semver :as semver]
    [graphden.input.offline-registry-semver-replay :as selector-replay]
    [graphden.input.offline-registry-update :as registry-update]
    [graphden.input.offline-registry-update-inputs :as registry-update-inputs]
    [graphden.input.offline-registry-versions :as registry-versions]
    [graphden.input.offline-rendered-page :as rendered-page]
    [graphden.input.offline-reordered-inputs :as reordered]
    [graphden.input.offline-representation-dispatch :as representations]
    [graphden.input.offline-request-readers :as request-readers]
    [graphden.input.offline-response-domains :as response-domains]
    [graphden.input.offline-retry :as retry]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-router-inputs :as router]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-secret-commands :as secret-commands]
    [graphden.input.offline-server-handlers :as server-handlers]
    [graphden.input.offline-service-calls :as service-calls]
    [graphden.input.offline-service-indexes :as service-indexes]
    [graphden.input.offline-service-popover :as service-popover]
    [graphden.input.offline-stylesheet :as stylesheet]
    [graphden.input.offline-test-selection :as selection]
    [graphden.input.offline-theme-create :as theme-create]
    [graphden.input.offline-transport :as transport]
    [graphden.input.offline-try-captures :as attempts]
    [graphden.input.offline-type-picker :as type-picker]
    [graphden.input.offline-usage-rollups :as usage-rollups]
    [graphden.input.offline-usage-rows :as usage-rows]
    [graphden.input.offline-validation-inputs :as validation-inputs]
    [graphden.input.offline-value-form :as value-form]
    [graphden.input.offline-version-resolution :as versions]
    [graphden.input.offline-view-members :as view-members]
    [graphden.input.offline-view-save :as view-save]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.stored-route-scopes :as scopes]
    [graphden.packages.records.field-history :as history]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as records]
    [graphden.types.core :as types]
    [graphden.types.field-receipt :as receipt]
    [graphden.util.ns-path :as path]))


(def ^:private ^:dynamic *reference* nil)


(defn enabled?
  []
  (some? *reference*))


(defn with-reference
  "Run planning, replay verification or rollback against the same approved
   package pair. Supply both pins independently of the migration artifact.
   Nothing in the artifact can select a reference or override either pin."
  [before image {:keys [source-fingerprint image-fingerprint]} f]
  (when-not (and (string? source-fingerprint) (string? image-fingerprint)
                 (= source-fingerprint (migration/fingerprint before))
                 (= image-fingerprint (migration/fingerprint image)))
    (throw (ex-info "Package reference mismatch" {:type :input/reference-mismatch})))
  (binding [*reference* {:before before :image image
                         :pins {:source-fingerprint source-fingerprint :image-fingerprint image-fingerprint}}]
    (f)))


(defn- payload
  [row]
  (when row
    (into {} (remove (comp nil? val)) (dissoc row :author-id :author-label :description))))


(defn- ordered
  [rows]
  (mapv payload (sort-by :id rows)))


(defn- local-frames
  [graph namespaces]
  (let [paths (path/path-map namespaces)
        slots (into {} (map (juxt :id identity)) (:slot graph))
        members (group-by :fn-id (:fn-slot graph))
        bindings (group-by :fn-id (:binding graph))
        items (group-by :binding-id (:binding-list-item graph))]
    (into {}
          (keep (fn [{:keys [id namespace-id org-id] :as row}]
                  (when (and (nil? org-id) (paths namespace-id))
                    (let [fields (members id)
                          edges (bindings id)]
                      [id [(assoc (payload row) :namespace-id (paths namespace-id))
                           (ordered fields) (ordered (map #(slots (:slot-id %)) fields))
                           (ordered edges) (ordered (mapcat #(items (:id %)) edges))]]))))
          (:fn graph))))


(defn- contract
  [{:keys [fns fields members bindings]} id]
  (let [row (fns id)
        input (:input-type-fn-id row)
        ports (members input)]
    [(dissoc (payload row) :namespace-id) (payload (fns input))
     (ordered ports) (ordered (map #(fields (:slot-id %)) ports)) (ordered (bindings id))]))


(defn- route?
  [row]
  (let [keys-found (set (keys (payload row)))
        common #{:id :fn-id :scope-path :target-path :value-present :public-root}]
    (and (seq (:scope-path row)) (false? (:value-present row)) (nil? (:org-id row))
         (case (:expression-kind row)
           "projection" (every? (into common [:projection-scope-path :projection-path :expression-kind]) keys-found)
           nil (and (true? (:public-root row)) (string? (:public-name row)) (every? (conj common :public-name) keys-found))
           false))))


(defn- empty-annotation?
  "An identity with no expression or metadata cannot occupy a declared
   input. Preserve the row and its history, including its original address."
  [index owner row]
  (let [[field] (:target-path row)
        input (get-in index [:fns owner :input-type-fn-id])]
    (and (uuid? field) (uuid? (:id row)) (nil? (:description row))
         (= {:id (:id row) :fn-id owner :scope-path [] :target-path [field] :value-present false}
            (payload row))
         (get-in index [:fields field])
         (some #(= field (:slot-id %)) (get-in index [:members input])))))


(defn- same-nested-call?
  "Compare the rows visible to a nested invocation. The original owner
   still needs its full contract when invoked as the root."
  [stock trial id]
  (let [hidden? #(and (= id (:fn-id %)) (true? (:public-root %)) (route? %))
        visible (fn [index]
                  (let [ignore? #(or (hidden? %) (empty-annotation? index id %))]
                    (contract (update-in index [:bindings id] (partial remove ignore?)) id)))]
    (and (get-in stock [:fns id]) (get-in trial [:fns id])
         (migration/same-edn? (visible stock) (visible trial)))))


(defn- constant-data?
  [template value]
  (and (if (vector? template)
         (vector? value)
         (and (map? template) (map? value) (= (set (keys template)) (set (keys value)))))
       (every? (fn [item]
                 (or (nil? item) (boolean? item) (string? item) (integer? item) (vector? item)
                     (and (map? item) (every? #(or (keyword? %) (string? %)) (keys item)))))
               (tree-seq coll? #(if (map? %) (vals %) (seq %)) value))))


(defn- text-vector-result?
  "A narrower release result is safe only for a closed sequence of
   strings at every stored revision. Leave the local signature intact."
  [{:keys [stock histories root]} trial id versions]
  (let [local (get-in trial [:fns id :return-type-fn-id])
        result (get-in stock [:fns id :return-type-fn-id])
        birth (revisions/single-root-event root (get-in histories [:fn id]))]
    (and (= local (ids/primitive-fn-id :sequence) (:return-type-fn-id birth))
         (= id (:fn-id birth)) (uuid? result)
         (= {:id result :parent-ids [] :element-fn-id (ids/primitive-fn-id :text)}
            (payload (get-in stock [:fns result])))
         (every? #(and (vector? (:value %)) (every? string? (:value %))) versions)
         (migration/same-edn? (contract stock id)
                              (contract (assoc-in trial [:fns id :return-type-fn-id] result) id)))))


(defn- local-constant?
  "A closed constant may carry different local data. Only reuse callers'
   routes when every local value and version survives unchanged."
  [{:keys [stock installed histories projected root] :as ctx} trial id]
  (let [base (ids/fn-id "core.logic" :const)
        port (ids/slot-id base :value)
        [owner members fields [writer :as rows] items] (get installed id)
        key (:id writer)
        versions (get projected key)
        expected {:id key :fn-id id :slot-id port :value-present true}
        local (migration/path-binding {} writer false)
        pinned (first (get-in stock [:bindings id]))
        data? (partial constant-data? (:value pinned))]
    (and (= [base] (:parent-ids owner)) (= id (:id owner)) (uuid? key)
         (empty? members) (empty? fields) (empty? items) (= 1 (count rows))
         (= expected (dissoc writer :value))
         (data? (:value writer)) (data? (:value pinned))
         (migration/same-edn? [local] (ordered (get-in trial [:bindings id])))
         (or (migration/same-edn? (contract stock id)
                                  (contract (assoc-in trial [:bindings id] [(assoc local :value (:value pinned))]) id))
             (text-vector-result? ctx trial id versions))
         (seq versions)
         (every? #(and (= root (:branch-id %)) (:created-at %) (data? (:value %))
                       (= (dissoc local :id :value)
                          (dissoc (payload %) :input-binding-id :id :created-at :branch-id :change-id :change-revision :value))) versions)
         (migration/same-edn? (:value writer) (:value (last (sort-by :created-at versions))))
         (migration/same-edn? (sort-by :id (map #(migration/path-binding {} % true) (get-in histories [:binding key])))
                              (sort-by :id versions)))))


(defn- retained-reference
  "Prove the two legacy slot IDs name the same converted call. Both
   packages must already agree on the complete structured destination."
  [{:keys [installed original graph histories projected root origins]} local pinned]
  (let [{:keys [fn-id target-path id ref-fn-id]} local
        source (revisions/single-root-event root (get-in histories [:binding id]))
        event (revisions/single-root-event root (get projected id))
        find-row (fn [frames edge] (some #(when (= edge (:id %)) %) (get-in frames [fn-id 3])))
        before (find-row installed id)
        expected (find-row original (:id pinned))
        slot (:slot-id before)
        other (:slot-id expected)
        label (get-in graph [:slot-map slot :name])]
    (when (and source event (uuid? ref-fn-id) (uuid? slot) (uuid? other)
               (string? label) (= label (get-in graph [:slot-map other :name]))
               (or (= [slot] target-path) (= [other] target-path))
               (= id (:binding-id source) (ids/binding-id fn-id slot) (get origins [[fn-id []] target-path]))
               (= (:id pinned) (ids/binding-id fn-id other))
               (= ref-fn-id (:ref-fn-id before)) (not (:value-present before))
               (migration/same-edn? before (assoc expected :id id :slot-id slot))
               (migration/same-edn? (installed fn-id)
                                    (update (original fn-id) 3
                                            #(ordered (replace {expected before} %))))
               (migration/same-edn? before (-> (payload source)
                                               (dissoc :binding-id :branch-id :created-at :change-id :change-revision)
                                               (assoc :id id)))
               (migration/same-edn? event (assoc (migration/path-binding {} source true) :target-path target-path))
               (migration/same-edn? (payload local) (assoc (payload pinned) :id id))
               (not (get projected (:id pinned)))
               (not (get-in histories [:binding (:id pinned)]))
               (not (get-in histories [:item (:id pinned)])))
      [(:id pinned) id])))


(defn- align-references
  "Only translate the comparison index. Keep authored writers, versions
   and their addresses in the local plan untouched."
  [{:keys [target stock] :as ctx}]
  (let [missing (fn [from to]
                  (group-by #(dissoc (payload %) :id)
                            (filter #(and (= "ref" (:expression-kind %)) (= [] (:scope-path %))
                                          (nil? (:org-id %)) (nil? (:resolver-fn-id %))
                                          (not (get-in to [:by-id (:id %)])))
                                    (vals (:by-id from)))))
        local (missing target stock)
        ids (into {} (keep (fn [[shape [row & duplicates]]]
                             (let [[candidate & extra] (local shape)]
                               (when (and candidate (empty? duplicates) (empty? extra))
                                 (retained-reference ctx candidate row)))))
                  (missing stock target))
        translate #(get ids % %)
        steps #(mapv translate %)
        align (fn [row]
                (cond-> row
                  (ids (:id row)) (update :id translate)
                  (some ids (:scope-path row)) (update :scope-path steps)
                  (some ids (:projection-scope-path row)) (update :projection-scope-path steps)))]
    (if (empty? ids)
      ctx
      (let [rows (mapv align (vals (:by-id stock)))]
        (assoc ctx
               :original (reduce (fn [frames id]
                                   (let [owner (get-in target [:by-id id :fn-id])]
                                     (assoc frames owner (get-in ctx [:installed owner]))))
                                 (:original ctx) (vals ids))
               :stock (assoc stock :bindings (group-by :fn-id rows)
                             :by-id (into {} (map (juxt :id identity)) rows)))))))


(defn- aligned-stock
  "Compare a synthetic projection at its local ID only when both plans
   have exactly one identical route and neither ID was ever authored."
  [{:keys [stock target histories root projected]}]
  (let [steps (into #{} (mapcat #(concat (:scope-path %) (:projection-scope-path %)))
                    (concat (vals (:by-id target)) (vals (:by-id stock))))
        generated? #(and (= "projection" (:expression-kind %)) (route? %)
                         (uuid? (:id %)) (not (steps (:id %)))
                         (not (get-in histories [:item (:id %)]))
                         (not (get-in histories [:binding (:id %)])))
        key-of #(dissoc (payload %) :id)
        local (group-by key-of (filter #(and (generated? %) (not (get-in stock [:by-id (:id %)])))
                                       (vals (:by-id target))))
        missing (filter #(and (generated? %) (not (get-in target [:by-id (:id %)]))) (vals (:by-id stock)))]
    (reduce (fn [index [shape [row & duplicates]]]
              (let [[candidate & more] (local shape)
                    id (:id candidate)
                    event (revisions/single-root-event root (projected id))]
                (if (and candidate (empty? duplicates) (empty? more) event
                         (= id (:input-binding-id event)) (not (projected (:id row)))
                         (migration/same-edn? (key-of candidate) (key-of row))
                         (migration/same-edn? shape (dissoc (payload event) :id :input-binding-id :branch-id
                                                            :created-at :change-id :change-revision)))
                  (let [aligned (assoc row :id id)]
                    (-> index
                        (update :by-id #(assoc (dissoc % (:id row)) id aligned))
                        (update-in [:bindings (:fn-id row)]
                                   #(mapv (fn [edge] (if (= (:id row) (:id edge)) aligned edge)) %))))
                  index)))
            stock (group-by key-of missing))))


(defn- parameter-event
  "A newly parameterized function can acquire nested reads at the birth
   of its first writer in that same change. Never backdate a public port."
  [{:keys [root histories]} [owner _ fields bindings] routes]
  (let [events (get-in histories [:fn (:id owner)])
        [before after] (sort-by :created-at events)
        params (:lambda-params owner)
        writers (into {} (map (fn [{:keys [id]}]
                                [id (revisions/single-root-event root (get-in histories [:binding id]))])) bindings)
        stamp (juxt :change-id :change-revision)]
    (when (and (= 2 (count events)) (nil? (:lambda-params before))
               (seq params) (= params (:lambda-params after))
               (every? (set (map :name fields)) params)
               (uuid? (:change-id after)) (seq routes)
               (revisions/historical-function root [before (assoc after :lambda-params (:lambda-params before))])
               (every? (fn [route]
                         (let [writer (writers (first (:scope-path route)))]
                           (and writer (= (stamp after) (stamp writer))
                                (= (class (:created-at writer)) (class (:created-at after)))
                                (not (neg? (compare (:created-at writer) (:created-at after))))))) routes))
      after)))


(defn- public-label-birth
  "An output annotation can change independently of a public name.
   Retain each local result declaration and check it again at compilation."
  [{:keys [root target verified-ancestor? check-outputs?]} owner events routes]
  (when (and (every? #(or (nil? (:return-type-fn-id %)) (get-in target [:fns (:return-type-fn-id %)])) events)
             (revisions/historical-function root (mapv #(assoc % :return-type-fn-id nil) events))
             (or check-outputs? (and (seq routes) (every? :public-root routes))
                 (and verified-ancestor? (verified-ancestor? (:id owner)))))
    (let [timeline (sort-by :created-at events)]
      (when (= (:return-type-fn-id owner) (:return-type-fn-id (last timeline)))
        (first timeline)))))


(defn- latest-label-reference
  "Labels and nested readers belong to the current reference. Require
   an exact copy of every event and date each read from the latest target."
  [{:keys [root projected target current-projections? empty-tag-children?]} kind {:keys [id ref-fn-id]} events routes]
  (when (and (#{:binding :item} kind) (next events) (seq routes)
             (or (every? #(and (:public-root %) (nil? (:expression-kind %))) routes)
                 (and (= kind :binding) current-projections?
                      (every? #(and (= "projection" (:expression-kind %))
                                    (= [] (:projection-scope-path %)) (route? %)) routes)
                      (migration/same-edn? (sort-by :id (map #(migration/path-binding {} % true) events))
                                           (sort-by :id (projected id))))
                 (and (= kind :item) empty-tag-children?
                      (every? #(and (= id (peek (:scope-path %))) (= "value" (:expression-kind %))
                                    (:value-present %) (= [] (:value %))
                                    (= [(ids/slot-id (ids/fn-id "web.html" :hiccup) :children)] (:target-path %))) routes))
                 (and (= kind :item) (some #{id} (mapcat :scope-path routes))
                      (every? #(and (= "projection" (:expression-kind %))
                                    (= [] (:projection-scope-path %)) (route? %)) routes))))
    (let [versions (projected id)
          key-field (if (= kind :item) :item-id :binding-id)
          varying [:id :created-at :author-id :author-label :ref-fn-id :change-id :change-revision]
          stamp (apply juxt varying)
          stable? (fn [rows] (apply = (map #(apply dissoc % varying) rows)))]
      (when (and (= (count events) (count versions) (count (set (map :id events)))
                    (count (set (map :created-at events))))
                 (every? #(and (revisions/single-root-event root [%]) (uuid? (:ref-fn-id %))) (concat events versions))
                 (apply = (map (comp class :created-at) events))
                 (every? #(= id (key-field %)) events)
                 (every? #(and (= id (:input-binding-id %)) (= "ref" (:expression-kind %))) versions)
                 (stable? events) (stable? versions)
                 (= (set (map stamp events)) (set (map stamp versions))))
        (let [current (last (sort-by :created-at versions))]
          (when (= ref-fn-id (:ref-fn-id current) (get-in target [:by-id id :ref-fn-id]))
            current))))))


(defn- sealed-reference
  "A later seal can leave every earlier operand on the same constructor.
   Verify the complete set of item dates before using its first reference."
  [{:keys [root histories target projected]} {:keys [id list-append list-closed]} events items]
  (when (and list-append list-closed (= 2 (count events)))
    (let [operands (filter #(= id (:binding-id %)) items)
          versions (projected id)
          constructor (get-in target [:by-id id :ref-fn-id])
          born? (fn [item]
                  (let [event (revisions/single-root-event root (get-in histories [:item (:id item)]))]
                    (revisions/sealed-append-birth root events versions constructor event)))]
      (when (and (seq operands)
                 (apply = (map #(dissoc % :id :created-at :author-id :author-label :list-closed) events))
                 (every? born? operands))
        (first (sort-by :created-at versions))))))


(defn- projected-item-version
  [builder path {:keys [item-id ref-fn-id] :as event}]
  (cond-> (-> (dissoc event :item-id :binding-id :position :literal)
              (assoc :input-binding-id item-id :fn-id builder :scope-path [] :target-path path))
    ref-fn-id (dissoc :value)
    ref-fn-id (assoc :expression-kind "ref" :value-present false)
    (nil? ref-fn-id) (dissoc :ref-fn-id)
    (nil? ref-fn-id) (assoc :expression-kind "value" :value-present true)))


(defn- literal-item-event
  "A list literal beside a projected operand can change between versions.
   Require a lossless history at the same position and the pinned current
   value. No route can traverse the literal itself."
  [{:keys [root projected target stock current-projections?]} {:keys [id binding-id position value]} events routes]
  (when (and current-projections? (next events) (seq routes) (nat-int? position)
             (or (keyword? value) (string? value))
             (not-any? #{id} (mapcat #(concat (:scope-path %) (:projection-scope-path %)) routes))
             (every? #(and (= id (:item-id %)) (= binding-id (:binding-id %)) (= position (:position %))
                           (nil? (:ref-fn-id %)) (nil? (:literal %)) (= (class value) (class (:value %)))
                           (revisions/single-root-event root [%])) events)
             (= (count events) (count (set (map :created-at events))) (count (set (map :id events))))
             (apply = (map (comp class :created-at) events)))
    (let [builder (get-in target [:by-id binding-id :ref-fn-id])
          row (get-in target [:by-id id])
          path (:target-path row)
          emit (partial projected-item-version builder path)
          latest (last (sort-by :created-at events))]
      (when (and (uuid? builder) (= 1 (count path)) (uuid? (first path))
                 (= {:id id :fn-id builder :scope-path [] :target-path path
                     :expression-kind "value" :value-present true :value value}
                    (payload row) (payload (get-in stock [:by-id id])))
                 (= value (:value latest))
                 (migration/same-edn? (sort-by :id (map emit events)) (sort-by :id (projected id))))
        latest))))


(defn- moved-input
  "A newly introduced writer can use the order established by its own
   installation. Earlier calls and their memberships remain untouched."
  [{:keys [root histories]} member versions bindings]
  (when-let [event (revisions/installed-position root versions)]
    (let [stamp (juxt :change-id :change-revision :author-id :author-label)]
      (when (and (= (:id member) (:fn-slot-id event))
                 (= (mapv member [:fn-id :slot-id :position]) (mapv event [:fn-id :slot-id :position]))
                 (seq bindings)
                 (every? (fn [row]
                           (when-let [writer (revisions/single-root-event root (get-in histories [:binding (:id row)]))]
                             (and (= (:id row) (:binding-id writer)) (= (:fn-id member) (:fn-id writer))
                                  (= (stamp event) (stamp writer))))) bindings))
        event))))


(defn- effect-declaration-birth
  "An effect declaration does not move an input. Keep the actual first
   version and recheck the signature with each stored declaration."
  [root owner events]
  (when (and (next events) (every? #(= (:id owner) (:fn-id %)) events)
             (revisions/historical-function root (mapv #(dissoc % :expects-effects) events)))
    (let [timeline (sort-by :created-at events)]
      (when (= (:expects-effects owner) (:expects-effects (last timeline)))
        (first timeline)))))


(defn- original-events
  [{:keys [root histories] :as ctx} [owner members _ bindings items :as frame] routes]
  (let [events (into [] (mapcat (fn [[kind rows]]
                                  (map #(let [events (get-in histories [kind (:id %)])]
                                          (or (revisions/single-root-event root events)
                                              (when (and (= :binding kind) (= (:id %) (::writer ctx)))
                                                (::writer-birth ctx))
                                              (when (= :fn-slot kind) (moved-input ctx % events bindings))
                                              (latest-label-reference ctx kind % events routes)
                                              (when (= :item kind)
                                                (or (get-in ctx [::promoted-items (:id %) :reader-event])
                                                    (literal-item-event ctx % events routes)))
                                              (when (= :binding kind) (sealed-reference ctx % events items))
                                              (when (= :fn kind)
                                                (or (when (= (:id owner) (get-in ctx [:projection-birth :fn-id]))
                                                      (:projection-birth ctx))
                                                    (revisions/historical-function root events)
                                                    (effect-declaration-birth root owner events)
                                                    (public-label-birth ctx owner events routes)
                                                    (parameter-event ctx frame routes))))) rows)))
                     [[:fn [owner]] [:fn-slot members] [:binding bindings] [:item items]])]
    (when (every? some? events) events)))


(defn- same-rows?
  [expected current]
  (let [by-id (into {} (map (juxt :id identity)) expected)]
    (every? #(migration/same-edn? (payload %) (payload (by-id (:id %)))) current)))


(defn- member?
  [row]
  (and (nil? (:input-default row)) (nil? (:org-id row))
       (every? #{:id :fn-id :slot-id :position} (keys (payload row)))))


(defn- route-stamp
  [events steps births row]
  (let [field (first (if (and (:type-override-fn-id row) (empty? (:scope-path row)))
                       (:target-path row)
                       (:projection-path row)))
        source (when (empty? (:projection-scope-path row)) (some #(when (= field (:slot-id %)) %) events))
        path (concat (:scope-path row) (:projection-scope-path row))]
    (last (sort-by (juxt :created-at :id) (cons (or (get births field) source (first events)) (map steps path))))))


(defn- inherited-source?
  "An inherited field can remain public while the local alias receives
   its value. Check the inherited membership and both addresses before
   moving the original annotation onto that alias."
  [{:keys [origins target root member-events]} {:keys [fn-id target-path id]} field event]
  (let [input (get-in target [:fns fn-id :input-type-fn-id])
        [member & others] (filter #(= target-path [(:slot-id %)]) (get-in target [:members input]))
        source (revisions/single-root-event root (get member-events (:id member)))]
    (and source (empty? others) (uuid? input)
         (= input (:fn-id source)) (= target-path [(:slot-id source)])
         (= (class (:created-at source)) (class (:created-at event)))
         (not (pos? (compare (:created-at source) (:created-at event))))
         (= id (get origins [[fn-id []] target-path]))
         (not (contains? origins [[fn-id []] [field]]))
         (not-any? #(and (= [] (:scope-path %)) (= [field] (:target-path %))) (get-in target [:bindings fn-id])))))


(defn- direct-route
  "A previously open port and its typed alias share one value. Both must
   already exist at the exact event where this local declaration was born."
  [{:keys [target root histories projected installed] :as ctx} {:keys [id fn-id target-path] :as row} expected]
  (let [inherited? (= target-path (:projection-path expected))
        [field & more] (if inherited? (:target-path expected) (:projection-path expected))
        port (get-in target [:fields field])
        [member & others] (filter #(= field (:slot-id %)) (second (installed fn-id)))
        birth (revisions/single-root-event root (get-in histories [:fn-slot (:id member)]))
        event (revisions/single-root-event root (projected id))
        original (revisions/single-root-event root (get-in histories [:binding id]))
        projection (cond-> {:expression-kind "projection" :projection-scope-path [] :projection-path [field]}
                     inherited? (assoc :target-path [field] :projection-path target-path))]
    (when (and field (empty? more) member (empty? others) birth event original
               (= [(:source-slot-id port)] target-path [(:slot-id original)])
               (= id (:binding-id original) (:input-binding-id event))
               (= fn-id (:fn-id original) (:fn-id birth) (:fn-id event))
               (= field (:slot-id birth))
               (or (not inherited?)
                   (and (uuid? (:type-override-fn-id row))
                        (inherited-source? ctx row field event)))
               (= (class (:created-at birth)) (class (:created-at event)))
               (not (pos? (compare (:created-at birth) (:created-at event))))
               (= [] (:scope-path row)) (false? (:value-present row))
               (not-any? row [:expression-kind :value :ref-fn-id :resolver-fn-id :public-name])
               (or (nil? (:type-override-fn-id row)) (= (:type-override-fn-id row) (:type-fn-id port)))
               (migration/same-edn? (migration/path-binding {} original true) event)
               (migration/same-edn? (payload (merge row projection)) (payload expected)))
      [id projection])))


(defn- alias-step?
  [{:keys [target stock root histories]} birth via [edge step]]
  (and step (= edge (:input-binding-id step)) (not= edge (:input-binding-id birth))
       (= "ref" (:expression-kind step)) (uuid? (:ref-fn-id step))
       (= (:ref-fn-id step) (get-in target [:by-id edge :ref-fn-id]))
       (migration/same-edn? (payload (get-in target [:by-id edge]))
                            (payload (get-in stock [:by-id edge])))
       (= (class (:created-at birth)) (class (:created-at step)))
       (or (not (pos? (compare (:created-at step) (:created-at birth))))
           (let [item (revisions/single-root-event root (get-in histories [:item edge]))
                 stamp (juxt :change-id :change-revision :author-id :author-label)]
             (and item (= edge (peek via) (:item-id item))
                  (= (peek (pop via)) (:binding-id item)) (uuid? (:binding-id item))
                  (= (:ref-fn-id step) (:ref-fn-id item))
                  (= (:created-at step) (:created-at item))
                  (= (stamp birth) (stamp step) (stamp item)))))))


(defn- nested-alias
  "An open declaration can feed its original field through a nested
   invocation. Keep the first version if a list item appeared later."
  [{:keys [target stock root projected origins] :as ctx} {:keys [fn-id id target-path] :as row}]
  (let [desired (get-in stock [:by-id id])
        via (:scope-path desired)]
    (when (and (nil? (:expression-kind row)) (= "projection" (:expression-kind desired))
               (vector? via) (seq via) (= target-path (:target-path desired))
               (= id (get origins [[fn-id []] target-path]))
               (not (contains? origins [[fn-id via] target-path]))
               (not-any? #(and (= via (:scope-path %)) (= target-path (:target-path %))) (get-in target [:bindings fn-id])))
      (when-let [[_ edit] (direct-route ctx row (assoc desired :scope-path []))]
        (let [birth (first (projected id))
              steps (mapv #(revisions/single-root-event root (projected %)) via)
              last-step (peek steps)]
          (when (every? (partial alias-step? ctx birth via) (map vector via steps))
            (let [edit (assoc edit :scope-path via)]
              {:id id :edit edit
               :transition (when (pos? (compare (:created-at last-step) (:created-at birth)))
                             (ordinary/projection-version last-step (merge (dissoc row :author-id :author-label) edit)))})))))))


(defn- typed-alias?
  [source field writer]
  (let [type-id (:type-override-fn-id writer)]
    (and (uuid? type-id) (= type-id (:type-fn-id source))
         (false? (:value-present writer)) (nil? (:ref-fn-id writer))
         (string? (:name field)) (not= (:id field) (:source-slot-id source))
         (migration/same-edn? (assoc (payload source) :id (:id field) :name (:name field) :source-slot-id (:id source))
                              (payload field)))))


(defn- native-port
  [{:keys [root target projected histories member-events origins inherited-slot]} input
   {:keys [id fn-id target-path] :as row} expected]
  (let [[old] target-path
        [dest] (:target-path expected)
        fields (:fields target)
        ports (get-in target [:members input])
        original (revisions/single-root-event root (get-in histories [:binding id]))
        matches (filter (fn [{:keys [slot-id]}]
                          (let [source (fields old) field (fields slot-id)]
                            (or (= (:name source) (:name field)) (typed-alias? source field original)))) ports)
        member (first matches)
        birth (revisions/single-root-event root (get member-events (:id member)))
        event (revisions/single-root-event root (projected id))
        edit {:target-path [dest]}]
    (when (and event original birth (uuid? dest) (not= old dest)
               (= [] (:scope-path row)) (= [old] target-path [(:slot-id original)])
               (= id (:binding-id original) (:input-binding-id event))
               (= fn-id (:fn-id original) (:fn-id event))
               (string? (:name (fields old))) (not-any? :org-id [row (fields old) (fields dest) member])
               (= 1 (count matches)) (= input (:fn-id birth)) (= dest (:slot-id member) (:slot-id birth))
               (= (class (:created-at birth)) (class (:created-at event)))
               (or (= dest inherited-slot) (not (pos? (compare (:created-at birth) (:created-at event)))))
               (= id (get origins [[fn-id []] [old]])) (not (contains? origins [[fn-id []] [dest]]))
               (not-any? #(and (= [] (:scope-path %)) (= [dest] (:target-path %))) (get-in target [:bindings fn-id]))
               (migration/same-edn? (migration/path-binding {} original true) event)
               (migration/same-edn? (payload (merge row edit)) (payload expected)))
      [id edit])))


(defn- original-item?
  [{:keys [histories root target]} {:keys [item-id item-owner item-position slot-id]}]
  (let [birth (revisions/single-root-event root (get-in histories [:item item-id]))
        row (get-in target [:by-id item-id])]
    (and birth row (= item-owner (:fn-id row)) (= item-position (:position birth))
         (= [(:binding-id birth)] (:scope-path row)) (= "projection" (:expression-kind row))
         (= [] (:projection-scope-path row)) (= [slot-id] (:projection-path row)))))


(defn- matching-ports?
  "One lexical value can feed different physical fields. Require the exact
   original reader set after expanding immutable list occurrences."
  [{:keys [graph list-paths reader-relays] :as ctx} {:keys [fn-id binding-id slot-id]} nested]
  (let [writer (get-in graph [:binding-by-fn-slot [fn-id slot-id]])]
    (when (and writer (= binding-id (:id writer)))
      (let [trace (if (:value-present writer)
                    (routes/literal-reader-index graph fn-id writer)
                    (routes/reference-reader-index graph fn-id writer {}))
            readers (mapcat val (filter #(= binding-id (:binding-id (key %))) (:readers-by-origin trace)))
            expected (set (map (juxt :scope-path :target-path) nested))
            address (fn [reader]
                      (let [at (scoped/replay-address @list-paths [(:uses reader) [(:slot-id reader)]])]
                        (get reader-relays at at)))]
        (and (:complete? trace) (seq readers)
             (every? #(or (nil? (:item-id %)) (original-item? ctx %)) readers)
             (= (count nested) (count expected))
             (if (some (comp seq :callbacks) readers)
               (if-let [unary (::unary-reader ctx)]
                 (and (every? #(unary graph %) readers) (= expected (into #{} (map address) readers)))
                 (when-let [analysis (::writer-analysis ctx)]
                   (public/captured-writer? analysis fn-id readers @list-paths expected)))
               (= expected (into #{} (map address) readers))))))))


(defn- traced-ports?
  [{:keys [fixed] :as ctx} event nested]
  (and fixed (@fixed (:fn-id event) event) (matching-ports? ctx event nested)))


(defn- forwarded-projection
  "A generated reader may already reach the callee through a new
   identity projection. Stop at that relay only within one atomic change."
  [{:keys [root histories projected stock target origins]}
   {:keys [fn-id id scope-path target-path] :as row} expected]
  (when (and (= "projection" (:expression-kind row)) (route? row)
             (= [] (:projection-scope-path row)) (next scope-path)
             (empty? (get-in histories [:binding id])))
    (let [scope (pop scope-path)
          edit {:scope-path scope}
          event (revisions/single-root-event root (projected id))
          step #(revisions/single-root-event root (projected %))
          calls (mapv step scope-path)
          owner (:ref-fn-id (step (peek scope)))
          edge (peek scope-path)
          forward? #(and (= [edge] (:scope-path %)) (= target-path (:target-path %)))
          [relay & others] (filter forward? (get-in stock [:bindings owner]))
          stamp (juxt :change-id :change-revision)]
      (when (and (uuid? (:change-id event)) (integer? (:change-revision event))
                 (= id (:input-binding-id event)) (= fn-id (:fn-id event))
                 (migration/same-edn? (payload row) (payload (select-keys (assoc event :id id) (keys row))))
                 (migration/same-edn? (payload (merge row edit)) (payload expected))
                 (uuid? owner) (= owner (:fn-id (step edge)))
                 (= [(:fn-id (first calls))] (get-in target [:fns fn-id :parent-ids]))
                 (= (mapv :ref-fn-id (pop calls)) (mapv :fn-id (next calls)))
                 (every? (fn [key]
                           (let [entry (step key)]
                             (and (= key (:input-binding-id entry)) (= "ref" (:expression-kind entry))
                                  (uuid? (:ref-fn-id entry)) (= (stamp event) (stamp entry))))) scope-path)
                 relay (empty? others) (route? relay) (= "projection" (:expression-kind relay))
                 (= [] (:projection-scope-path relay)) (= target-path (:projection-path relay))
                 (not-any? #(and (= scope (:scope-path %)) (= target-path (:target-path %)))
                           (get-in target [:bindings fn-id]))
                 (not (get origins [[fn-id scope] target-path]))
                 (not (get origins [[fn-id scope-path] target-path])))
        [id edit]))))


(defn- nested-literal
  "An inherited reference can consume a literal written directly on the
   caller. Move only the address, after tracing its single original use."
  [{:keys [root histories projected target origins] :as ctx} input {:keys [fn-id id target-path] :as row} expected]
  (let [scope (:scope-path expected)
        source (revisions/single-root-event root (get-in histories [:binding id]))
        event (revisions/single-root-event root (projected id))
        edit {:scope-path scope}]
    (when (and source event (= [] (:scope-path row)) (vector? scope) (seq scope)
               (= id (:binding-id source) (:input-binding-id event) (get origins [[fn-id []] target-path]))
               (= fn-id (:fn-id source) (:fn-id event))
               (= [(:slot-id source)] target-path)
               (nil? (:org-id row)) (= "value" (:expression-kind row)) (true? (:value-present source))
               (not-any? #(= target-path [(:slot-id %)]) (get-in target [:members input]))
               (not (contains? origins [[fn-id scope] target-path]))
               (not-any? #(and (= scope (:scope-path %)) (= target-path (:target-path %))) (get-in target [:bindings fn-id]))
               (migration/same-edn? (migration/path-binding {} source true) event)
               (migration/same-edn? (payload (merge row edit)) (payload expected))
               (every? (fn [edge]
                         (let [step (revisions/single-root-event root (projected edge))]
                           (and (= "ref" (:expression-kind step)) (uuid? (:ref-fn-id step))
                                (= edge (:input-binding-id step)) (not= edge id)
                                (= (class (:created-at step)) (class (:created-at event)))
                                (not (pos? (compare (:created-at step) (:created-at event))))))) scope)
               (traced-ports? (assoc ctx :fixed (get-in ctx [:literal-readers id] (:fixed ctx))) source [expected]))
      [id edit])))


(defn- local-map-writer
  "Older JSONB imports returned keyword keys. Match an unambiguous string
   key map for routing only. The local value remains the only payload."
  [{:keys [histories projected installed original target stock] :as ctx} id birth fixed]
  (let [owner (:fn-id birth)
        local (get-in target [:by-id id])
        route (get-in stock [:by-id id])
        expected (:value route)
        current (:value local)
        versions (get-in histories [:binding id])
        emitted (projected id)
        original-row (some #(when (= id (:id %)) %) (get-in original [owner 3]))
        installed-row (some #(when (= id (:id %)) %) (get-in installed [owner 3]))
        align #(if (= id (:id %)) (assoc % :value current) %)
        already-routed? (migration/same-edn? (payload local) (payload (align route)))
        input (get-in target [:fns owner :input-type-fn-id])]
    (when (and (map? current) (seq current) (map? expected)
               (every? string? (keys expected)) (every? simple-keyword? (keys current))
               (migration/same-edn? (update-keys current name) expected)
               (= id (:binding-id birth) (:id original-row) (:id installed-row))
               (migration/same-edn? expected (:value original-row))
               (migration/same-edn? (align original-row) installed-row)
               (migration/same-edn? current (:value birth))
               (= (count versions) (count emitted))
               (every? true? (map #(migration/same-edn? (cond-> (migration/path-binding {} %1 true)
                                                          already-routed? (assoc :scope-path (:scope-path local)))
                                                        %2)
                                  (sort-by :created-at versions) (sort-by :created-at emitted))))
      ;; Only the proof index uses a single event. The plan retains every
      ;; version and applies the same address change to all of them.
      (let [proof (-> ctx
                      (assoc-in [:histories :binding id] [birth])
                      (assoc-in [:projected id] [(migration/path-binding {} birth true)])
                      (update-in [:original owner 3] #(mapv align %))
                      (update-in [:stock :by-id id] align)
                      (update-in [:stock :bindings owner] #(mapv align %))
                      (assoc-in [:literal-readers id] fixed))]
        (cond
          already-routed? (assoc ctx :stock (:stock proof))

          (nested-literal proof input local (align route))
          proof)))))


(defn- local-map-writers
  [{:keys [root] :as ctx} source]
  (let [births (scoped/reasserted-writers source root)
        fixed (delay (let [unchanged? (scoped/immutable-literal-readers source root births)]
                       (fn [id event] (unchanged? id (:created-at event)))))]
    (reduce-kv (fn [index id birth] (or (local-map-writer index id birth fixed) index)) ctx births)))


(defn- imported-keys?
  "JSON object keys may have become simple keywords at import. Require
   a one-to-one mapping at every depth, including objects inside arrays."
  [expected current]
  (cond
    (map? expected)
    (let [key-name #(if (simple-keyword? %) (name %) %)
          names (map key-name (keys expected))]
      (and (map? current) (= (count current) (count expected) (count (set names)))
           (every? string? names)
           (every? (fn [[k v]]
                     (let [source (if (contains? expected k) k (key-name k))]
                       (and (contains? expected source) (imported-keys? (get expected source) v))))
                   current)
           (= (count current) (count (set (map key-name (keys current)))))))

    (vector? expected)
    (and (vector? current) (= (count current) (count expected))
         (every? true? (map imported-keys? expected current)))

    :else (migration/same-edn? expected current)))


(defn- local-map-item
  "Match an immovable list operand only in the comparison index. An
   import without a revision is never used as the birth of a new row."
  [{:keys [target stock installed original root projected] :as ctx} id events]
  (let [{:keys [value fn-id target-path] :as row} (get-in target [:by-id id])
        route (get-in stock [:by-id id])]
    (when (and (or (map? value) (vector? value)) (not= value (:value route))
               (imported-keys? (:value route) value))
      (let [{:keys [binding-id position]} (first events)
            parent (get-in target [:by-id binding-id])
            owner (:fn-id parent)
            item #(some (fn [item] (when (= id (:id item)) item)) (get-in % [owner 4]))
            declared (item original)
            local (item installed)
            align #(if (= id (:id %)) (assoc % :value value) %)]
        (when (and (uuid? fn-id) (= fn-id (:ref-fn-id parent)) (nat-int? position)
                   (= 1 (count target-path)) (uuid? (first target-path))
                   (= id (:id declared) (:id local)) (= binding-id (:binding-id local)) (= position (:position local))
                   (not (:literal local)) (nil? (:ref-fn-id local))
                   (migration/same-edn? (:value route) (:value declared))
                   (migration/same-edn? value (:value local))
                   (migration/same-edn? (align declared) local)
                   (= {:id id :fn-id fn-id :scope-path [] :target-path target-path
                       :expression-kind "value" :value-present true :value value}
                      (payload row) (payload (align route)))
                   (= (count events) (count (set (map :created-at events))) (count (set (map :id events))))
                   (apply = (map (comp class :created-at) events))
                   (revisions/historical-event root [(first (sort-by :created-at events))])
                   (every? #(and (= id (:item-id %)) (= binding-id (:binding-id %)) (= position (:position %))
                                 (nil? (:literal %)) (nil? (:ref-fn-id %)) (migration/same-edn? value (:value %))
                                 (or (revisions/single-root-event root [%])
                                     (and (uuid? (:change-id %)) (nil? (:change-revision %))
                                          (revisions/historical-event root [(dissoc % :change-id)])))) events)
                   (migration/same-edn? (sort-by :id (map (partial projected-item-version fn-id target-path) events))
                                        (sort-by :id (projected id))))
          (-> ctx
              (update :verified-map-items (fnil conj #{}) id)
              (update-in [:stock :by-id id] align)
              (update-in [:stock :bindings fn-id] #(mapv align %))))))))


(defn- same-generated-row?
  [expected actual]
  (and expected actual (= (:author-id expected) (:author-id actual))
       (= (:author-label expected) (:author-label actual))
       (= (:description expected) (:description actual))
       (migration/same-edn? (payload expected) (payload actual))))


(defn- delayed-literal
  "Rebuild a stock literal as a local lexical field only when the original
   value predates its numbered list item in the very same change."
  [{:keys [target root histories graph installed original projected member-events]} stock
   {:keys [id fn-id target-path scope-path] :as row}]
  (let [[edge item] scope-path
        source (get-in graph [:binding-by-fn-slot [fn-id (first target-path)]])
        event (revisions/single-root-event root (get-in histories [:binding id]))
        birth (revisions/single-root-event root (get-in histories [:item item]))
        batch (juxt :author-id :author-label :change-id :change-revision)
        input (get-in stock [:fns fn-id :input-type-fn-id])
        ports (get-in stock [:members input])
        position (inc (reduce max -1 (keep :position ports)))
        type-id (get-in stock [:fields (first target-path) :type-fn-id])]
    (when (and input type-id (= [id target-path] [(:id source) [(:slot-id source)]])
               (installed fn-id) (migration/same-edn? (installed fn-id) (original fn-id))
               event birth (:change-revision event) (= (batch event) (batch birth))
               (= [edge item] ((juxt :binding-id :item-id) birth))
               (neg? (compare (:created-at event) (:created-at birth))))
      (let [shared (scoped/shared-writer {} (constantly nil) source
                                         {:paths [[scope-path target-path]] :projection-births {scope-path birth}}
                                         type-id position [event])
            additions (:additions shared)
            field (first (:slot additions))
            member (first (:fn-slot additions))
            reader (first (:input-binding additions))
            retained (assoc row :scope-path [] :target-path [(:id field)])
            operand (get-in target [:by-id item])
            stored (first (filter #(= (:id member) (:id %)) (get-in target [:members input])))]
        (when (and (not (get-in stock [:fields (:id field)])) (not (get-in stock [:by-id (:id reader)]))
                   (= (:fn-id operand) (get-in target [:by-id edge :ref-fn-id]))
                   (same-generated-row? (projected-item-version (:fn-id operand) (:target-path operand) birth)
                                        (revisions/single-root-event root (projected item)))
                   (same-generated-row? (assoc (migration/path-binding {} event true) :target-path [(:id field)])
                                        (revisions/single-root-event root (projected id)))
                   (same-generated-row? field (get-in target [:fields (:id field)]))
                   (same-generated-row? (merge member (select-keys event [:author-id :author-label])) stored)
                   (same-generated-row? (merge reader (select-keys birth [:author-id :author-label])) (get-in target [:by-id (:id reader)]))
                   (migration/same-edn? (payload retained) (payload (get-in target [:by-id id])))
                   (same-generated-row? (first (:fn-slot-version additions))
                                        (revisions/single-root-event root (member-events (:id member))))
                   (same-generated-row? (first (:input-binding-version additions))
                                        (revisions/single-root-event root (projected (:id reader)))))
          (-> stock
              (assoc-in [:fields (:id field)] field)
              (update-in [:members input] conj member)
              (assoc-in [:by-id id] retained)
              (assoc-in [:by-id (:id reader)] reader)
              (update-in [:bindings fn-id] #(conj (mapv (fn [r] (if (= id (:id r)) retained r)) %) reader))))))))


(defn- align-delayed-literals
  [{:keys [stock target] :as ctx}]
  (reduce (fn [index {:keys [id scope-path value-present] :as row}]
            (if (and value-present (next scope-path)
                     (= [(migration/derived-id :lexical-field id)] (get-in target [:by-id id :target-path])))
              (or (delayed-literal ctx index row) index)
              index))
          stock (vals (:by-id stock))))


(defn- comparison-context
  "Keep local map keys when matching generated projections."
  [ctx source]
  (let [items (reduce-kv (fn [c id events] (or (local-map-item c id events) c)) ctx (get-in ctx [:histories :item]))
        local (align-references (local-map-writers items source))]
    (assoc local :stock (align-delayed-literals (assoc local :stock (aligned-stock local))))))


(defn- installed-reader?
  "A reference already scoped through a list can acquire a lexical port
   without moving its consumer. Every step must predate the writer and
   the original trace must end at this exact use."
  [{:keys [root list-paths projected histories]} {:keys [created-at]} via]
  (when (and list-paths (next via))
    (let [[edge item] via
          birth (revisions/historical-event root (get-in histories [:item item]))
          occurrence (first (projected item))]
      (and birth (= edge (:binding-id birth)) (= [edge item] (get-in @list-paths [item :path]))
           (= item (:item-id birth)) (= (:ref-fn-id birth) (:ref-fn-id occurrence))
           (= (:created-at birth) (:created-at occurrence))
           (every? (fn [id]
                     (let [step (revisions/historical-event root (projected id))]
                       (and step (= id (:input-binding-id step)) (= "ref" (:expression-kind step))
                            (uuid? (:ref-fn-id step)) (= (class created-at) (class (:created-at step)))
                            (not (pos? (compare (:created-at step) created-at))))))
                   via)))))


(defn- inherited-result
  "Recover the result type of a direct specialization with no local
   override. Both declarations must predate the reader and match the pin."
  [{:keys [root histories target stock original installed]} event domain field]
  (let [id (:ref-fn-id event)
        child (get-in target [:fns id])
        [parent & more] (:parent-ids child)
        base (get-in target [:fns parent])
        result (:return-type-fn-id base)
        stable? (fn [owner]
                  (let [birth (revisions/single-root-event root (get-in histories [:fn owner]))
                        row (get-in target [:fns owner])]
                    (and birth (= owner (:fn-id birth)) (not (:org-id row))
                         (= (:return-type-fn-id row) (:return-type-fn-id birth))
                         (= (class (:created-at birth)) (class (:created-at event)))
                         (not (pos? (compare (:created-at birth) (:created-at event))))
                         (get installed owner) (migration/same-edn? (get installed owner) (get original owner))
                         (migration/same-edn? (dissoc (payload row) :namespace-id)
                                              (dissoc (payload (get-in stock [:fns owner])) :namespace-id)))))]
    (when (and (= domain (ids/primitive-fn-id :any)) (nil? (:type-override-fn-id event))
               (= "ref" (:expression-kind event)) parent (empty? more) (empty? (:parent-ids base))
               (nil? (:return-type-fn-id child)) (uuid? result)
               (= result (get-in stock [:fields field :type-fn-id]))
               (stable? id) (stable? parent))
      result)))


(defn- lexical-port
  "Keep the original physical port or prove every distinct reader of
   a non-local writer against the fixed installation."
  [{:keys [root target projected histories origins retired-edge] :as ctx} input added routes
   {:keys [id fn-id target-path scope-path type-override-fn-id] :as row}]
  (let [field (migration/derived-id :lexical-field id)
        member (migration/derived-id :lexical-member id)
        event (revisions/single-root-event root (projected id))
        original (revisions/single-root-event root (get-in histories [:binding id]))
        physical (get-in target [:fields (first target-path)])
        declared (or type-override-fn-id (:type-fn-id physical))
        domain (or (inherited-result ctx event declared field) declared)
        readers (filter #(and (= [] (:scope-path %)) (= target-path (:target-path %))) routes)
        reader (first readers)
        nested (filter #(= [field] (:projection-path %)) routes)
        [local & other-local] (filter #(= [] (:scope-path %)) nested)
        [step & more] scope-path
        through (when step (revisions/single-root-event root (projected step)))
        local? (and local (empty? other-local)
                    (= (payload local) {:id (:id local) :fn-id fn-id :target-path (:target-path local) :scope-path []
                                        :projection-path [field] :projection-scope-path [] :expression-kind "projection"
                                        :value-present false}))]
    (when (and event original (uuid? domain) (= 1 (count target-path)) (vector? scope-path)
               (= id (:binding-id original) (:input-binding-id event) (get origins [[fn-id scope-path] target-path]))
               (= fn-id (:fn-id original) (:fn-id event))
               (not-any? :org-id [row physical])
               (nil? (get-in target [:fields field])) (not (contains? origins [[fn-id []] [field]]))
               (some #(and (= member (:id %)) (= field (:slot-id %)) (= input (:fn-id %))) added)
               (migration/same-edn? (assoc (migration/path-binding {} original true)
                                           :target-path target-path :scope-path scope-path) event)
               (or (and (empty? scope-path) (= 1 (count readers)) local? (= reader local))
                   (and local? (empty? scope-path) (= 1 (count nested))
                        (= [(:slot-id original)] target-path)
                        (= [id (:id local)] (:shared-parent-read ctx)))
                   (and through (= retired-edge step) (empty? more) (= "ref" (:expression-kind through))
                        (= (class (:created-at through)) (class (:created-at event)))
                        (not (pos? (compare (:created-at through) (:created-at event))))
                        (= [(:slot-id original)] target-path) (= 1 (count nested))
                        (= scope-path (:scope-path (first nested))) (= target-path (:target-path (first nested)))
                        (route? (first nested)) (= [] (:projection-scope-path (first nested))))
                   (and (= "ref" (:expression-kind event)) (nil? (:change-id event))
                        (= [(:slot-id original)] target-path) (= 1 (count nested))
                        (= scope-path (:scope-path (first nested))) (= target-path (:target-path (first nested)))
                        (route? (first nested)) (= [] (:projection-scope-path (first nested)))
                        (installed-reader? ctx event scope-path)
                        (matching-ports? ctx original nested))
                   (and (empty? scope-path) (empty? readers) (seq nested) (= [(:slot-id original)] target-path)
                        (not-any? #(= target-path [(:slot-id %)]) (get-in target [:members input]))
                        (every? #(and (or (route? %) (and local? (= local %)))
                                      (= fn-id (:fn-id %)) (= [] (:projection-scope-path %))) nested)
                        (or (every? #(= target-path (:target-path %)) nested)
                            (traced-ports? ctx original nested)))))
      {:id id :field {:id field :name (str "$lexical-" id) :type-fn-id domain :required false}
       :reader (:id (or reader local)) :event event})))


(defn- retained?
  [before after]
  (loop [remaining (seq before) rows (seq after)]
    (cond
      (nil? remaining) true
      (nil? rows) false
      (migration/same-edn? (first remaining) (first rows)) (recur (next remaining) (next rows))
      :else (recur remaining (next rows)))))


(defn- precision
  [{:keys [root input-events]} owner current expected]
  (let [input (:id current)
        versions (get input-events input)
        event (or (revisions/single-root-event root versions)
                  (revisions/historical-function root versions))
        prior (:constraint current)
        approved (:constraint expected)]
    (when (and event (= input (:fn-id event) (:id (migration/input-type-record owner)))
               (receipt/receipt? approved) (migration/same-edn? prior (:constraint event))
               (migration/same-edn? (payload (assoc current :constraint approved)) (payload expected))
               (or (nil? prior)
                   (and (receipt/receipt? prior)
                        (retained? (second prior) (second approved))
                        (retained? (nth prior 2 nil) (nth approved 2 nil)))))
      approved)))


(defn- forwarded-alias?
  [{:keys [target stock]} owner field expected]
  (let [{:keys [id required]} field
        port (if required (forwarded/optional-field-id id) id)]
    (and (string? (:name field)) (forwarded/nullable-alias? field)
         (boolean? required) (= port (:slot-id expected))
         (= id (ids/slot-id owner (:name field)))
         (or (not required) (nil? (get-in target [:fields port])))
         (migration/same-edn? (payload (assoc field :id port :required false))
                              (payload (get-in stock [:fields port]))))))


(defn- omitted-nil
  "Restore a published optional field or a nullable alias from a pinned
   package. The original membership and its copy must be unchanged."
  [{:keys [target root member-events histories memberships] :as ctx} owner approved row expected]
  (let [{:keys [id fn-id slot-id position]} row
        field (get-in target [:fields slot-id])
        origin (get memberships id)
        source (revisions/single-root-event root (get-in histories [:fn-slot (:id origin)]))
        event (revisions/single-root-event root (get member-events id))
        entry (some #(when (= id (:membership-id %)) %) (receipt/entries (:constraint approved)))
        revision (history/resolve-token (:type entry))
        edit (cond-> {:input-default {:value nil}}
               (not= slot-id (:slot-id expected)) (assoc :slot-id (:slot-id expected)))]
    (when (and source event (= slot-id (:slot-id source)) (= position (:position source))
               (or (and (:default-nil? revision)
                        (= (:required field) (:before-required revision))
                        (or (and (true? (:required field)) (false? (:after-required revision)))
                            (and (false? (:required field)) (:restore-from-original? revision)
                                 (not (contains? revision :after-required))))
                        (= slot-id (:slot-id expected) (:field-id entry)
                           (:id revision) (history/revision-id field))
                        (= (:type-fn-id field) (:before-id revision) (:type-id entry))
                        (= position (:position entry)))
                   (and (nil? entry) (= owner (:fn-id origin)) (forwarded-alias? ctx owner field expected)))
               (= (:fn-id origin) (:fn-id source)) (= (:id origin) (:fn-slot-id source))
               (= id (migration/derived-id :membership owner (:id origin)))
               (= fn-id (migration/derived-id :input-type owner))
               (not-any? :org-id [source field row])
               (nil? (:input-default source)) (nil? (:input-default row))
               (migration/same-edn? (assoc source :id (migration/derived-id :membership-version owner (:id source))
                                           :fn-slot-id id :fn-id fn-id) event)
               (migration/same-edn? (payload (merge row edit)) (payload expected)))
      [id edit])))


(defn- default-source
  "Verify the declaring membership and its exact installed or independently
   proved nil default before carrying it to an implicit reader."
  [{:keys [graph target stock histories root member-events memberships] :as ctx} owner approved
   {:keys [id fn-id slot-id position] :as row}]
  (when (and (= id (migration/derived-id :implicit-input-member owner slot-id))
             (= fn-id (migration/derived-id :input-type owner))
             (not (contains? memberships id)) (member? row))
    (when-let [parent (get-in graph [:fn-by-slot slot-id])]
      (let [field (get-in target [:fields slot-id])
            origin (ids/fn-slot-id parent slot-id)
            input (migration/derived-id :input-type parent)
            copy (migration/derived-id :membership parent origin)
            source (revisions/single-root-event root (get-in histories [:fn-slot origin]))
            birth (revisions/single-root-event root (get-in histories [:fn owner]))
            member (revisions/single-root-event root (get member-events copy))
            original (some #(when (= copy (:id %)) %) (get-in target [:members input]))
            installed? (= {:value nil} (:input-default original))
            declaration (get-in (if installed? target stock) [:fns input])
            entry (some #(when (= copy (:membership-id %)) %) (receipt/entries (:constraint declaration)))
            revision (history/resolve-token (:type entry))]
        (when (and (not= owner parent) source birth member
                   (= owner (:fn-id birth)) (= parent (:fn-id source)) (= origin (:fn-slot-id source))
                   (not-any? :org-id [source field original birth]) (nil? (:input-default source))
                   (= input (:fn-id original))
                   (= slot-id (:slot-id original) (:slot-id source) (:field-id entry)
                      (:id revision) (history/revision-id field))
                   (= (:position source) (:position original) (:position entry))
                   (= (:type-fn-id field) (:type-id entry) (:before-id revision))
                   (:default-nil? revision) (:restore-from-original? revision)
                   (= (:required field) (:before-required revision))
                   (false? (get revision :after-required (:required field)))
                   (some #{(assoc entry :membership-id id :position position)} (receipt/entries (:constraint approved)))
                   (if installed?
                     (migration/same-edn? (assoc source :id (migration/derived-id :membership-version parent (:id source))
                                                 :fn-id input :fn-slot-id copy :input-default {:value nil}) member)
                     (omitted-nil ctx parent declaration original
                                  (some #(when (= copy (:id %)) %) (get-in stock [:members input])))))
          [birth source installed?])))))


(defn- implicit-default
  "An existing implicit reader can borrow an installed default in the same numbered change."
  [{:keys [root member-events] :as ctx} owner approved {:keys [id] :as row} expected]
  (when-let [[birth source installed?] (default-source ctx owner approved row)]
    (let [stamp (select-keys birth [:branch-id :created-at :change-id :change-revision :author-id :author-label])
          event (revisions/single-root-event root (get member-events id))]
      (when (and installed? event (uuid? (:change-id birth)) (pos-int? (:change-revision birth))
                 (= (mapv birth [:change-id :change-revision]) (mapv source [:change-id :change-revision]))
                 (migration/same-edn? (payload (assoc row :input-default {:value nil})) (payload expected))
                 (migration/same-edn? (merge stamp (select-keys row [:fn-id :slot-id :position])
                                             {:id (migration/derived-id :lexical-version id (:id birth)) :fn-slot-id id}) event))
        [id {:input-default {:value nil}}]))))


(defn- forwarded-source
  "A new relay may expose a nested nullable alias. Require the exact
   declaration, its unchanged copy and a direct read on the pinned path."
  [{:keys [graph stock target root histories memberships member-events] :as ctx}
   owner {:keys [fn-id slot-id id] :as row}]
  (let [parent (get-in graph [:fn-by-slot slot-id])
        input (get-in target [:fns parent :input-type-fn-id])
        [member & more] (filter #(= slot-id (:slot-id %)) (get-in target [:members input]))
        birth (revisions/single-root-event root (get-in histories [:fn owner]))
        source (revisions/single-root-event root (get member-events (:id member)))]
    (when (and parent (not= owner parent) member (empty? more) birth source
               (= owner (:fn-id birth)) (= fn-id (migration/derived-id :input-type owner))
               (= id (ids/fn-slot-id fn-id slot-id)) (not (contains? memberships id))
               (member? row) (false? (get-in target [:fields slot-id :required]))
               (forwarded-alias? ctx parent (get-in target [:fields slot-id]) row)
               (omitted-nil ctx parent (get-in stock [:fns input]) member (assoc member :input-default {:value nil}))
               (some #(and (route? %) (= [slot-id] (:projection-path %) (:target-path %))
                           (= [] (:projection-scope-path %))
                           (= parent (get-in stock [:by-id (peek (:scope-path %)) :ref-fn-id])))
                     (get-in stock [:bindings owner])))
      [birth source])))


(defn- added-default
  "New implicit members start at the later of two immutable declarations."
  [ctx owner approved {:keys [id slot-id input-default] :as row}]
  (when (and (= {:value nil} input-default) (empty? (get-in ctx [:member-events id])))
    (when-let [[birth source] (or (default-source ctx owner approved (dissoc row :input-default))
                                  (forwarded-source ctx owner (dissoc row :input-default)))]
      (when (and (= (class (:created-at source)) (class (:created-at birth)))
                 (or (and (nil? (:change-id birth)) (nil? (:change-id source)))
                     (= (mapv birth [:change-id :change-revision]) (mapv source [:change-id :change-revision]))))
        [slot-id (last (sort-by :created-at [birth source]))]))))


(defn- project
  [edits key row]
  (if-let [projection (get edits (key row))] (merge row projection) row))


(defn- converted-override?
  "An earlier conversion may already have moved a narrow type to the
   alias. Verify the complete local projection before naming nested ports."
  [{:keys [root histories projected target]} fields {:keys [id slot-id type-override-fn-id] :as row} approved]
  (let [source (revisions/single-root-event root (get-in histories [:binding id]))
        event (revisions/single-root-event root (get projected id))
        current (get-in target [:by-id id])
        physical (:type-override-fn-id approved)
        field (first (:projection-path current))
        port (some #(when (= field (:id %)) %) fields)
        translation {id {:alias-id field}}]
    (and source event (uuid? field) (uuid? type-override-fn-id) (uuid? physical)
         (= slot-id (:source-slot-id port) (:slot-id source))
         (= type-override-fn-id (:type-fn-id port) (:type-override-fn-id source))
         (false? (:value-present row)) (not-any? row [:value :ref-fn-id :resolver-fn-id])
         (migration/same-edn? (assoc row :type-override-fn-id physical) approved)
         (migration/same-edn? (payload (migration/path-binding translation approved false)) (payload current))
         (migration/same-edn? (assoc (migration/path-binding translation source true) :type-override-fn-id physical) event))))


(defn- same-definition?
  [ctx local approved routes]
  (or (migration/same-edn? local approved)
      (and (seq routes) (every? :public-name routes)
           (migration/same-edn? (assoc local 3 nil) (assoc approved 3 nil))
           (= (count (local 3)) (count (approved 3)))
           (every? true? (map #(or (migration/same-edn? %1 %2)
                                   (converted-override? ctx (local 2) %1 %2))
                              (local 3) (approved 3))))))


(defn- request-port
  "Reconstruct an optional request only from the original query call.
   The package must independently describe the same type, field and route."
  [{:keys [root projected target stock histories member-events] :as ctx} owner input [member & more] [route & others]]
  (when (and (= {:value nil} (:input-default member)) (empty? more) route (empty? others))
    (let [id (first (:scope-path route))
          writer (get-in target [:by-id id])
          birth (revisions/single-root-event root (projected id))
          ports (get-in target [:members input])
          {:keys [field type membership projection]} (query/request-port owner input ports id)
          ring (get-in target [:fields (first (:target-path projection))])
          type-id (:id type)]
      (when (and birth (= "ref" (:expression-kind writer)) (= owner (:fn-id writer))
                 (= [(ids/fn-id "web.crud" :query-param)] (get-in target [:fns (:ref-fn-id writer) :parent-ids]))
                 (native-port ctx input writer (get-in stock [:by-id id]))
                 (= projection (payload route)) (= membership (payload member))
                 (= "request" (:name ring)) (= (ids/fn-id "web.ring-adapter" :ring-request-shape) (:type-fn-id ring))
                 (get-in target [:fns (:type-fn-id ring)])
                 (not-any? #(= "request" (get-in target [:fields (:slot-id %) :name])) ports)
                 (not (get-in target [:fields (:id field)])) (not (member-events (:id membership)))
                 (not (get-in target [:fns type-id])) (not (get-in histories [:fn type-id]))
                 (= type (payload (get-in stock [:fns type-id]))))
        {:type type :field field :event birth}))))


(defn- declared-type?
  [{:keys [stock target]} {:keys [target-path type-override-fn-id]}]
  (let [[slot & more] target-path
        field (get-in target [:fields slot])]
    (and (uuid? type-override-fn-id) (empty? more) (not (:org-id field))
         (= type-override-fn-id (:type-fn-id field))
         (get-in target [:fns type-override-fn-id])
         (migration/same-edn? (payload field) (payload (get-in stock [:fields slot]))))))


(defn- parameter-read?
  "A callback can repeat its field declaration on a parameter or on
   a projection of that parameter. Both types must already exist locally."
  [{:keys [target] :as ctx} owner input row]
  (let [projection? (= "projection" (:expression-kind row))
        [slot & more] (if projection? (:projection-path row) (:target-path row))
        name (get-in target [:fields slot :name])]
    (and (:type-override-fn-id row) (empty? more) (string? name)
         (some #{name} (:lambda-params owner))
         (some #(= slot (:slot-id %)) (get-in target [:members input]))
         (declared-type? ctx row)
         (if projection?
           (and (= [] (:projection-scope-path row)) (route? (dissoc row :type-override-fn-id)))
           (and (= [] (:scope-path row)) (false? (:value-present row))
                (= #{:id :fn-id :scope-path :target-path :type-override-fn-id :value-present}
                   (set (keys (payload row)))))))))


(defn- reference-type
  [{:keys [root histories projected] :as ctx} {:keys [id] :as row} desired]
  (when (and (= "ref" (:expression-kind row)) (nil? (:type-override-fn-id row))
             (= [] (:scope-path row)) (declared-type? ctx desired))
    (let [source (revisions/single-root-event root (get-in histories [:binding id]))
          event (revisions/single-root-event root (projected id))]
      (when (and source event (= id (:binding-id source)) (= (:ref-fn-id row) (:ref-fn-id source))
                 (migration/same-edn? (migration/path-binding {} source true) event))
        [id {:type-override-fn-id (:type-override-fn-id desired)}]))))


(defn- query-template
  [{:keys [root target stock histories projected member-events]} owner input added routes]
  (when (and (= 2 (count added)) (some :input-default added) (seq routes))
    (let [query (ids/fn-id "web.crud" :query-param)
          path (some #(when (= [(ids/slot-id query :request)] (:target-path %)) (:scope-path %)) routes)
          steps (mapv #(revisions/single-root-event root (projected %)) path)
          event (first steps)
          ports (get-in target [:members input])
          {:keys [field type members readers]} (query/template-ports owner input ports path)
          names (map #(get-in target [:fields (:slot-id %) :name]) ports)
          sources {"request" (:id field) "param-name" (:slot-id (second members))}
          connected? (fn [{:keys [id target-path scope-path projection-path projection-scope-path]}]
                       (let [[slot & more] target-path
                             source (sources (get-in target [:fields slot :name]))]
                         (and source (empty? more) (= (first path) (first scope-path))
                              (= projection-scope-path []) (= [source] projection-path)
                              (= id (migration/derived-id :query-projection owner scope-path target-path)))))
          step (last steps)
          stamp (juxt :created-at :change-revision :change-id)]
      (when (and event (= path (mapv :input-binding-id steps))
                 (= (map :fn-id steps) (cons owner (map :ref-fn-id (butlast steps))))
                 (every? #(and (= "ref" (:expression-kind %)) (= [] (:scope-path %))
                               (= (stamp event) (stamp %))) steps)
                 (= [query] (get-in target [:fns (:ref-fn-id step) :parent-ids]))
                 (= (ordered members) (ordered added)) (every? (set (ordered routes)) readers)
                 (every? connected? routes)
                 (not-any? #{"request" "param-name"} names)
                 (not-any? #(member-events (:id %)) members)
                 (not (get-in target [:fields (:id field)]))
                 (not (get-in target [:fns (:id type)])) (not (get-in histories [:fn (:id type)]))
                 (= type (payload (get-in stock [:fns (:id type)]))))
        {:field field :type type :event event :parameter (:slot-id (second members))}))))


(defn- occupied-alias
  "An alias can become redundant when its source is occupied by a
   reference exposing the same name. Preserve the earlier membership
   and retire only its generated copy when that reference was written."
  [{:keys [root target histories projected memberships member-events origins]} owner input member [label & more]]
  (let [{:keys [id slot-id]} member
        field (get-in target [:fields slot-id])
        physical (:source-slot-id field)
        [edge] (:scope-path label)
        [nested] (:target-path label)
        reader (get-in target [:fields nested])
        row (get-in target [:by-id edge])
        original (memberships id)]
    (when (and (empty? more) (true? (:public-root label)) (route? label)
               (= owner (:fn-id original) (:fn-id row) (:fn-id label))
               (= [edge] (:scope-path label)) (= [nested] (:target-path label))
               (uuid? physical) (not= slot-id nested) (= physical (:source-slot-id reader))
               (= (:name field) (:name reader) (:public-name label))
               (member? member) (not-any? :org-id [reader field row])
               (= "ref" (:expression-kind row)) (= [] (:scope-path row)) (= [physical] (:target-path row))
               (= edge (get origins [[owner []] [physical]]))
               (not-any? #(= slot-id (:source-slot-id %)) (vals (:fields target)))
               (not-any? #(= slot-id (:slot-id %)) (mapcat identity (vals (:binding histories))))
               (not-any? #(some #{slot-id} (concat (:projection-path %) (:target-path %)))
                         (mapcat identity (vals projected))))
      (let [source (revisions/single-root-event root (get-in histories [:fn-slot (:id original)]))
            birth (revisions/single-root-event root (member-events id))
            writer (revisions/single-root-event root (get-in histories [:binding edge]))
            stamp (revisions/single-root-event root (projected edge))]
        (when (and source birth writer stamp
                   (= slot-id (:slot-id source)) (= owner (:fn-id source)) (= (:position member) (:position source))
                   (= (:id original) (:fn-slot-id source)) (nil? (:input-default source))
                   (= edge (:binding-id writer)) (not-any? :org-id [source writer])
                   (= id (migration/derived-id :membership owner (:id original)))
                   (= input (:fn-id member) (migration/derived-id :input-type owner))
                   (= (:ref-fn-id row) (:ref-fn-id writer)) (= owner (:fn-id writer)) (= physical (:slot-id writer))
                   (migration/same-edn? (assoc source :id (migration/derived-id :membership-version owner (:id source))
                                               :fn-slot-id id :fn-id input) birth)
                   (migration/same-edn? (migration/path-binding {} writer true) stamp)
                   (= (class (:created-at birth)) (class (:created-at stamp)))
                   (neg? (compare (:created-at birth) (:created-at stamp))))
          {:member member :stamp stamp})))))


(defn- current-operand
  "A reader can cross an operand retargeted inside a nested list. Resolve
   its installed owner through the list binding, not the generated builder."
  [{:keys [histories root target installed original current-projections?] :as ctx} routes id]
  (let [events (get-in histories [:item id])
        edge (:binding-id (first events))
        binding (revisions/single-root-event root (get-in histories [:binding edge]))
        owner (:fn-id binding)
        frame (installed owner)
        item (some #(when (= id (:id %)) %) (nth frame 4 nil))
        builder (get-in target [:by-id edge :ref-fn-id])
        uses (filter #(some #{id} (:scope-path %)) routes)]
    (when (and current-projections? binding item (uuid? builder) (= edge (:binding-id item))
               (= builder (get-in target [:by-id id :fn-id]))
               (migration/same-edn? frame (original owner))
               (seq uses) (every? #(some #{[edge id]} (partition 2 1 (:scope-path %))) uses))
      (when-let [event (latest-label-reference ctx :item item events uses)]
        (when (= builder (:fn-id event)) event)))))


(defn- replaced-reference
  "A reader below a replaced call starts at the replacement. Verify both
   archived versions, including the derived ID of a former list builder."
  [{:keys [root projected target stock histories]} {:keys [id fn-id slot-id ref-fn-id]}]
  (let [events (get-in histories [:binding id])
        versions (projected id)
        row (get-in target [:by-id id])]
    (when (and (= 2 (count events) (count versions))
               row (every? uuid? [id fn-id slot-id ref-fn-id])
               (= [fn-id [] [slot-id] "ref" ref-fn-id] (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
               (migration/same-edn? (payload row) (payload (get-in stock [:by-id id])))
               (apply = (map (comp class :created-at) events))
               (every? #(and (revisions/single-root-event root [%])
                             (= [id fn-id slot-id false] (mapv % [:binding-id :fn-id :slot-id :value-present]))
                             (not-any? % [:value :type-override-fn-id :required :resolver-fn-id :terminal :org-id :list-closed])) events))
      (let [[before after] (sort-by :created-at events)
            current (migration/path-binding {} after true)
            prior (if (:list-append before)
                    (merge (select-keys before [:id :branch-id :created-at :deleted-at :change-revision :change-id :author-id :author-label])
                           {:input-binding-id id :fn-id fn-id :scope-path [] :target-path [slot-id]
                            :expression-kind "ref" :value-present false :ref-fn-id (:builder-id (builder/origin fn-id slot-id id))})
                    (migration/path-binding {} before true))]
        (when (and (not= (:id before) (:id after)) (neg? (compare (:created-at before) (:created-at after)))
                   (if (:list-append before) (nil? (:ref-fn-id before)) (uuid? (:ref-fn-id before)))
                   (not (:list-append after)) (= ref-fn-id (:ref-fn-id after)) (not= ref-fn-id (:ref-fn-id prior))
                   (migration/same-edn? [prior current] (vec (sort-by :created-at versions))))
          current)))))


(defn- replaced-reader-step
  "Only the destination may cross a replaced call. Public projections
   must still read a named source outside it."
  [{:keys [installed original target] :as ctx} routes id]
  (let [owner (get-in target [:by-id id :fn-id])
        frame (installed owner)
        reads (filter #(some #{id} (:scope-path %)) routes)
        labels (set (for [r routes :when (and (:public-root r) (:public-name r) (route? r))]
                      (mapv r [:fn-id :scope-path :target-path])))]
    (when (and (seq reads) (not-any? #{id} (mapcat :projection-scope-path routes))
               (every? #(and (= "projection" (:expression-kind %)) (route? %)
                             (if (:public-root %)
                               (labels (mapv % [:fn-id :projection-scope-path :projection-path]))
                               (= [] (:projection-scope-path %)))) reads)
               frame (migration/same-edn? frame (original owner)))
      (when-let [binding (some #(when (= id (:id %)) %) (nth frame 3))]
        (replaced-reference ctx binding)))))


(defn- current-step
  "Use a retargeted step only if its owner still matches the pinned
   declaration and every writer version survived the conversion."
  [{:keys [projected installed original histories] :as ctx} routes id]
  (let [owner (:fn-id (first (projected id)))
        frame (installed owner)
        binding (some #(when (= id (:id %)) %) (nth frame 3 nil))]
    (if binding
      (when (migration/same-edn? frame (original owner))
        (latest-label-reference ctx :binding binding (get-in histories [:binding id]) routes))
      (current-operand ctx routes id))))


(defn- current-label-step
  "Date a nested public name at the last retargeted call. Verify both
   the final pinned address and every local version of the step.
   A projection on either side of this edge requires its own proof.
   Unrelated sibling paths have independent stamps."
  [{:keys [histories projected stock target] :as ctx} routes id]
  (let [routes (filter #(some #{id} (concat (:scope-path %) (:projection-scope-path %))) routes)
        row (get-in target [:by-id id])
        items (get-in histories [:item id])
        bindings (get-in histories [:binding id])
        path (:target-path row)]
    (when (and (seq routes) (every? #(and (:public-root %) (nil? (:expression-kind %)) (route? %)) routes)
               (some #{id} (mapcat :scope-path routes))
               (= "ref" (:expression-kind row)) (= [] (:scope-path row)) (= 1 (count path)) (uuid? (first path))
               (migration/same-edn? (payload row) (payload (get-in stock [:by-id id])))
               (if (seq bindings)
                 (and (empty? items)
                      (migration/same-edn? (sort-by :id (map #(migration/path-binding {} % true) bindings))
                                           (sort-by :id (projected id))))
                 (and (seq items) (every? #(and (nil? (:value %)) (nil? (:literal %))) items)
                      (migration/same-edn?
                        (sort-by :id (map (partial projected-item-version (:fn-id row) path) items))
                        (sort-by :id (projected id))))))
      (current-step (assoc ctx :current-projections? true) routes id))))


(defn- current-births
  "An additive projection group must not become visible before its last
   changed reference, even if the change was on a sibling branch."
  [members routes stamps]
  (let [latest (last (sort-by (juxt :created-at :id) stamps))]
    (zipmap (concat (map :slot-id members) (mapcat :projection-path routes)) (repeat latest))))


(defn- label-step
  [{:keys [root projected installed original histories] :as ctx} id]
  (let [events (projected id)]
    (or (revisions/single-root-event root events)
        (when (= 2 (count events))
          (let [owner (:fn-id (first events))
                frame (installed owner)
                binding (some #(when (= id (:id %)) %) (nth frame 3 nil))]
            (when (and binding (migration/same-edn? frame (original owner)))
              (sealed-reference ctx binding (get-in histories [:binding id]) (nth frame 4))))))))


(defn- route-steps
  "Resolve every reference on both sides of a route at its verified version."
  [proof routes events additive? labels-only?]
  (let [references (set (mapcat #(concat (:scope-path %) (:projection-scope-path %)) routes))
        latest (into {} (keep #(when-let [id (:input-binding-id %)] [id %])) events)]
    (into {} (map (fn [id]
                    [id (or (latest id) (label-step proof id)
                            (when additive? (or (get-in proof [:annotation-steps id])
                                                (current-step proof routes id) (replaced-reader-step proof routes id)))
                            (when labels-only? (current-label-step proof routes id)))])) references)))


(defn- root-projections?
  [routes]
  (and (seq routes)
       (every? #(and (route? %) (= "projection" (:expression-kind %))
                     (= [] (:projection-scope-path %))) routes)))


(defn- operand-frame
  [ctx {:keys [events routes steps births] :as frame}]
  (let [proof (assoc ctx :current-projections? true)
        resolved (into {} (map (fn [[id event]]
                                 [id (or event (current-operand proof routes id))])) steps)]
    (when (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) (vals resolved))
      (operand-readers/history ctx (assoc frame :steps resolved) (partial route-stamp events resolved births)))))


(defn- candidate
  [{:keys [target stock original installed projected] :as ctx} id]
  (let [owner (get-in target [:fns id])
        input (:input-type-fn-id owner)
        local (get-in target [:fns input])
        approved (get-in stock [:fns input])
        identical-input? (migration/same-edn? (payload local) (payload approved))
        constraint (when-not identical-input? (precision ctx owner local approved))
        existing (get-in target [:members input])
        prior (set (map :id existing))
        fields (get-in stock [:members input])
        added (remove (comp prior :id) fields)
        borrowed (into {} (keep #(added-default ctx id approved %)) added)
        by-member (into {} (map (juxt :id identity)) fields)
        defaults (into {} (keep (fn [row]
                                  (let [desired (by-member (:id row))]
                                    (when (= {:value nil} (:input-default desired))
                                      (or (omitted-nil ctx id approved row desired)
                                          (implicit-default ctx id approved row desired)))))) existing)
        expected (get-in stock [:bindings id])
        routes (remove (comp (:by-id target) :id) expected)
        [missing & more] (remove (comp by-member :id) existing)
        retirement (when (and missing (empty? more) (empty? added))
                     (occupied-alias ctx id input missing routes))
        retained (if retirement (remove #{missing} existing) existing)
        rows (get-in target [:bindings id])
        shared (into {} (keep (fn [row]
                                (let [key (:id row) dest (get-in stock [:by-id key :target-path])]
                                  (when (and dest (not= dest (:target-path row))
                                             (= dest [(migration/derived-id :lexical-field key)]))
                                    (when-let [port (lexical-port ctx input added routes row)] [key port]))))) rows)
        aliases (into {} (keep (fn [{:keys [id slot-id]}]
                                 (when-let [port (:slot-id (defaults id))]
                                   [port (assoc (get-in target [:fields slot-id]) :id port :required false)])))
                      existing)
        request (or (request-port ctx id input added routes)
                    (query-template ctx id input added routes))
        ports (cond-> (vals shared) request (conj request))
        slots (into aliases (map (juxt :id identity)) (map :field ports))
        readers (set (map :reader (vals shared)))
        edits (into {} (keep (fn [row]
                               (let [desired (get-in stock [:by-id (:id row)])]
                                 (cond
                                   (and (nil? (:expression-kind row)) (= "projection" (:expression-kind desired)))
                                   (if (= (:id row) (get-in ctx [:nested-alias :id]))
                                     [(:id row) (get-in ctx [:nested-alias :edit])]
                                     (direct-route ctx row desired))
                                   (shared (:id row))
                                   [(:id row) (cond-> {:target-path (:target-path desired)}
                                                (seq (:scope-path row)) (assoc :scope-path []))]
                                   (and desired (not= (:scope-path row) (:scope-path desired)))
                                   (or (forwarded-projection ctx row desired)
                                       (nested-literal ctx input row desired))
                                   (and desired (not= (:target-path row) (:target-path desired)))
                                   (native-port ctx input row desired)
                                   (:type-override-fn-id desired)
                                   (or (reference-type ctx row desired) (operand-readers/type-literal ctx row desired)))))) rows)
        routes-only? (and (seq routes) (empty? edits) (empty? defaults) (empty? slots)
                          (not (or constraint retirement request)))
        additive? (and routes-only? (root-projections? routes))
        proof (cond-> ctx additive? (assoc :current-projections? true))]
    (when (and input (not (:org-id owner)) (not (:branch-local? owner))
               (or constraint (seq defaults) (seq added) (seq routes) (seq edits))
               (installed id) (original id)
               (same-definition? ctx (installed id) (original id) routes)
               (migration/same-edn? (dissoc (payload owner) :namespace-id)
                                    (dissoc (payload (get-in stock [:fns id])) :namespace-id))
               (or identical-input? constraint)
               (same-rows? fields (map (partial project defaults :id) retained))
               (same-rows? expected (map (partial project edits :id) rows))
               (every? (fn [{:keys [slot-id]}]
                         (when-let [local-field (or (slots slot-id) (get-in target [:fields slot-id]))]
                           (migration/same-edn? (payload (get-in stock [:fields slot-id]))
                                                (payload local-field)))) fields)
               (or request (every? #(or (member? %) (borrowed (:slot-id %))) added))
               (every? #(or (readers (:id %)) (route? %) (parameter-read? ctx owner input %)) routes)
               (not-any? (comp projected :id) routes))
      (when-let [events (original-events proof (installed id)
                                         (when (and (or additive? (empty? added)) (empty? edits)
                                                    (or (and (empty? defaults) (nil? constraint))
                                                        (every? #(= "projection" (:expression-kind %)) routes)))
                                           routes))]
        (let [steps (route-steps proof routes events additive? (and routes-only? (empty? added) (not additive?)))
              stamps (concat events (vals steps))
              frame {:owner id :input input :constraint constraint :defaults defaults :members (ordered added) :routes (ordered routes)
                     :events events :steps steps :edits edits :slots slots :request request :retirement retirement
                     :births (cond-> (into borrowed (map (juxt (comp :id :field) :event)) ports)
                               (:parameter request) (assoc (:parameter request) (:event request))
                               (and additive? (some #(next (projected (:input-binding-id %))) stamps))
                               (merge (current-births added routes stamps)))}]
          (cond
            (and (every? #(and % (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) (vals steps))
                 (apply = (map (comp class :created-at) stamps))) frame

            (and (some nil? (vals steps)) (= 1 (count edits) (count shared)) (empty? defaults)
                 (not (or constraint retirement request)) (root-projections? routes))
            (operand-frame ctx frame)))))))


(defn- nested-alias-frame
  [ctx id]
  (let [[proposal & more] (keep (partial nested-alias ctx) (get-in ctx [:target :bindings id]))]
    (when (and proposal (empty? more))
      (when-let [frame (candidate (assoc ctx :nested-alias proposal) id)]
        (assoc frame :transition (:transition proposal))))))


(defn- view-capture?
  "A unary map or filter supplies only its element. A separate inputs
   record can be captured when the archived edge still calls that lambda."
  [{:keys [target graph]} label {[callback & more] :callbacks :keys [uses]}]
  (let [[parent slot child edge] callback
        [arg & extra :as params] (get-in target [:fns child :lambda-params])
        row (get-in target [:by-id edge])
        hof (case (get-in target [:fields slot :name]) "func" :map "pred" :filter nil)
        native (when hof (ids/fn-id "core.hof" hof))]
    (and (= :inputs label) (empty? more) (uuid? child) (uuid? edge)
         (string? arg) (empty? extra) (not= arg (name label))
         (= params (get-in graph [:fn-map child :lambda-params]))
         (= 1 (count (filter #{edge} uses)))
         (= [parent [] [slot] child "ref"] ((juxt :fn-id :scope-path :target-path :ref-fn-id :expression-kind) row))
         native (= [native] (get-in target [:fns parent :parent-ids]))
         (= slot (ids/slot-id native (if (= :map hof) :func :pred))))))


(defn- shared-port
  "Reconstruct one shared argument when one physical reader fixes its
   type and the remaining uses accept any value. Match every occurrence
   against the installed graph, including list constructor paths."
  [{:keys [graph stock target member-events list-paths] :as ctx} owner]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        ports (get-in target [:members input])
        [member & more] (remove (comp (:fields target) :slot-id) (get-in stock [:members input]))
        slot (:slot-id member)
        field (payload (get-in stock [:fields slot]))
        label (keyword (:name field))]
    (when (and input member (empty? more) (simple-keyword? label) list-paths
               (= slot (ids/slot-id owner label))
               (= {:fn-id input :slot-id slot :id (ids/fn-slot-id input slot)
                   :position (inc (reduce max -1 (keep :position ports)))} (payload member))
               (not (member-events (:id member)))
               (not-any? #(= (:name field) (get-in target [:fields (:slot-id %) :name])) ports)
               (= {:names [label] :accepted #{label}} (surface/surface-names owner graph)))
      (let [sites (:readers (routes/supplied-reader-ownership graph owner label))
            fields (map #(get-in target [:fields (:slot-id %)]) sites)
            types (disj (set (map :type-fn-id fields)) (ids/primitive-fn-id :any))
            type-id (first types)
            expected (set (map #(scoped/replay-address @list-paths [(:uses %) [(:slot-id %)]]) sites))]
        (when (and (next sites) (= 1 (count types)) (get-in target [:fns type-id])
                   (= {:id slot :name (name label) :required false :type-fn-id type-id} field)
                   (every? #(and (= (:name field) (:name %)) (false? (:required %)) (nil? (:org-id %))) fields)
                   (every? #(and (or (empty? (:callbacks %))
                                     (and (:view-inputs? ctx) (view-capture? ctx label %)))
                                 (nil? (:item-id %)) (seq (:uses %))) sites))
          (when-let [{:keys [members routes steps events edits] :as frame}
                     (candidate (assoc-in ctx [:target :fields slot] field) owner)]
            (when (and (= [(payload member)] members) (empty? edits)
                       (= (count routes) (count expected) (count sites))
                       (= expected (set (map (juxt :scope-path :target-path) routes)))
                       (every? #(and (= "projection" (:expression-kind %))
                                     (= [] (:projection-scope-path %)) (= [slot] (:projection-path %))) routes))
              (-> frame
                  (assoc-in [:slots slot] field)
                  (assoc-in [:births slot] (last (sort-by (juxt :created-at :id) (concat events (vals steps)))))))))))))


(defn- request-reader-with
  "Forward the only request through a local call to an already proved
   query wrapper. A shared field belongs to that wrapper. A private relay
   belongs to the caller. Both start no earlier than the two writers."
  [{:keys [target stock root projected histories origins member-events graph] :as ctx} frames owner propose]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        ports (get-in target [:members input])
        [member & more] (filter #(= "request" (get-in stock [:fields (:slot-id %) :name]))
                                (get-in stock [:members input]))
        field (:slot-id member)]
    (when (and field (empty? more) (not (member-events (:id member)))
               (not (get-in target [:fields field]))
               (not-any? #(= "request" (get-in target [:fields (:slot-id %) :name])) ports))
      (let [[reader & others] (filter #(= [field] (:projection-path %)) (get-in stock [:bindings owner]))
            [edge & deeper] (:scope-path reader)
            call (get-in target [:by-id edge])
            writer (revisions/single-root-event root (projected edge))
            original (revisions/single-root-event root (get-in histories [:binding edge]))
            child (:ref-fn-id call)
            {:keys [event] source :field} (get-in frames [child :request])
            shared? (= field (:id source))
            slot (assoc source :id field)]
        (when (and reader (empty? others) edge (empty? deeper) event writer original
                   (= owner (:fn-id call) (:fn-id original) (:fn-id reader))
                   (= [] (:scope-path call) (:projection-scope-path reader))
                   (= "ref" (:expression-kind call)) (= "projection" (:expression-kind reader))
                   (= edge (:binding-id original) (:input-binding-id writer) (origins [[owner []] (:target-path call)]))
                   (= [(:slot-id original)] (:target-path call)) (= child (:ref-fn-id original))
                   (migration/same-edn? (migration/path-binding {} original true) writer)
                   (= (class (:created-at writer)) (class (:created-at event)))
                   (= [(:id source)] (:target-path reader))
                   (or shared? (and (= field (migration/derived-id :archived-request-field owner))
                                    (= (:id reader) (migration/derived-id :archived-request-relay owner [edge] [(:id source)]))))
                   (= slot (payload (get-in stock [:fields field])))
                   (= {:fn-id input :slot-id field :id (ids/fn-slot-id input field) :input-default {:value nil}
                       :position (inc (reduce max -1 (keep :position (remove #{member} (get-in stock [:members input])))))}
                      (payload member))
                   (= [:request] (:names (surface/surface-names owner graph))))
          (let [context (-> ctx
                            (assoc-in [:target :fields field] slot)
                            (update-in [:target :members input] conj member))
                frame (propose context owner)]
            (when (and frame (some #{reader} (:routes frame)) (empty? (:edits frame))
                       (every? member? (:members frame)) (not (:request frame)))
              (cond-> (-> frame
                          (update :members conj member)
                          (assoc-in [:births field] (last (sort-by :created-at [event writer]))))
                (not shared?) (assoc-in [:slots field] slot)))))))))


(defn- request-reader
  [ctx frames owner]
  (request-reader-with ctx frames owner candidate))


(defn- apply-copied-defaults
  [target {:keys [defaults default-inputs]}]
  (reduce (fn [g input]
            (update-in g [:members input] #(mapv (partial project defaults :id) %)))
          target default-inputs))


(defn- add-frame
  [target {:keys [owner input constraint defaults members routes edits slots request retirement response-field] :as frame}]
  (let [rows (into (mapv (partial project edits :id) (get-in target [:bindings owner])) routes)]
    (-> target
        (cond-> constraint (assoc-in [:fns input :constraint] constraint)
                request (assoc-in [:fns (get-in request [:type :id])] (:type request)))
        (cond-> response-field (assoc-in [:fields (:id response-field)] response-field))
        (update :fields merge slots)
        (update-in [:members input] #(into (mapv (partial project defaults :id) (remove #{(:member retirement)} %)) members))
        (apply-copied-defaults frame)
        (assoc-in [:bindings owner] rows)
        (update :by-id into (map (juxt :id identity) rows)))))


(defn- matched-closure
  ([target compatible? owner] (matched-closure target compatible? owner #{}))
  ([target compatible? owner verified]
   (loop [todo [owner] seen #{}]
     (if-let [id (peek todo)]
       (cond
         (seen id) (recur (pop todo) seen)
         (verified id) (recur (pop todo) (conj seen id))
         (not (and (compatible? id) (inline-secret/missing-leaf-safe? target id))) nil
         :else
         (let [edges (get-in target [:bindings id])
               deps (concat (get-in target [:fns id :parent-ids]) (keep :ref-fn-id edges) (keep :resolver-fn-id edges))]
           (recur (into (pop todo) deps) (conj seen id))))
       seen))))


(defn- alias-read?
  [bindings {:keys [id source-slot-id]}]
  (some #(and (= "projection" (:expression-kind %))
              (= [] (:projection-scope-path %)) (= [id] (:projection-path %))
              (= [source-slot-id] (:target-path %))) bindings))


(defn- inherited-source-read?
  "A typed parent can read the original port into its alias. Require the
   verified parent edit and exactly one local writer on the original port."
  [trial frames owner parent ports {:keys [id source-slot-id]}]
  (let [source [source-slot-id]
        writes (get-in trial [:bindings owner])
        [writer & more] (filter #(and (= [] (:scope-path %)) (= source (:target-path %))) writes)]
    (and (not= owner parent) (ports source-slot-id) writer (empty? more)
         (#{"value" "ref"} (:expression-kind writer))
         (not-any? #(and (= [] (:scope-path %)) (= [id] (:target-path %))) writes)
         (some (fn [edge]
                 (let [edit (get-in frames [parent :edits (:id edge)])]
                   (and (= [] (:scope-path edge))
                        (= {:expression-kind "projection" :target-path [id]
                            :projection-path source :projection-scope-path []} edit)
                        (= edit (select-keys edge (keys edit))))))
               (get-in trial [:bindings parent])))))


(defn- literal-child?
  "An unversioned local child may close a published inherited alias.
   Require the same literal on the same physical port and the checked
   parent's direct projection. Never give other callers a package proof."
  [{:keys [installed original versioned projected origins stock graph]} trial frames owner]
  (let [[child members _ [writer & more] items] (get installed owner)
        [parent & others] (:parent-ids child)
        input (get-in trial [:fns owner :input-type-fn-id])
        ports (set (map :slot-id (get-in trial [:members input])))
        [port & extra] (filter :source-slot-id (map #(get-in graph [:slot-map %]) ports))
        [row & rest-rows] (get-in trial [:bindings owner])
        slot (:slot-id writer)]
    (and child parent (empty? others) (not (get original owner)) (not (get-in stock [:fns owner]))
         (= [parent] (get-in trial [:fns owner :parent-ids]))
         (not-any? child [:org-id :branch-local? :lambda-params :base-fn-id])
         (empty? members) (empty? items) (empty? more) (empty? rest-rows)
         versioned (not (versioned owner)) (uuid? (:id writer))
         (not (get projected (:id writer)))
         (uuid? slot) port (empty? extra) (= slot (:source-slot-id port))
         (= owner (:fn-id writer)) (true? (:value-present writer))
         (not-any? writer [:org-id :ref-fn-id :resolver-fn-id :list-append :list-closed])
         (= (:id writer) (get origins [[owner []] [slot]]))
         (migration/same-edn? (payload row) (migration/path-binding {} writer false))
         (inherited-source-read? trial frames owner parent ports port))))


(defn- inherited-aliases?
  "A child can already be wired through a parent. Verify every original
   alias along the parent chain, including the child's copied membership."
  [{:keys [installed original] :as ctx} trial frames owner]
  (let [input (get-in trial [:fns owner :input-type-fn-id])
        ports (set (map :slot-id (get-in trial [:members input])))
        chain (matched-closure (select-keys trial [:fns]) installed owner)
        aliases (for [parent chain
                      field (nth (installed parent) 2)
                      :when (:source-slot-id field)]
                  [parent field])]
    (and (seq aliases)
         (every? (fn [id]
                   (let [frame (installed id)]
                     (and (migration/same-edn? frame (original id))
                          (or (frames id) (original-events (if (= id owner) (dissoc ctx :verified-ancestor?) ctx) frame nil))))) chain)
         (every? (fn [[parent field]]
                   (and (ports (:id field))
                        (or (alias-read? (get-in trial [:bindings parent]) field)
                            (inherited-source-read? trial frames owner parent ports field)))) aliases))))


(defn- projected-capture?
  "Check the actual callback boundary and physical reader, including each
   occurrence when several paths consume one declared argument."
  [target owner fields {:keys [ext-name slot-id via optional?]}]
  (let [{:keys [address origin-field-id whole-bindable? required]} (fields ext-name)
        reads (filter #(and (= "projection" (:expression-kind %))
                            (= [] (:projection-scope-path %)) (= [origin-field-id] (:projection-path %)))
                      (get-in target [:bindings owner]))]
    (and (uuid? slot-id) (uuid? via) (uuid? origin-field-id)
         whole-bindable? (= address [[owner []] [origin-field-id]])
         (boolean? optional?) (= required (not optional?))
         (seq reads)
         (every? (fn [row]
                   (and (= [slot-id] (:target-path row))
                        (some #(= via (get-in target [:by-id % :ref-fn-id])) (:scope-path row))))
                 reads))))


(defn- captured-inputs?
  "The original Run form includes closed-over callback inputs that the
   ordinary name walk omits. Keep the order of ordinary arguments and
   the order of captures within their respective groups."
  [target owner before entries fields & [shared?]]
  (let [captures (filter :captured? entries)
        names (mapv :name fields)
        captured (mapv :ext-name captures)
        distinct-names (set names)
        by-name (into {} (map (juxt :name identity)) fields)]
    (and (seq captures) (= (count entries) (count names) (count distinct-names))
         (= (:names before) (mapv :ext-name (remove :captured? entries)))
         (= distinct-names (set (map :ext-name entries)))
         (= (:accepted before) (set (:names before)))
         (= (:names before) (filterv (:accepted before) names))
         (= captured (filterv (set captured) names))
         (every? #(or (projected-capture? target owner by-name %)
                      (and shared? (shared? % (by-name (:ext-name %))))) captures))))


(defn- direct-capture?
  [owner analysis via field {:keys [fn-id callbacks slot-id uses item-id]}]
  (let [[caller port target edge] (first callbacks)
        scope (when (seq uses) (pop uses))
        parent (get-in analysis [:scopes scope])
        binding (get-in parent [:bindings [[owner scope] [port]]])]
    (and (uuid? caller) (uuid? port) (uuid? edge) (= 1 (count callbacks)) (nil? item-id) (seq uses) (= edge (peek uses))
         (= field slot-id) (= via fn-id target (get-in analysis [:scopes uses :fn-id]))
         (= caller (:fn-id parent)) (= edge (:binding-id binding))
         (= {:kind :ref :fn-id via} (:expression binding))
         (= :graph-callable (get-in binding [:reference :mode]))
         (true? (get-in binding [:reference :capture-resolved?])))))


(defn- callback-child?
  [owner analysis leader {:keys [callbacks uses fn-id item-id slot-id]}]
  (and (nil? item-id) (uuid? slot-id) (= (:callbacks leader) callbacks)
       (seq uses) (= (:uses leader) (pop uses))
       (= fn-id (get-in analysis [:scopes uses :fn-id]))
       (some #(and (= :value (:mode %)) (= [owner uses] (:to %))
                   (= [owner (:uses leader)] (first (:from %)))
                   (= fn-id (:target-fn-id %)) (= (peek uses) (:binding-id %)))
             (:dependencies analysis))))


(defn- shared-callback-labels
  "One external argument is read by the callback itself and its immediate
   children. Verify all original addresses before and after projection."
  [graph owner [entry & more] analysis]
  (let [{:keys [ext-name slot-id via captured? optional?]} entry]
    (when (and captured? (empty? more) (false? optional?) (uuid? via) (uuid? slot-id)
               (= :checked (:status analysis))
               (= {:names [] :accepted #{}} (surface/surface-names owner graph)))
      (let [sites (routes/captured-readers graph owner ext-name)
            [leader & extra] (filter (partial direct-capture? owner analysis via slot-id) sites)
            children (remove #{leader} sites)
            address (fn [{:keys [uses slot-id]}] [[owner uses] [slot-id]])
            source (address leader)
            targets (set (map address children))
            fields (filter #(= :input-field (:kind %)) (vals (get-in analysis [:public-input :routes])))
            exposed (set (map :address fields))
            links (filter #(targets (:from %)) (:projections analysis))
            domain (:type (first fields))]
        (when (and leader (empty? extra) (seq children) (= (count targets) (count children))
                   (every? #(= ext-name (:name %)) sites)
                   (every? (partial callback-child? owner analysis leader) children)
                   domain (= (count exposed) (count fields))
                   (every? #(and (:whole-bindable? %) (:required %) (= domain (:type %))) fields))
          (cond
            (and (= exposed (conj targets source)) (empty? links))
            (let [one (update-in analysis [:public-input :routes]
                                 #(into {} (filter (fn [[_ r]] (= source (:address r)))) %))]
              (when-let [labels (public/labels owner {slot-id ext-name} one)]
                (into labels (map (fn [[[_ via] target]]
                                    {:id (migration/derived-id :public-reader owner via target)
                                     :fn-id owner :scope-path via :target-path target
                                     :public-root true :value-present false :expression-kind "projection"
                                     :projection-scope-path (:uses leader) :projection-path [slot-id]}))
                      (sort targets))))

            (and (= exposed #{source}) (= targets (set (map :from links))) (= (count targets) (count links))
                 (every? #(and (:required? %) (= domain (:actual-type %)) (= source (:source %))) links))
            []))))))


(defn- original-handler-path
  "Recover the archived edges, dropping a constructor step only for the
   original operand of that exact list. Every step must be a value call."
  [graph owner analysis path]
  (let [edges (into {} (map (juxt :to identity)) (:dependencies analysis))]
    (reduce
      (fn [uses index]
        (let [prefix (subvec path 0 index)
              edge (nth path index)
              to (conj prefix edge)
              {:keys [mode binding-id from]} (edges [owner to])
              items (get-in graph [:items-by-binding edge])
              operand (get path (inc index))]
          (cond
            (not (and (= :value mode) (= edge binding-id) (= [owner prefix] (first from)))) (reduced nil)
            (empty? items) (conj uses edge)
            (some #(and (= operand (:id %)) (= edge (:binding-id %)) (uuid? (:ref-fn-id %))
                        (= (:ref-fn-id %) (get-in analysis [:scopes (conj to operand) :fn-id]))) items) uses
            :else (reduced nil))))
      [(first path)] (range 1 (count path)))))


(defn- projected-handler-read?
  "A second callback can read the captured argument through an explicit
   projection from the same public root as the direct capture."
  [graph owner analysis {:keys [ext-name slot-id via]} reader]
  (let [[[caller port target edge] & others] (:callbacks reader)
        source [[owner []] [slot-id]]
        [link & extra] (filter #(= source (:source %)) (:projections analysis))
        [[root path] field] (:from link)
        callback [[owner []] [port]]
        binding (get-in analysis [:scopes [] :bindings callback])
        domain (get-in analysis [:public-input :routes [ext-name] :type])]
    (and (= owner root caller) (empty? others) (not= target via)
         (every? uuid? [target port edge (:slot-id reader) (:fn-id reader)])
         (nil? (:item-id reader)) (= ext-name (:name reader))
         (vector? path) (next path) (seq (:uses reader))
         (= edge (first path) (:binding-id binding))
         (= :graph-callable (get-in binding [:reference :mode]))
         (= {:kind :ref :fn-id target} (:expression binding))
         (= target (get-in analysis [:scopes [edge] :fn-id]))
         (= (:fn-id reader) (get-in analysis [:scopes path :fn-id]))
         (= field [(:slot-id reader)]) (empty? extra) domain (= domain (:actual-type link))
         (= (:uses reader) (original-handler-path graph owner analysis path)))))


(defn- repeated-capture?
  "A reference bound to a renamed field can be visited again through
   the inherited slot. Require both the original call and its exact
   local projection before accounting for the two visits as one."
  [graph owner analysis direct other]
  (let [a (:uses direct)
        b (:uses other)
        n (- (count a) 2)]
    (when (and (= (dissoc direct :uses) (dissoc other :uses))
               (vector? a) (vector? b) (not (neg? n)) (= (count a) (count b))
               (= (peek a) (peek b)) (= (subvec a 0 n) (subvec b 0 n)))
      (let [prefix (subvec a 0 n)
            scope [owner prefix]
            node (get-in analysis [:scopes prefix])
            by-edge (into {} (map (fn [[address binding]] [(:binding-id binding) [address binding]])) (:bindings node))
            [[_ [source] :as address] call] (by-edge (a n))
            [[_ [slot] :as dest] projected] (by-edge (b n))
            writer (get-in graph [:binding-by-fn-slot [(:origin-fn-id call) source]])
            prior (get-in graph [:binding-by-fn-slot [(:origin-fn-id projected) slot]])
            callee (:ref-fn-id writer)]
        (and (every? uuid? [source slot callee])
             (= address [scope [source]]) (= dest [scope [slot]])
             (= slot (get-in graph [:slot-map source :source-slot-id]))
             (= (:fn-id node) (:origin-fn-id call)) (= (a n) (:id writer)) (= (b n) (:id prior))
             (not-any? prior [:ref-fn-id :value-present :resolver-fn-id :list-append :list-closed])
             (= :value (get-in call [:reference :mode]))
             (= {:kind :ref :fn-id callee} (:expression call))
             (= callee (get-in analysis [:scopes (conj prefix (a n)) :fn-id]))
             (= :projection (get-in projected [:reference :mode]))
             (= address (get-in projected [:reference :source]))
             (= {:kind :projection :scope scope :path [source]} (:expression projected)))))))


(defn- distinct-captures
  [graph owner analysis [a b & more :as sites]]
  (cond
    (or (not b) (seq more)) sites
    (repeated-capture? graph owner analysis a b) [a]
    (repeated-capture? graph owner analysis b a) [b]
    :else sites))


(defn- captured-port
  "Match a required callback argument by every original call path. The
   compiled capture must read the same physical field from its caller.
   After naming a shared input, every other read must point to it."
  [graph owner [entry & more] analysis]
  (let [{:keys [ext-name captured? via slot-id optional?]} entry]
    (when (and captured? (empty? more) (false? optional?) (uuid? via) (uuid? slot-id)
               (= :checked (:status analysis))
               (= {:names [] :accepted #{}} (surface/surface-names owner graph)))
      (let [sites (distinct-captures graph owner analysis (routes/captured-readers graph owner ext-name))
            sites (if (= 2 (count sites))
                    (remove (partial projected-handler-read? graph owner analysis entry) sites)
                    sites)
            reads (filter #(and (= :capture (:role %)) (= [slot-id] (second (:from %)))) (:input-routes analysis))
            addresses (set (map (fn [{:keys [uses]}] [[owner uses] [slot-id]]) sites))
            fields (filter #(= :input-field (:kind %)) (vals (get-in analysis [:public-input :routes])))
            exposed (set (map :address fields))
            sources (set (map :source reads))
            links (filter #(sources (:from %)) (:projections analysis))
            domain (:type (first fields))]
        (when (and (seq sites) (seq fields) domain
                   (= (count sites) (count addresses) (count reads))
                   (= addresses (set (map :from reads)))
                   (every? (partial direct-capture? owner analysis via slot-id) sites)
                   (every? #(and (:whole-bindable? %) (:required %) (= domain (:type %))) fields)
                   (every? (fn [{:keys [from source required? actual-type]}]
                             (and required? (= domain actual-type)
                                  (= source [[owner (pop (second (first from)))] [slot-id]])))
                           reads)
                   (= (count sources) (+ (count fields) (count links)))
                   (= sources (into exposed (map :from links)))
                   (every? #(and (= domain (:actual-type %)) (exposed (:source %))) links))
          {slot-id ext-name})))))


(defn- captured-labels
  [owner ports analysis]
  (let [[field label] (first ports)
        [leader & others :as entries] (sort-by key (filter #(= :input-field (:kind (val %)))
                                                           (get-in analysis [:public-input :routes])))
        [[_ source] _] (:address (val leader))]
    (when (every? (fn [[path {[[root via] target] :address}]]
                    (and (= owner root) (= [field] target) (seq via)
                         (= label (peek path)) (= (inc (count via)) (count path)))) entries)
      (when-let [labels (public/labels owner ports (update-in analysis [:public-input :routes] select-keys [(key leader)]))]
        (into labels
              (map (fn [[_ {[[_ via] target] :address}]]
                     {:id (migration/derived-id :public-reader owner via target)
                      :fn-id owner :scope-path via :target-path target
                      :public-root true :value-present false :expression-kind "projection"
                      :projection-scope-path source :projection-path [field]}))
              others)))))


(defn- stored-analysis
  [check target trusted id]
  (try
    (let [frozen (view/collect-frozen id target)
          paths (if (#{usage-rows/owner usage-rows/lookup usage-rows/deletion} id)
                  (scopes/partitions frozen id)
                  (or (scopes/validation-partitions frozen id)
                      (scopes/verified-filter-partitions frozen id)
                      (scopes/view-save-partitions frozen id)
                      (scopes/cleanup-partitions frozen id)))]
      (:analysis (check (cond-> frozen paths (assoc ::scopes/partitions paths)) id trusted)))
    (catch clojure.lang.ExceptionInfo error
      (when-not (#{"input" "types" "compile"} (some-> error ex-data :type namespace))
        (throw error)))))


(defn- checked-analysis
  [target trusted id]
  (stored-analysis compile/compile-stored target trusted id))


(defn- input-match-with
  [accept? graph target trusted id list-paths]
  (when-let [analysis (checked-analysis target trusted id)]
    (let [fields (get-in analysis [:public-input :root :fields])
          names (mapv :name fields)
          before (surface/surface-names id graph)]
      (when (and (= :checked (:status analysis)) (accept? analysis))
        (cond
          (and (= (count names) (count (:names before))) (= (:accepted before) (set names)))
          (if (= names (:names before)) :ordered :named)

          (and (> (count names) (count (:names before)))
               (nil? (get-in graph [:fn-map id :lambda-params]))
               (let [entries (surface/public-free-entries id graph)]
                 (or (captured-inputs? target id before entries fields
                                       (when list-paths
                                         #(or (public/shared-optional-capture? id graph @list-paths analysis %1 %2)
                                              (public/relayed-capture? id graph analysis %1 %2))))
                     (and (= 1 (count names))
                          (= names (mapv :ext-name entries))
                          (or (captured-port graph id entries analysis)
                              (= [] (shared-callback-labels graph id entries analysis)))))))
          :captured)))))


(defn- input-match
  [graph target trusted id list-paths]
  (input-match-with (constantly true) graph target trusted id list-paths))


(defn- checked-inputs
  [{:keys [histories list-paths accept-analysis?]} graph trial trusted id]
  (let [match-input (if accept-analysis? (partial input-match-with accept-analysis?) input-match)]
    (when-let [match (match-input graph trial trusted id list-paths)]
      (let [declaration (juxt :return-type-fn-id :expects-effects)
            current (declaration (get-in trial [:fns id]))
            earlier (disj (set (map declaration (get-in histories [:fn id]))) current)]
        (when (every? (fn [[result effects]]
                        (let [version (update-in trial [:fns id] assoc :return-type-fn-id result :expects-effects effects)]
                          (= match (match-input graph version trusted id list-paths))))
                      earlier)
          match)))))


(defn- rejects-nil-branch?
  "A deferred type check can mask a literal nil arm of a conditional. A new
   capture must not certify this call when the reader rejects that arm."
  [{:keys [scopes]}]
  (some (fn [[_ {:keys [binding-id expected-type reference]}]]
          (let [child (get scopes [binding-id])
                {:keys [base-fn-id argument-paths]} (:signature-source child)
                arms (set (keep #(get argument-paths %) [:then :else]))]
            (and (= :value (:mode reference)) expected-type
                 (= (ids/fn-id "core.logic" :if) base-fn-id)
                 (some (fn [[[_ path] {:keys [expression]}]]
                         (and (arms path) (= {:kind :value :value nil} expression)))
                       (:bindings child))
                 (not (types/subtype? :null expected-type)))))
        (get-in scopes [[] :bindings])))


(defn- current-reader-paths
  "Expand an edited operand only for a projection through the verified
   current target. The same step must date the resulting reader."
  [{:keys [histories list-paths] :as ctx} routes]
  (let [items (for [route routes
                    [edge id] (partition 2 1 (:scope-path route))
                    :when (and (next (get-in histories [:item id]))
                               (current-step (assoc ctx :current-projections? true) routes id))]
                [id {:path [edge id]}])]
    (if (seq items) (assoc ctx :list-paths (delay (into @list-paths items))) ctx)))


(defn- installed-relay?
  "Follow the exact stored projection from an optional input to a descendant.
   Distinct field identities require the pinned binding and all intermediate calls."
  [{:keys [target stock] :as ctx} analysis binding via prefix path target-path]
  (let [id (:binding-id binding)
        row (get-in target [:by-id id])]
    (when (and (::installed-readers ctx) (seq prefix) (< (count prefix) (count via))
               (= prefix (subvec via 0 (count prefix))) (uuid? id)
               (= (:fn-id row) (:origin-fn-id binding) (get-in analysis [:scopes prefix :fn-id]))
               (= "projection" (:expression-kind row)) (= [] (:projection-scope-path row))
               (= (subvec via (count prefix)) (:scope-path row))
               (= path (:target-path row)) (= target-path (:projection-path row))
               (= (get-in target [:fields (first path) :name])
                  (get-in target [:fields (first target-path) :name]))
               (string? (get-in target [:fields (first path) :name]))
               (migration/same-edn? (payload row) (payload (get-in stock [:by-id id])))
               (label-step ctx id))
      (every? #(label-step ctx %) (:scope-path row)))))


(defn- reader-relays
  "A native child may now receive its input from a declared field on its
   immediate caller. An optional relay must expose the same untyped
   field at the parent, with no change to identity or presence."
  [ctx owner analysis]
  (let [optional (into #{} (keep (fn [{:keys [kind type required required-now? whole-bindable? address]}]
                                   (when (and (= :input-field kind) (= :any type) whole-bindable?
                                              (false? required) (false? required-now?))
                                     address)))
                       (vals (get-in analysis [:public-input :routes])))]
    (into {}
          (keep (fn [{[[root via] path :as from] :from [[parent prefix] target :as source] :source
                      :keys [required? actual-type]}]
                  (let [binding (get-in analysis [:scopes via :bindings from])]
                    (when (and (= owner root parent) (seq via)
                               (or (and required? (= prefix (pop via)))
                                   (and (false? required?) (= :any actual-type) (optional source)
                                        (or (and (= path target) (= prefix (pop via)))
                                            (installed-relay? ctx analysis binding via prefix path target))))
                               (= 1 (count path) (count target))
                               (= :projection (get-in binding [:expression :kind]))
                               (= actual-type (:expected-type binding))
                               (label-step ctx (peek via)))
                      [[via path] [prefix target]]))))
          (:projections analysis))))


(defn- hidden-writer-reads
  [analysis owner slot]
  (for [{:keys [from role] origin :source} (:input-routes analysis)
        :when (and (= :dependency-input role) (= [[owner []] [slot]] origin)
                   (contains? (:hidden-input-addresses analysis) from)
                   (= owner (ffirst from)) (= [slot] (second from)))]
    {:scope-path (second (first from)) :target-path [slot]}))


(defn- shared-reference-readers
  "Verify the union of existing and missing addresses against the original
   writer trace. Installed families may have multiple visible aliases and
   no hidden read when every alias has a distinct field identity."
  [{:keys [list-paths] :as ctx} trial owner analysis slot]
  (when (and list-paths (= :checked (:status analysis)) (not (rejects-nil-branch? analysis)))
    (let [[writer & more] (filter #(and (= [] (:scope-path %)) (= [slot] (:target-path %)))
                                  (get-in trial [:bindings owner]))
          field (get-in trial [:fields slot :name])
          reads (hidden-writer-reads analysis owner slot)
          missing (for [[path {:keys [kind address whole-bindable?]}] (get-in analysis [:public-input :routes])
                        :let [[[root via] target] address]
                        :when (and (= :input-field kind) whole-bindable? (= owner root) (seq via)
                                   (= 1 (count target)) (not= [slot] target) (= (keyword field) (peek path)))]
                    {:id (migration/derived-id :public-reader owner via target) :fn-id owner
                     :scope-path via :target-path target :value-present false :expression-kind "projection"
                     :projection-scope-path [] :projection-path [slot]})]
      (when (and writer (empty? more) (= "ref" (:expression-kind writer)) (uuid? (:ref-fn-id writer))
                 (string? field) (or (seq reads) (and (::installed-readers ctx) (next missing))) (seq missing)
                 (= (:ref-fn-id writer) (get-in ctx [:graph :binding-by-fn-slot [owner slot] :ref-fn-id]))
                 (let [current (current-reader-paths ctx missing)
                       origin {:fn-id owner :binding-id (:id writer) :slot-id slot}
                       paths (concat reads missing)]
                   (or (matching-ports? (cond-> current (seq reads) (assoc ::writer-analysis analysis)) origin paths)
                       (when-let [relays (not-empty (reader-relays ctx owner analysis))]
                         (matching-ports? (assoc current :reader-relays relays) origin paths))
                       (when (::installed-readers ctx)
                         (let [installed (fn [id]
                                           (let [local (get-in ctx [:target :by-id id])]
                                             (when (and local (migration/same-edn? (payload local)
                                                                                   (payload (get-in ctx [:stock :by-id id]))))
                                               (label-step ctx id))))
                               aliases (operand-readers/alias-relays ctx owner analysis installed)]
                           (and (seq aliases) (matching-ports? (assoc current :reader-relays aliases) origin paths)))))))
        missing))))


(defn- shared-member
  "A reference writer can predate a retargeted sibling. Restore the
   membership at the writer's event and each read at its own call site."
  [{:keys [installed original stock root projected histories] :as ctx} trial trusted id]
  (let [owner (get-in trial [:fns id])
        input (:input-type-fn-id owner)
        existing (set (map :id (get-in trial [:members input])))
        [member & more] (remove #(existing (:id %)) (get-in stock [:members input]))
        slot (:slot-id member)
        rows (get-in trial [:bindings id])
        [writer & extra] (filter #(= [slot] (:target-path %)) rows)
        [changed & others] (filter #(next (projected (:id %))) rows)
        frame {:owner id :input input :members [member]}]
    (when (and input member (empty? more) (member? member) (not (:org-id owner)) (not (:branch-local? owner))
               writer (empty? extra) (= [] (:scope-path writer)) (= "ref" (:expression-kind writer))
               changed (empty? others) (not= writer changed) (installed id)
               (migration/same-edn? (installed id) (original id))
               (revisions/single-root-event root (projected (:id writer))))
      (let [source (revisions/single-root-event root (get-in histories [:binding (:id writer)]))
            amended (add-frame trial frame)]
        (when (and source (= slot (:slot-id source)) (= id (:fn-id source))
                   (migration/same-edn? [(migration/path-binding {} source true)] (projected (:id writer)))
                   (migration/same-edn? (contract stock id) (contract amended id)))
          (let [analysis (checked-analysis amended trusted id)
                readers (shared-reference-readers ctx amended id analysis slot)]
            (when (some #{(:id changed)} (mapcat :scope-path readers))
              (when-let [events (original-events (assoc ctx :current-projections? true) (installed id) readers)]
                (assoc frame :events events :shared-readers (set readers) :births {slot source})))))))))


(defn- inherited-alias-default
  "An archived rename can leave both the alias and the inherited name
   public. Preserve the original binding as a default, not a forced read."
  [graph trial id frame]
  (let [[{:keys [target-path projection-path] :as row} & more] (get-in trial [:bindings id])
        local-field (first projection-path)
        field (get-in graph [:slot-map local-field])
        parent (get-in graph [:slot-map (first target-path)])
        original (first (get-in graph [:bindings-by-fn id]))
        edit (get-in frame [:edits (:id row)])]
    (when (and row (empty? more) (empty? (:routes frame)) (empty? (:transition frame))
               (= 1 (count (:edits frame))) (= 1 (count (get-in graph [:fn-map id :parent-ids])))
               (nil? (get-in graph [:fn-map id :lambda-params]))
               (= [local-field] (mapv :slot-id (get-in graph [:fn-slots-by-fn id])))
               (= [(:id row)] (mapv :id (get-in graph [:bindings-by-fn id])))
               (false? (:value-present original))
               (not-any? some? (map original [:value :type-override-fn-id :ref-fn-id :resolver-fn-id :required
                                              :terminal :list-closed :list-append :override-kind]))
               (= target-path [(:source-slot-id field)] [(:id parent)] [(:slot-id original)])
               (uuid? (:type-fn-id field)) (= (:type-fn-id field) (:type-fn-id parent))
               (= projection-path [(:id field)]) (false? (:required field))
               (= [] (:scope-path row)) (false? (:value-present row))
               (= edit {:expression-kind "projection" :projection-scope-path [] :projection-path projection-path})
               (= [(keyword (:name field)) (keyword (:name parent))] (:names (surface/surface-names id graph))))
      (assoc-in frame [:edits (:id row) :expression-kind] nil))))


(defn- restore-alias-default
  [ctx graph trial trusted id frame]
  (when-let [amended (inherited-alias-default graph trial id frame)]
    (when (and (original-events ctx (get-in ctx [:installed id]) nil)
               (revisions/single-root-event (:root ctx) (get-in ctx [:projected (ffirst (:edits amended))]))
               (= :ordered (checked-inputs ctx graph (add-frame trial amended) trusted id)))
      {:match :ordered :frame amended})))


(defn- named-parameters?
  "A callback can also accept optional arguments when invoked by name.
   Its positional parameters must still be exactly the required inputs."
  [params entries fields]
  (and (seq params) (= (count entries) (count fields))
       (not-any? :captured? entries)
       (= (mapv keyword params) (mapv :ext-name (remove :optional? entries)))
       (every? (fn [[entry field]]
                 (and (boolean? (:optional? entry))
                      (= (:ext-name entry) (:name field))
                      (= :input-field (:kind field))
                      (= (not (:optional? entry)) (:required field) (:required-now? field))))
               (map vector entries fields))))


(defn- shared-label-event
  "One named field and all its public projections must become visible
   together. Verify the retargeted call against its full original history."
  [ctx frame labels]
  (let [[leader & more] (filter :public-name labels)
        path (:scope-path leader)
        [changed & others] (filter #(next (get-in ctx [:projected %])) path)
        edge (if (seq (:routes frame)) (first path) changed)
        source (juxt :scope-path :target-path)
        reads (juxt :projection-scope-path :projection-path)]
    (when (and edge (next labels) (empty? more)
               (every? #(and (:public-root %) (route? %)
                             (or (= leader %) (and (= "projection" (:expression-kind %))
                                                   (= (source leader) (reads %))))) labels))
      (when-let [event (current-label-step ctx [leader] edge)]
        (if (seq (:routes frame))
          (when (and (= (:owner frame) (:fn-id event))
                     (or (some #(= (:id %) (:id event)) (:events frame))
                         ;; The membership and its readers belong to the first
                         ;; version. Only public labels follow the replacement.
                         (and (= event (::writer-current ctx)) (= edge (::writer ctx))
                              (some #{(::writer-birth ctx)} (:events frame))))
                     (original-events (assoc ctx :current-projections? true)
                                      (get-in ctx [:installed (:owner frame)]) (:routes frame)))
            event)
          ;; A public-only frame may pass through a changed nested call.
          ;; The root has no writer edits and the nested edge has its own history.
          (when (and (empty? others) (not= (:owner frame) (:fn-id event))
                     (every? #(= (:owner frame) (:fn-id %)) labels)
                     (seq (:events frame)) (not-any? frame [:edits :members :constraint :defaults]))
            event))))))


(defn- independent-labels?
  "A public name on an unchanged path is independent of a retargeted
   sibling. Recheck the sibling's history using the original projections."
  [{:keys [installed] :as ctx} {:keys [owner routes events]} labels]
  (when (and (seq events) (some :input-binding-id events) (root-projections? routes)
             (every? #(and (= owner (:fn-id %)) (:public-name %) (route? %)
                           (nil? (:expression-kind %))
                           (every? (partial label-step ctx) (:scope-path %))) labels))
    (migration/same-edn? events (original-events (assoc ctx :current-projections? true) (installed owner) routes))))


(defn- restore-input-names
  "An inherited reader can expose a group instead of the original names.
   Add only unoccupied public names, then compile the exact amended frame."
  [{:keys [projected installed] :as ctx} graph trial trusted id frame]
  (when (and frame (get-in graph [:fn-map id])
             (not-any? :public-name (get-in trial [:bindings id])))
    (let [entries (surface/public-free-entries id graph)
          params (get-in graph [:fn-map id :lambda-params])]
      (when (and (seq entries) (or (and (= 1 (count entries)) (:captured? (first entries)))
                                   (= (set (map :ext-name entries)) (:accepted (surface/surface-names id graph)))))
        (let [analysis (if-let [pending (::trial-analysis ctx)] @pending (checked-analysis trial trusted id))
              shared (mapcat #(shared-reference-readers ctx trial id analysis (:slot-id %)) (:members frame))
              optional (when-let [uses (:list-paths ctx)]
                         (public/optional-input-readers id entries analysis graph @uses))
              readers (ordered (concat shared optional))
              exposed (if (seq readers)
                        (checked-analysis (add-frame trial {:owner id :routes readers :input (:input frame)}) trusted id)
                        analysis)
              labels (into readers (or (when-let [ports (captured-port graph id entries exposed)]
                                         (captured-labels id ports exposed))
                                       (shared-callback-labels graph id entries exposed)
                                       (public/projected-labels id entries exposed)
                                       (when-let [uses (:list-paths ctx)]
                                         (public/supplied-labels id entries
                                                                 (cond-> exposed (::alias-peers ctx) (assoc ::public/alias-peers true))
                                                                 graph @uses))))
              occupied (set (map (juxt :scope-path :target-path) (get-in trial [:bindings id])))
              shared-event (shared-label-event ctx frame labels)
              steps (into {} (map (fn [edge]
                                    [edge (or (label-step ctx edge)
                                              (when (= edge (:input-binding-id shared-event)) shared-event)
                                              (current-label-step ctx labels edge)
                                              (replaced-reader-step ctx labels edge)
                                              (when (and (= edge (::writer ctx)) (some #{edge} (mapcat :scope-path shared))
                                                         (not-any? #{edge} (mapcat :projection-scope-path labels))
                                                         (not-any? #{edge} (mapcat :scope-path (remove (set shared) labels))))
                                                (::writer-current ctx))
                                              (when (and (some #{edge} (mapcat :scope-path shared))
                                                         (not-any? #{edge} (mapcat :scope-path (remove (set shared) labels))))
                                                (current-step (assoc ctx :current-projections? true) shared edge)))]))
                          (mapcat #(concat (:scope-path %) (:projection-scope-path %)) labels))]
          (when (and (seq labels) (if-let [expected (:shared-readers frame)]
                                    (= expected (set shared))
                                    (or shared-event (original-events ctx (installed id) nil)
                                        (independent-labels? ctx frame labels)))
                     (not-any? #(or (projected (:id %)) (get-in trial [:by-id (:id %)])
                                    (occupied [(:scope-path %) (:target-path %)])) labels)
                     (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) (vals steps))
                     (apply = (map (comp class :created-at) (concat (:events frame) (vals steps)))))
            (let [named (add-frame trial {:owner id :routes labels :input (:input frame)})]
              (when-let [match (checked-inputs ctx graph named trusted id)]
                (when (or (nil? params)
                          (and (= match :ordered) (= params (get-in trial [:fns id :lambda-params]))
                               (every? :public-root labels)
                               (or (::mounted-site ctx)
                                   (and (empty? readers)
                                        (named-parameters? params entries
                                                           (get-in (checked-analysis named trusted id) [:public-input :root :fields]))))))
                  (let [stamp (when shared-event (last (sort-by (juxt :created-at :id) (vals steps))))]
                    {:match match
                     :frame (cond-> (-> frame (update :routes into labels) (update :steps merge steps))
                              stamp (update :adapter-stamps merge (zipmap (map :id labels) (repeat stamp))))}))))))))))


(defn- nested-callback
  "Certify named dependency calls. A root also needs the original order
   and capture evidence across every stored declaration."
  [{:keys [list-paths installed projected] :as ctx} graph trial trusted owner frame]
  (when (and list-paths frame (seq (:routes frame)))
    (let [entries (surface/public-free-entries owner graph)]
      (when (and (some :captured? entries) (or (= 1 (count entries)) (some (complement :captured?) entries)))
        (let [check #(public/nested-callback-labels owner entries (checked-analysis % trusted owner) graph @list-paths)
              labels (check trial)
              named (delay (add-frame trial {:owner owner :routes labels :input (:input frame)}))
              steps (into {} (map (fn [id] [id (label-step ctx id)])) (mapcat :scope-path labels))
              occupied (set (map (juxt :scope-path :target-path) (get-in trial [:bindings owner])))]
          (when (and labels (original-events ctx (installed owner) nil)
                     (every? #(= (:return-type-fn-id %) (get-in trial [:fns owner :return-type-fn-id]))
                             (get-in ctx [:histories :fn owner]))
                     (not-any? #(or (projected (:id %)) (get-in trial [:by-id (:id %)])
                                    (occupied [(:scope-path %) (:target-path %)])) labels)
                     (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) (vals steps))
                     (apply = (map (comp class :created-at) (concat (:events frame) (vals steps))))
                     (or (empty? labels)
                         (= [] (check @named))))
            {:match (if (and (seq labels) (= :captured (checked-inputs ctx graph @named trusted owner)))
                      :captured
                      :named)
             :frame (-> frame (update :routes into labels) (update :steps merge steps))}))))))


(defn- member-version
  [stamp row]
  (merge row (select-keys stamp [:branch-id :change-id :change-revision :created-at :author-id :author-label])
         {:id (migration/derived-id :package-member-version (:id row) (:id stamp))
          :fn-slot-id (:id row)}))


(defn- copied-port-version
  [{:keys [root histories member-events memberships]} owner member version]
  (let [{:keys [id fn-id slot-id position]} member
        origin (memberships id)
        stored (version root (get-in histories [:fn-slot (:id origin)]))
        event (version root (member-events id))]
    (when (and stored event (member? member) (not (:org-id stored))
               (= fn-id (migration/derived-id :input-type owner))
               (= id (migration/derived-id :membership owner (:id origin)))
               (= (:id origin) (:fn-slot-id stored)) (= (:fn-id origin) (:fn-id stored))
               (= [slot-id position nil] (mapv stored [:slot-id :position :input-default]))
               (migration/same-edn? (assoc stored :id (migration/derived-id :membership-version owner (:id stored))
                                           :fn-slot-id id :fn-id fn-id) event))
      event)))


(defn- copied-port-event
  [ctx owner member]
  (copied-port-version ctx owner member revisions/historical-event))


(defn- reordered-aliases?
  "Named aliases may be stored in a different order than in a later
   installation. Compare only nested calls, after checking every copied
   membership, its projection and the original public order."
  [{:keys [installed original stock graph] :as ctx} trial trusted owner]
  (let [[row ports fields :as local] (get installed owner)
        [_ prior :as approved] (get original owner)
        input (get-in trial [:fns owner :input-type-fn-id])
        declared (into {} (map (juxt :id :position)) prior)
        copied #(migration/derived-id :membership owner (:id %))
        positions (into {} (map (juxt copied :position)) ports)
        expected (into {} (map (juxt copied :position)) prior)
        before (get-in stock [:members input])
        after (get-in trial [:members input])]
    (when (and (:member-events ctx) (:memberships ctx) (next ports) (nil? (:lambda-params row)) (= owner (:id row))
               (= (count ports) (count fields) (count prior) (count positions) (count declared))
               (every? nat-int? (vals positions))
               (= (count positions) (count (set (vals positions))))
               (= (set (vals positions)) (set (vals declared))) (not= positions expected)
               (migration/same-edn? (assoc local 1 (mapv #(assoc % :position (declared (:id %))) ports)) approved)
               (= expected (select-keys (into {} (map (juxt :id :position)) before) (keys expected)))
               (every? (fn [{:keys [slot-id position] :as port}]
                         (let [id (copied port)
                               member (some #(when (= id (:id %)) %) after)
                               field (get-in trial [:fields slot-id])]
                           (and (uuid? (:source-slot-id field))
                                (alias-read? (filter #(= [] (:scope-path %)) (get-in trial [:bindings owner])) field)
                                (= slot-id (:slot-id member)) (= position (:position member))
                                (copied-port-event ctx owner member)))) ports))
      (let [adjust #(if-let [position (positions (:id %))] (assoc % :position position) %)]
        (and (same-nested-call? (assoc-in stock [:members input] (mapv adjust before)) trial owner)
             (= :ordered (checked-inputs ctx graph trial trusted owner)))))))


(defn- native-port-retirement
  "A later local declaration can replace an inherited argument in place.
   Retire the redundant generated membership only at that declaration.
   Keep the native field and both original memberships intact."
  [{:keys [target stock memberships installed original histories] :as ctx} trusted owner]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        ports (get-in target [:members input])
        retained (set (map :id (get-in stock [:members input])))
        [physical & others] (remove (comp retained :id) ports)
        slot (:slot-id physical)
        native (get-in memberships [(:id physical) :fn-id])]
    (when (and physical (empty? others) (get trusted native) (string? (get-in target [:fields slot :name])))
      (let [[local & more] (filter #(= slot (get-in target [:fields (:slot-id %) :source-slot-id])) ports)
            declaring (get-in memberships [(:id local) :fn-id])
            field (get-in target [:fields slot])
            replacement (get-in target [:fields (:slot-id local)])
            label (keyword (:name field))
            argument (get-in trusted [native :signature :physical-abi :arguments label])
            early (copied-port-event ctx owner physical)
            stamp (copied-port-event ctx owner local)
            lineage (distinct [owner declaring native])
            born (fn [id deadline]
                   (let [event (revisions/historical-event (:root ctx) (get-in histories [:fn id]))]
                     (and (= id (:fn-id event))
                          (= (class (:created-at event)) (class (:created-at deadline)))
                          (not (pos? (compare (:created-at event) (:created-at deadline)))))))
            events (original-events ctx (installed owner) nil)]
        (when (and local (empty? more) early stamp events
                   (born native early) (born declaring stamp) (born owner stamp)
                   (= 1 (count (filter #(get-in target [:fields (:slot-id %) :source-slot-id]) ports)))
                   (not-any? #(get-in target [:fns % :org-id]) lineage)
                   (= [native] (get-in target [:fns declaring :parent-ids]))
                   (or (= owner declaring) (= [declaring] (get-in target [:fns owner :parent-ids])))
                   (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) lineage)
                   (not-any? :org-id [field replacement])
                   (uuid? (:type-id argument)) (boolean? (:required argument))
                   (every? #(= (:slot-id %) (get-in target [:fields (:slot-id %) :id])) [physical local])
                   (= slot (:field-id argument) (ids/slot-id native label))
                   (= (:type-id argument) (:type-fn-id field))
                   (= (:name field) (:name replacement))
                   (= (:required field) (:required replacement) (:required argument))
                   (= (:slot-id local) (ids/slot-id declaring label))
                   (= (:position physical) (:position local))
                   (= (class (:created-at early)) (class (:created-at stamp)))
                   (neg? (compare (:created-at early) (:created-at stamp)))
                   (not-any? #(and (= slot (:slot-id %)) (some #{(:fn-id %)} lineage))
                             (mapcat val (:binding histories))))
          {:owner owner :input input :events events
           :retirement {:member physical :stamp stamp :replacement (:slot-id local)}})))))


(defn- replaced-native-port
  [{:keys [stock target] :as ctx} trusted owner]
  (when-let [frame (native-port-retirement ctx trusted owner)]
    (when (migration/same-edn? (contract stock owner) (contract (add-frame target frame) owner))
      frame)))


(defn- inherited-retirement
  "When a parent retires an alias, verify the child's independent copy
   against the same source version. Keep its original event intact."
  [{:keys [root histories target memberships member-events] :as ctx} frames owner]
  (let [[parent & other] (get-in target [:fns owner :parent-ids])
        {:keys [member stamp]} (get-in frames [parent :retirement])]
    (when (and member (:input-binding-id stamp) (empty? other))
      (let [input (get-in target [:fns owner :input-type-fn-id])
            origin (memberships (:id member))
            id (migration/derived-id :membership owner (:id origin))
            ports (get-in target [:members input])
            copy (some #(when (= id (:id %)) %) ports)
            saved (revisions/single-root-event root (get-in histories [:fn-slot (:id origin)]))
            event (revisions/single-root-event root (member-events id))]
        (when (and saved event (= origin (memberships id)) (member? copy)
                   (= (payload copy) (assoc (payload member) :id id :fn-id input))
                   (migration/same-edn? (assoc saved :id (migration/derived-id :membership-version owner (:id saved))
                                               :fn-slot-id id :fn-id input) event))
          (let [local (-> ctx
                          (assoc :retired-edge (:input-binding-id stamp))
                          (assoc-in [:target :members input] (remove #{copy} ports)))
                frame (candidate local owner)]
            (when (and frame (not (:retirement frame)))
              (assoc frame :retirement {:member copy :stamp stamp}))))))))


(defn- query-argument
  "The child already writes to the exact name port. Accept a literal
   introduced with that port or in a later local change."
  [{:keys [root installed original histories projected target origins] :as ctx} frames owner]
  (let [[parent & others] (get-in target [:fns owner :parent-ids])
        {:keys [event parameter]} (get-in frames [parent :request])]
    (when (and parameter (empty? others))
      (let [[row & more] (get-in target [:bindings owner])
            id (:id row)
            source (revisions/single-root-event root (get-in histories [:binding id]))
            writer (revisions/single-root-event root (projected id))]
        (when (and row (empty? more) source writer (= owner (:fn-id source) (:fn-id row))
                   (= id (origins [[owner []] [parameter]]) (:binding-id source))
                   (= [parameter] (:target-path row)) (= [] (:scope-path row))
                   (= "value" (:expression-kind row)) (string? (:value row))
                   (= (:value row) (:value source)) (= parameter (:slot-id source))
                   (= (class (:created-at event)) (class (:created-at writer)))
                   (or (neg? (compare (:created-at event) (:created-at writer)))
                       (= (select-keys event [:created-at :change-id :change-revision])
                          (select-keys writer [:created-at :change-id :change-revision])))
                   (migration/same-edn? (migration/path-binding {} source true) writer)
                   (migration/same-edn? (installed owner) (original owner))
                   (original-events ctx (installed owner) nil))
          {:owner owner :input (get-in target [:fns owner :input-type-fn-id]) :argument id})))))


(defn- request-annotation
  "Keep a child's empty annotation when a parent replaces the physical
   request slot. The annotation follows the parent at its actual revision."
  [{:keys [installed original projected histories root target origins stock]} owner parent member stamp]
  (let [[row & more] (get-in target [:bindings owner])
        [route & others] (:routes parent)
        {:keys [id target-path]} row
        field (:slot-id member)
        [slot] target-path
        source (revisions/single-root-event root (get-in histories [:binding id]))
        event (revisions/single-root-event root (get projected id))
        local (get installed owner)
        edit {:target-path [field]}
        updated (merge row edit)]
    (when (and row (empty? more) (uuid? id) (uuid? slot) source event
               (= {:id id :fn-id owner :scope-path [] :target-path [slot] :value-present false} (payload row))
               (= [{:id id :fn-id owner :slot-id slot :value-present false}] (get local 3))
               (migration/same-edn? (assoc local 3 []) (get original owner))
               (empty? (get-in stock [:bindings owner]))
               (= id (:binding-id source) (:input-binding-id event) (get origins [[owner []] target-path]))
               (not (get origins [[owner []] [field]]))
               (migration/same-edn? (migration/path-binding {} source true) event)
               (= (class (:created-at source)) (class (:created-at stamp)))
               (neg? (compare (:created-at source) (:created-at stamp)))
               (= "request" (get-in target [:fields slot :name]) (get-in stock [:fields field :name]))
               route (empty? others) (= "projection" (:expression-kind route))
               (= target-path (:target-path route)) (= [] (:projection-scope-path route))
               (= [field] (:projection-path route)))
      {:owner owner :input (:fn-id member) :members [member] :births {field stamp}
       :edits {id edit} :request-annotation (payload updated)
       :transition (ordinary/projection-version stamp (dissoc updated :author-id :author-label))})))


(defn- inherited-request
  "Introduce the inherited port when both owner and parent reader exist.
   If a child wrote the old address earlier, preserve that historical write
   and emit the new address as part of the parent change."
  [{:keys [target root histories member-events stock] :as ctx} frames owner]
  (let [{:keys [parent-ids input-type-fn-id]} (get-in target [:fns owner])
        parent (first parent-ids)
        {:keys [field event]} (get-in frames [parent :request])]
    (when (and field (= [parent] parent-ids))
      (let [input input-type-fn-id
            ports (get-in target [:members input])
            member (:membership (query/request-port parent input ports nil))
            birth (revisions/single-root-event root (get-in histories [:fn owner]))]
        (when (and birth (= (class (:created-at birth)) (class (:created-at event)))
                   (not (member-events (:id member)))
                   (some #(= member (payload %)) (get-in stock [:members input]))
                   (not-any? #(= "request" (get-in target [:fields (:slot-id %) :name])) ports))
          (let [stamp (last (sort-by :created-at [birth event]))
                context (-> ctx
                            (assoc :inherited-slot (:id field))
                            (assoc-in [:target :fields (:id field)] field)
                            (update-in [:target :members input] conj member)
                            (assoc-in [:member-events (:id member)] [(member-version stamp member)]))
                frame (candidate context owner)
                [[id edit] & more] (seq (:edits frame))
                writer (get-in target [:by-id id])
                original (first (get-in histories [:binding id]))]
            (or (request-annotation ctx owner (frames parent) member stamp)
                (when (and (empty? more) (empty? (:members frame)) (empty? (:routes frame))
                           (= {:target-path [(:id field)]} edit)
                           (= "ref" (:expression-kind writer))
                           (= (:target-path writer) (:target-path (first (get-in frames [parent :routes]))))
                           (not (pos? (compare (:created-at birth) (:created-at original)))))
                  (cond-> (assoc frame :members [member] :births {(:id field) stamp})
                    (neg? (compare (:created-at original) (:created-at stamp)))
                    (assoc :transition (ordinary/projection-version stamp (merge (dissoc writer :author-id :author-label) edit))))))))))))


(defn- install
  [plan {:keys [members routes events steps slots births retirement adapter-stamps labels prior-readers]}]
  (let [rows (concat routes labels)
        member-stamp (fn [row] (or (get births (:slot-id row)) (some #(when (= (:slot-id row) (:slot-id %)) %) events) (first events)))]
    (-> plan
        (cond-> (seq slots) (update-in [:additions :slot] into (ordered (vals slots))))
        (update-in [:additions :fn-slot] into members)
        (update-in [:additions :fn-slot-version] into (map #(member-version (member-stamp %) %) members))
        (cond-> retirement
          (update-in [:additions :fn-slot-version] conj
                     (assoc (member-version (:stamp retirement) (:member retirement))
                            :deleted-at (get-in retirement [:stamp :created-at]))))
        (update-in [:additions :input-binding] into rows)
        (cond-> (seq prior-readers) (update-in [:additions :input-binding-version] into prior-readers))
        (update-in [:additions :input-binding-version] into
                   (map (fn [route]
                          (let [stamp (or (get adapter-stamps (:id route)) (route-stamp events steps births route))]
                            (ordinary/projection-version stamp route)))
                        rows))
        (update-in [:mapping :binding-origins] into
                   (map (fn [{:keys [id fn-id scope-path target-path]}] [[[fn-id scope-path] target-path] id])) routes)
        ;; A label can also annotate an existing writer. Only an otherwise
        ;; unoccupied port takes its identity from the label.
        (update-in [:mapping :binding-origins]
                   (fn [origins]
                     (reduce (fn [out {:keys [fn-id scope-path target-path id]}]
                               (let [address [[fn-id scope-path] target-path]]
                                 (if (contains? out address) out (assoc out address id))))
                             origins labels))))))


(defn- projection-leaves
  "Follow whole-field projections from an installed writer. Stop at
   the last argument before local projections into native ports."
  [owner path projections]
  (let [out (group-by :source (remove #(= (first (:source %)) (first (:from %))) projections))]
    (loop [pending [[[owner []] path]] visited #{} leaves []]
      (if-let [[[root via] target :as address] (peek pending)]
        (when (and (= owner root) (= 1 (count target)) (not (visited address)))
          (let [next-reads (out address)]
            (recur (into (pop pending) (map :from) next-reads) (conj visited address)
                   (cond-> leaves
                     (and (seq via) (empty? next-reads)) (conj {:scope-path via :target-path target})))))
        leaves))))


(defn- captured-annotation?
  [{:keys [root histories projected origins graph]} trial trusted {:keys [fn-id id slot-id type-override-fn-id] :as row}]
  (when (and (uuid? type-override-fn-id) (= id (origins [[fn-id []] [slot-id]]))
             (= #{:id :fn-id :slot-id :value-present :type-override-fn-id} (set (keys (payload row))))
             (false? (:value-present row)))
    (let [source (revisions/single-root-event root (get-in histories [:binding id]))
          event (revisions/single-root-event root (projected id))]
      (and source event (= id (:binding-id source)) (= fn-id (:fn-id source)) (= slot-id (:slot-id source))
           (= type-override-fn-id (:type-override-fn-id source))
           (migration/same-edn? (migration/path-binding {} source true) event)
           (migration/same-edn? (payload (migration/path-binding {} row false)) (payload (get-in trial [:by-id id])))
           (when-let [analysis (checked-analysis trial trusted fn-id)]
             (and (= [[fn-id []] [slot-id]] (get-in analysis [:public-input :root :fields 0 :address]))
                  (get (captured-port graph fn-id (surface/public-free-entries fn-id graph) analysis) slot-id)))))))


(defn- inherited-links
  "A dependency can consume a declared field directly without materializing
   a projection. Include only hidden reads of that same field from an ancestor."
  [owner {:keys [input-routes projections hidden-input-addresses]}]
  (into projections (filter (partial public/hidden-dependency? owner hidden-input-addresses)) input-routes))


(defn- same-writer-event?
  "A restored type annotation can repeat the declared field type. No other
   part of the archived writer or its event may change."
  [ctx source event writer]
  (let [original (migration/path-binding {} source true)
        declared (:type-override-fn-id writer)]
    (or (migration/same-edn? original event)
        (and (nil? (:type-override-fn-id original))
             (= declared (get-in ctx [:stock :by-id (:id writer) :type-override-fn-id]))
             (or (declared-type? ctx writer)
                 (= [(:id writer) declared] (:checked-annotation ctx)))
             (migration/same-edn? (assoc original :type-override-fn-id declared) event)))))


(defn- direct-writer-capture?
  "Trace a single lexical reference directly into the caller's callback.
   Require the same physical port, resolved closure and unchanged family."
  [{:keys [graph fixed]} {:keys [fn-id slot-id binding-id] :as event} analysis]
  (let [writer (get-in graph [:binding-by-fn-slot [fn-id slot-id]])
        trace (routes/reference-reader-index graph fn-id writer {})
        [reader & more] (mapcat val (filter #(= binding-id (:binding-id (key %))) (:readers-by-origin trace)))
        [[_ port target edge] & others] (:callbacks reader)
        site [[fn-id []] [port]]
        closure (get-in analysis [:closures site])
        capture {:from [[fn-id [edge]] [slot-id]] :source [[fn-id []] [slot-id]]
                 :via edge :role :capture :required? true}]
    (and fixed (= binding-id (:id writer)) (:complete? trace) reader (empty? more)
         (= [edge] (:uses reader)) (empty? others) (direct-capture? fn-id analysis target slot-id reader)
         (= [capture] (:captures closure)) (empty? (:external-captures closure))
         (= [capture] (map #(dissoc % :actual-type)
                           (filter #(= (:source capture) (:source %)) (:input-routes analysis))))
         (@fixed fn-id event))))


(defn- inherited-reads?
  [{:keys [root histories projected origins fixed] :as ctx} trial trusted {:keys [fn-id id slot-id ref-fn-id]}]
  (let [source (revisions/single-root-event root (get-in histories [:binding id]))
        event (revisions/single-root-event root (projected id))
        writer (get-in trial [:by-id id])
        address [[fn-id []] [slot-id]]]
    (and source event (uuid? ref-fn-id) (= id (:binding-id source) (origins address))
         (= fn-id (:fn-id source) (:fn-id writer)) (= slot-id (:slot-id source))
         (= ref-fn-id (:ref-fn-id source) (:ref-fn-id writer))
         (= "ref" (:expression-kind writer)) (= [] (:scope-path writer)) (= [slot-id] (:target-path writer))
         (same-writer-event? ctx source event writer)
         (when-let [analysis (checked-analysis trial trusted fn-id)]
           (let [leaves (projection-leaves fn-id [slot-id] (inherited-links fn-id analysis))
                 dependency? (fn [mode]
                               (some #(and (= address (:from %)) (= id (:binding-id %)) (= mode (:mode %))
                                           (= ref-fn-id (:target-fn-id %))) (:dependencies analysis)))
                 [parent & more] (get-in trial [:fns fn-id :parent-ids])]
             (if (dependency? :graph-callable)
               (and parent (empty? more)
                    (true? (get-in analysis [:scopes [] :bindings address :reference :capture-resolved?]))
                    (public/inherited-callable? (:graph ctx) analysis parent slot-id leaves))
               (and (dependency? :value)
                    (cond
                      (empty? leaves) (direct-writer-capture? ctx source analysis)
                      (matching-ports? ctx source leaves)
                      (or (and fixed (@fixed fn-id source))
                          (reader-history/stable-inherited? ctx source leaves))
                      :else
                      (or (when-let [original (optional-routes/inherited-reader ctx trial source leaves)]
                            (and (matching-ports? ctx source original)
                                 (reader-history/stable-inherited? ctx source original)))
                          (reader-history/stable-nested? ctx source analysis leaves))))))))))


(defn- late-alias
  "An empty writer can predate its only alias. Keep its original version
   open until the membership exists, then project at that exact event."
  [{:keys [installed original target stock root histories projected origins] :as ctx} id]
  (let [{:keys [fn-id target-path] :as row} (get-in target [:by-id id])
        input (get-in target [:fns fn-id :input-type-fn-id])
        [owner [member :as members] [field :as fields] [writer :as writers] items :as local] (installed fn-id)
        copy (migration/derived-id :membership fn-id (:id member))
        port (some #(when (= copy (:id %)) %) (get-in target [:members input]))
        source (revisions/historical-event root (get-in histories [:binding id]))
        birth (when port (copied-port-event ctx fn-id port))
        edit {:expression-kind "projection" :projection-scope-path [] :projection-path [(:id field)]}
        frame {:owner fn-id :input input :edits {id edit}}]
    (when (and owner input source birth (not (:org-id owner)) (not (get-in target [:fns fn-id :branch-local?]))
               (= 1 (count members) (count fields) (count writers)) (empty? items)
               (= fn-id (:id owner) (:fn-id member) (:fn-id source)) (= id (:id writer) (:binding-id source))
               (= (:id field) (:slot-id member) (:slot-id port)) (uuid? (:source-slot-id field))
               (= target-path [(:source-slot-id field)] [(:slot-id source)])
               (= id (get origins [[fn-id []] target-path]))
               (= {:id id :fn-id fn-id :scope-path [] :target-path target-path :value-present false} (payload row))
               (= (class (:created-at source)) (class (:created-at birth)))
               (neg? (compare (:created-at source) (:created-at birth)))
               (migration/same-edn? local (original fn-id)) (original-events ctx local nil)
               (migration/same-edn? (payload row) (payload (migration/path-binding {} writer false)))
               (migration/same-edn? [(migration/path-binding {} source true)] (projected id))
               (= [[(:id field) false]] (mapv (juxt :slot-id :optional?) (surface/public-free-entries fn-id (:graph ctx))))
               (migration/same-edn? (contract stock fn-id) (contract (add-frame target frame) fn-id)))
      (assoc frame :late-alias id :transition (ordinary/projection-version birth (merge (payload row) edit))))))


(defn- covered?
  [frames checked inherited reads? bindings {:keys [id code]}]
  (case code
    :rename-atomic-origin-required
    (let [owner (:fn-id (bindings id))]
      (and (checked owner) (= id (:late-alias (frames owner)))))
    :rename-projection-required (and (checked id)
                                     (or (inherited id) (get-in frames [id :retirement :replacement]) (seq (:routes (frames id)))
                                         (some :projection-path (vals (:edits (frames id))))))
    :cross-reference-input
    (let [{:keys [fn-id slot-id]} (bindings id)
          {:keys [members routes edits]} (frames fn-id)]
      (and (checked fn-id)
           (or (= id (:argument (frames fn-id)))
               (get-in edits [id :target-path]) (seq (get-in edits [id :scope-path]))
               (and (some #(= slot-id (:slot-id %)) members)
                    (or (some #(and (= [] (:projection-scope-path %)) (= [slot-id] (:projection-path %))) routes)
                        (reads? (bindings id)))))))
    false))


(defn- public-routes-only?
  [{:keys [routes members edits defaults slots constraint retirement request transition input-revision]}]
  (and (not (or retirement request transition input-revision))
       (every? :public-root routes)
       (not-any? seq [members edits defaults slots]) (nil? constraint)))


(defn- only-public-names?
  [frame]
  (and (public-routes-only? frame) (not-any? :expression-kind (:routes frame))))


(defn- invocation-frames
  "Analysis excludes a helper's public-root rows in both inherited and
   nested calls. Leave those rows for the helper's own independent proof."
  [frames owner dependencies]
  (into #{} (remove (fn [id]
                      (let [frame (frames id)]
                        (and (not= owner id) (seq (:routes frame)) (public-routes-only? frame)))))
        dependencies))


(defn- label-frame?
  "Public names apply only at the root of a call. Restoring one must not
   require changing the implementation of the owner or any of its helpers."
  [frame]
  (and (seq (:routes frame)) (only-public-names? frame)))


(defn- shared-label-frame?
  "A root label may feed several occurrences of the very same archived
   slot. Nested calls ignore public-root rows. Do not infer sharing from
   a common name, or change any reader outside the named invocation."
  [graph id {:keys [owner routes request transition input-revision] :as frame}]
  (let [labels (filterv :public-name routes)
        readers (remove :public-name routes)
        addresses (set (map (juxt :scope-path :target-path) labels))]
    (when (and (= owner id) (not (or request transition input-revision))
               (seq readers) (label-frame? (assoc frame :routes labels))
               (every? #(and (:public-root %) (route? %) (= 1 (count (:target-path %)))) routes)
               (every? #(and (= "projection" (:expression-kind %))
                             (= (:target-path %) (:projection-path %))
                             (not= (:scope-path %) (:projection-scope-path %))
                             (addresses [(:projection-scope-path %) (:projection-path %)])) readers)
               (get-in graph [:fn-map id]))
      (let [entries (surface/public-free-entries id graph)
            params (get-in graph [:fn-map id :lambda-params])]
        (and (not-any? :captured? entries)
             ;; A callback may also be invoked by name. Do not convert a
             ;; capture into an argument or change positional parameter order.
             (or (nil? params)
                 (and (seq params) (= (mapv keyword params) (mapv :ext-name entries)
                                      (:names (surface/surface-names id graph)))))
             (= (count labels) (count entries) (count addresses))
             (= (set (map (juxt :slot-id :ext-name) entries))
                (set (map (juxt (comp first :target-path) (comp keyword :public-name)) labels))))))))


(defn- shared-label-owners
  [ctx graph trial trusted frames roots compatible?]
  (let [shared? (memoize (fn [id] (and (not (roots id)) (shared-label-frame? graph id (frames id)))))
        eligible? (memoize (fn [id]
                             (and (compatible? id)
                                  (or (not (frames id))
                                      (and (not (roots id)) (label-frame? (frames id)))
                                      (shared? id)))))]
    (into #{} (filter (fn [id]
                        (and (or (shared? id) (label-frame? (frames id)))
                             (when-let [deps (matched-closure trial eligible? id)]
                               (and (some shared? deps)
                                    (= :ordered (checked-inputs ctx graph trial trusted id)))))))
          (keys frames))))


(defn- default-labels
  "An existing field can acquire a published omission default and expose
   a nested name together. Require a checked, ordered surface with only
   new public names and no changes to any writer or membership address."
  [frames roots compatible? tested]
  (reduce-kv
    (fn [result id {:keys [defaults routes members slots edits retirement]}]
      (if (and (seq defaults) (every? #{{:input-default {:value nil}}} (vals defaults))
               (not-any? seq [routes members slots edits]) (nil? retirement)
               (not (roots id)) (compatible? id))
        (let [{:keys [match frame]} (tested id)]
          (if (and (= :ordered match) (label-frame? (dissoc frame :defaults :constraint)))
            (assoc result id (dissoc frame :defaults :constraint))
            result))
        result))
    frames frames))


(defn- typed-labels?
  "An unbound sequence annotation stores only the physical sequence ID.
   Restore its element type even without new labels when the pinned package
   proves the same port and the complete amended surface checks."
  [trial owner {:keys [constraint] :as frame}]
  (when (and (receipt/binding-domains? constraint) (empty? (second constraint))
             (only-public-names? (dissoc frame :constraint)))
    (let [[{:keys [id scope target fk domain] :as entry} & more] (receipt/bindings constraint)
          row (get-in trial [:by-id id])]
      (and entry (empty? more) (types/list-type? domain)
           (= owner (:owner entry) (:fn-id row)) (= [] scope (:scope-path row))
           (= target (:target-path row)) (= 1 (count target))
           (= (ids/primitive-fn-id :sequence) fk (:type-override-fn-id row))
           (false? (:value-present row)) (nil? (:expression-kind row))
           (not-any? row [:value :ref-fn-id :resolver-fn-id :projection-path :org-id])))))


(defn- public-owners
  [trial frames roots compatible? inputs]
  (let [eligible? (memoize (fn [id]
                             (and (compatible? id)
                                  (or (not (frames id))
                                      (and (not (roots id)) (label-frame? (frames id)))))))]
    (into #{} (keep (fn [[id frame]]
                      (when (and (or (and (label-frame? frame) (matched-closure trial eligible? id))
                                     (and (not (roots id)) (compatible? id) (typed-labels? trial id frame)
                                          (matched-closure trial #(or (= id %) (eligible? %)) id)))
                                 (= :ordered (inputs id)))
                        id))) frames)))


(defn- apply-writer-edits
  [plan edits transitions]
  (let [immediate (apply dissoc edits (map :input-binding-id transitions))]
    (-> plan
        (update-in [:additions :input-binding] #(mapv (partial project edits :id) %))
        (update-in [:additions :input-binding-version]
                   #(into (mapv (partial project immediate :input-binding-id) %) transitions)))))


(defn- delegate-revision
  "Keep the original generic slot. Publish its opaque callback domain on
   the generated input only when the guarded invoke writer becomes live."
  [{:keys [target root input-events projected] :as ctx} owner input writer parameter]
  (let [field (get-in target [:fields parameter])
        revision (history/revision field)
        [member & more] (filter #(= parameter (:slot-id %)) (get-in target [:members input]))
        birth (revisions/single-root-event root (input-events input))
        call (revisions/single-root-event root (projected writer))
        port (when member (copied-port-event ctx owner member))]
    (when (and birth port call (empty? more) (nil? (:constraint birth))
               (nil? (get-in target [:fns input :constraint]))
               (= :any (:after revision)) (= '[:fn {:arg a} b] (:before revision))
               (= (:type-fn-id field) (records/resolve-type-ref (:before revision) {}))
               (= false (:before-required revision) (:required field))
               (= parameter (history/revision-id field)) (= owner (:fn-id call))
               (= writer (:input-binding-id call))
               (= (class (:created-at birth)) (class (:created-at port)) (class (:created-at call)))
               (neg? (compare (:created-at birth) (:created-at call)))
               (not (pos? (compare (:created-at port) (:created-at call)))))
      (let [token (history/token (with-meta field {::history/logical-type :any}))
            entry [(str parameter) (str (:type-fn-id field)) (str (:id member)) (:position member) token]]
        (merge birth (select-keys call [:branch-id :change-id :change-revision :created-at :author-id :author-label])
               {:id (migration/derived-id :delegate-input-version input (:id call))
                :constraint [receipt/tag [entry]]})))))


(defn- local-delegate
  [{:keys [target installed] :as ctx} graph trusted owner]
  (when-let [{:keys [writer parameter type-id]} (delegates/evidence ctx owner trusted)]
    (let [row (get-in target [:by-id writer])
          projection (assoc row :expression-kind "projection" :projection-scope-path [] :projection-path [parameter])
          [_ edit] (direct-route ctx row projection)
          events (original-events ctx (installed owner) nil)
          input (get-in target [:fns owner :input-type-fn-id])]
      (when (and edit events input)
        (let [revision (delegate-revision ctx owner input writer parameter)
              frame (cond-> {:owner owner :input input :events events :edits {writer (assoc edit :type-override-fn-id type-id)}}
                      revision (assoc :constraint (:constraint revision) :input-revision revision))
              trial (add-frame target frame)
              checked (restore-input-names ctx graph trial trusted owner frame)]
          (when (= :ordered (:match checked))
            (assoc (:frame checked) :local-delegate? true)))))))


(defn- public-only
  "A stock implementation may already match while its individual nested
   readers still appear as separate inputs. Only the public call can change."
  [{:keys [installed original] :as ctx} graph trial trusted id]
  (let [owner (get-in trial [:fns id])
        source (installed id)]
    (when (and source (not (:org-id owner)) (not (:branch-local? owner))
               (migration/same-edn? source (original id)))
      (when-let [events (original-events ctx source nil)]
        (let [frame {:owner id :input (:input-type-fn-id owner) :events events}
              result (restore-input-names ctx graph trial trusted id frame)]
          (when (and (= :ordered (:match result))
                     (some :projection-path (get-in result [:frame :routes])))
            result))))))


(defn- inherited-default
  "Only a copy of the same original membership can inherit its restored
   default. Require the exact parent type token and original version."
  [{:keys [memberships target root member-events] :as ctx} owner approved row desired]
  (let [{parent :fn-id origin :id} (memberships (:id row))
        input (get-in target [:fns parent :input-type-fn-id])
        copy (when origin (migration/derived-id :membership parent origin))
        member (some #(when (= copy (:id %)) %) (get-in target [:members input]))
        event (revisions/single-root-event root (get member-events copy))
        source (revisions/single-root-event root (get-in ctx [:histories :fn-slot origin]))
        entry (some #(when (= copy (:membership-id %)) %)
                    (receipt/entries (get-in target [:fns input :constraint])))]
    (when (and parent (not= owner parent) member event source entry
               (contains? (matched-closure (select-keys target [:fns]) (:fns target) owner) parent)
               (= input (migration/derived-id :input-type parent))
               (= (:slot-id row) (:slot-id member) (:field-id entry))
               (= (:position member) (:position entry))
               (= {:value nil} (:input-default member) (:input-default desired))
               (nil? (:org-id member))
               (migration/same-edn? (assoc source :id (migration/derived-id :membership-version parent (:id source))
                                           :fn-slot-id copy :fn-id input :input-default {:value nil}) event)
               (some #{(assoc entry :membership-id (:id row) :position (:position row))}
                     (receipt/entries (:constraint approved))))
      (omitted-nil ctx owner approved row desired))))


(defn- inherited-record-field?
  "Record parents have no generated input descriptor. Rebase the original
   field evidence only when the child still holds the exact membership copy."
  [{:keys [target stock memberships root histories member-events]} owner row desired entry]
  (let [{parent :fn-id origin :id} (get memberships (:id row))
        record (get-in target [:fns parent])
        field (get-in target [:fields (:slot-id row)])]
    (when (and record (empty? (:parent-ids record))
               (not-any? record [:input-type-fn-id :base-fn-id :return-type-fn-id :org-id])
               (contains? (matched-closure (select-keys target [:fns]) (:fns target) owner) parent)
               (= (:constraint record) (get-in stock [:fns parent :constraint]))
               (nil? (:input-default row)) (nil? (:org-id row)) (nil? (:org-id field))
               (migration/same-edn? (payload row) (payload desired)))
      (let [source (revisions/single-root-event root (get-in histories [:fn-slot origin]))
            event (revisions/single-root-event root (get member-events (:id row)))
            member (some #(when (= origin (:id %)) %) (get-in target [:members parent]))]
        (and source event member (not-any? :org-id [source member])
             (nil? (:input-default source)) (nil? (:input-default member))
             (= (:id row) (migration/derived-id :membership owner origin) (:membership-id entry))
             (= (:fn-id row) (migration/derived-id :input-type owner))
             (= parent (:fn-id source) (:fn-id member))
             (= origin (:fn-slot-id source))
             (= (:id field) (:field-id entry) (:slot-id row) (:slot-id source) (:slot-id member))
             (= (:position row) (:position source) (:position member) (:position entry))
             (= (:type-fn-id field) (:type-id entry))
             (some #{(assoc entry :membership-id origin)} (receipt/entries (:constraint record)))
             (migration/same-edn? (assoc source :id (migration/derived-id :membership-version owner (:id source))
                                         :fn-slot-id (:id row) :fn-id (:fn-id row)) event))))))


(defn- inherited-input-field?
  "An executable parent and its child each hold a generated copy. Carry
   the type only when both copies still describe the same original event."
  [{:keys [target stock memberships root member-events histories] :as ctx} owner row desired entry]
  (let [{parent :fn-id origin :id :as source} (memberships (:id row))
        input (get-in target [:fns parent :input-type-fn-id])
        copy (when origin (migration/derived-id :membership parent origin))
        member (some #(when (= copy (:id %)) %) (get-in target [:members input]))
        field (get-in target [:fields (:slot-id row)])
        constraint (get-in target [:fns input :constraint])]
    (and parent (not= owner parent) member
         (= input (migration/derived-id :input-type parent) (:fn-id member))
         (not-any? :org-id [field (get-in target [:fns parent]) (get-in target [:fns input])])
         (contains? (matched-closure (select-keys target [:fns]) (:fns target) owner) parent)
         (= source (memberships copy))
         (revisions/single-root-event root (get-in histories [:fn-slot origin]))
         (every? #(revisions/single-root-event root (member-events %)) [copy (:id row)])
         (copied-port-event ctx parent member) (copied-port-event ctx owner row)
         (= (:id row) (:membership-id entry))
         (= (:id field) (:field-id entry) (:slot-id row))
         (= (:position row) (:position entry))
         (= (:type-fn-id field) (:type-id entry))
         (migration/same-edn? (payload row) (payload desired))
         (migration/same-edn? (payload row) (payload (assoc member :id (:id row) :fn-id (:fn-id row))))
         (migration/same-edn? constraint (get-in stock [:fns input :constraint]))
         (some #{(assoc entry :membership-id copy)} (receipt/entries constraint)))))


(defn- inherited-contract
  [{:keys [target stock memberships] :as ctx} id]
  (let [owner (get-in target [:fns id])
        input (:input-type-fn-id owner)
        current (get-in target [:fns input])
        approved (get-in stock [:fns input])
        prior (:constraint current)]
    (when (and input (seq (:parent-ids owner)) (not (:org-id owner))
               (not (:branch-local? owner)) (not= prior (:constraint approved))
               (= (:parent-ids owner) (get-in stock [:fns id :parent-ids])))
      (let [expected (into {} (map (juxt :id identity)) (get-in stock [:members input]))
            defaults (into {} (keep (fn [row]
                                      (when (and (nil? (:input-default row)) (memberships (:id row))
                                                 (= {:value nil} (:input-default (expected (:id row)))))
                                        (inherited-default ctx id approved row (expected (:id row))))))
                           (get-in target [:members input]))
            constraint (:constraint approved)
            prior-ids (set (map :membership-id (receipt/entries prior)))
            rows (into {} (map (juxt :id identity)) (get-in target [:members input]))
            inherited (into (set (keys defaults))
                            (keep (fn [{:keys [membership-id] :as entry}]
                                    (when (and (not (prior-ids membership-id)) (rows membership-id)
                                               (or (inherited-record-field? ctx id (rows membership-id) (expected membership-id) entry)
                                                   (inherited-input-field? ctx id (rows membership-id) (expected membership-id) entry)))
                                      membership-id)))
                            (receipt/entries constraint))]
        ;; A local alias or a generated package reader may still need a
        ;; separate conversion. Never import its type along with the copies.
        (when (and (seq inherited) (precision ctx owner current approved)
                   (= (nth prior 2 nil) (nth constraint 2 nil)))
          (let [retained (into prior-ids inherited)
                selected (update constraint 1 (partial filterv #(retained (parse-uuid (nth % 2)))))]
            (when (and (or (= constraint selected)
                           (and (seq defaults) (= receipt/tag (first constraint))
                                (every? (fn [{:keys [membership-id field-id position type-id]}]
                                          (let [published (expected membership-id)]
                                            (or (retained membership-id)
                                                (and (= input (:fn-id published))
                                                     (= field-id (:slot-id published))
                                                     (= position (:position published))
                                                     (= type-id (get-in stock [:fields field-id :type-fn-id]))
                                                     (or (not (rows membership-id))
                                                         (= id (:fn-id (memberships membership-id))))))))
                                        (receipt/entries constraint))))
                       (migration/same-edn? (vec (second prior))
                                            (filterv #(not (inherited (parse-uuid (nth % 2)))) (second selected)))
                       (= (+ (count inherited) (count (second prior))) (count (second selected))))
              {:input input :owner id :defaults defaults :constraint selected})))))))


(defn- restore-inherited-defaults
  [{:keys [installed] :as ctx} plan]
  (let [repairs (keep #(inherited-contract ctx %) (keys installed))]
    (if (seq repairs)
      (let [defaults (into {} (mapcat :defaults) repairs)
            constraints (into {} (map (fn [{:keys [input constraint]}] [input {:constraint constraint}])) repairs)]
        (-> plan
            (update-in [:additions :fn-slot] #(mapv (partial project defaults :id) %))
            (update-in [:additions :fn-slot-version] #(mapv (partial project defaults :fn-slot-id) %))
            (update-in [:additions :fn] #(mapv (partial project constraints :id) %))
            (update-in [:additions :fn-version] #(mapv (partial project constraints :fn-id) %))
            (assoc-in [:mapping :package-reference] (:pins *reference*))))
      plan)))


(defn- shared-parent-reader
  "A parent can consolidate several uses into a single parameter. A
   child writing the original free slot must then feed that parameter.
   The new reader cannot predate either the writer or the parameter."
  [{:keys [graph stock target root projected] :as ctx} shared owner]
  (let [[parent & more] (get-in target [:fns owner :parent-ids])
        [reader & others] (filter #(and (= [] (:scope-path %)) (= "projection" (:expression-kind %)))
                                  (get-in stock [:bindings owner]))
        [slot] (:target-path reader)
        birth (get-in shared [parent :births slot])]
    (when (and birth (empty? more) (empty? others) (= [slot] (:target-path reader)))
      (let [[entry & extra] (surface/public-free-entries parent graph)
            field (get-in shared [parent :slots slot])
            physical (get-in target [:fields (:slot-id entry)])
            [writer & rest-writers] (filter #(and (= [] (:scope-path %)) (= [(:slot-id entry)] (:target-path %)))
                                            (get-in target [:bindings owner]))
            event (revisions/single-root-event root (projected (:id writer)))]
        (when (and event (empty? rest-writers) (empty? extra) (not (:captured? entry))
                   (string? (:name field)) (= (:ext-name entry) (keyword (:name field)))
                   (= (:type-fn-id physical) (:type-fn-id field)) (= (:name physical) (:name field))
                   (= [(migration/derived-id :lexical-field (:id writer))] (:projection-path reader))
                   (= root (:branch-id birth)) (not-any? :change-id [event birth])
                   (not-any? :change-revision [event birth])
                   (= (class (:created-at event)) (class (:created-at birth))))
          (when-let [frame (candidate (assoc ctx :shared-parent-read [(:id writer) (:id reader)]) owner)]
            (when (and (get-in frame [:edits (:id writer)]) (some #(= (:id reader) (:id %)) (:routes frame)))
              (assoc-in frame [:adapter-stamps (:id reader)] (last (sort-by (juxt :created-at :id) [event birth]))))))))))


(defn- inherited-optional-writer
  "A child can bind the original required field while the parent is
   restoring its optional alias. Move the copied membership and the sole
   writer together, using the original address for reader provenance."
  [{:keys [target stock memberships origins root projected histories] :as ctx} frames owner]
  (let [[parent & other] (get-in target [:fns owner :parent-ids])
        [row & more] (get-in target [:bindings owner])
        [field] (:target-path row)
        port (when (and field (seq (:slots (frames parent)))) (forwarded/optional-field-id field))
        slot (get-in frames [parent :slots port])]
    (when (and slot (empty? other) (empty? more) (= [] (:scope-path row)) (= [field] (:target-path row))
               (= "ref" (:expression-kind row)) (uuid? (:ref-fn-id row)))
      (let [input (get-in target [:fns owner :input-type-fn-id])
            [member & others] (filter #(= field (:slot-id %)) (get-in target [:members input]))
            origin (memberships (:id member))
            edge (:id row)
            source (revisions/single-root-event root (get-in histories [:binding edge]))
            event (revisions/single-root-event root (projected edge))
            member-edit {:slot-id port :input-default {:value nil}}
            edit {:target-path [port]}
            change {:owner owner :input input :defaults {(:id member) member-edit} :edits {edge edit}}
            propose (fn [c id]
                      (candidate (-> c (update :target add-frame change) (assoc-in [:target :fields port] slot)) id))]
        (when (and member (empty? others) (= parent (:fn-id origin))
                   (= member-edit (get-in frames [parent :defaults (migration/derived-id :membership parent (:id origin))]))
                   (copied-port-event ctx owner member)
                   (= edge (origins [[owner []] [field]])) (not (origins [[owner []] [port]]))
                   source event (migration/same-edn? (migration/path-binding {} source true) event)
                   (migration/same-edn? (payload (merge row edit)) (payload (get-in stock [:by-id edge])))
                   (some #(migration/same-edn? (payload (merge member member-edit)) (payload %)) (get-in stock [:members input])))
          (when-let [frame (or (propose ctx owner) (request-reader-with ctx frames owner propose))]
            (when (and (empty? (:defaults frame)) (empty? (:edits frame)) (not (:retirement frame)))
              (merge frame change))))))))


(defn- relay-source
  "Every path must pass the same pair of fields to the same helper.
   An inherited call instead supplies both fields through local references."
  [stock owner fields inherited? routes]
  (if inherited?
    (let [[parent & more] (get-in stock [:fns owner :parent-ids])
          writers (get-in stock [:bindings owner])]
      (when (and parent (empty? more) (empty? routes) (= (count fields) (count writers))
                 (= fields (set (mapcat :target-path writers)))
                 (every? #(and (= [] (:scope-path %)) (= 1 (count (:target-path %)))
                               (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) writers))
        parent))
    (let [paths (group-by :scope-path routes)
          [helper & more] (distinct (map #(get-in stock [:by-id (peek %) :ref-fn-id]) (keys paths)))]
      (when (and helper (empty? more)
                 (every? #(and (route? %) (= [] (:projection-scope-path %))
                               (= 1 (count (:target-path %))) (= (:projection-path %) (:target-path %))) routes)
                 (every? #(and (= (count fields) (count %)) (= fields (set (mapcat :target-path %)))) (vals paths)))
        helper))))


(defn- paired-relay
  "Carry a verified optional member alongside its companion. Stage the
   pair only after both declarations and all unversioned paths exist."
  [{:keys [stock target root member-events memberships histories] :as ctx} frames owner inherited?]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        existing (set (map :id (get-in target [:members input])))
        added (remove (comp existing :id) (get-in stock [:members input]))
        [optional & more] (filter :input-default added)
        fields (set (map :slot-id added))]
    (when (and optional (empty? more) (= 2 (count fields) (count added))
               (= {:value nil} (:input-default optional))
               (every? #(and (= input (:fn-id %)) (= (:id %) (ids/fn-slot-id input (:slot-id %)))
                             (not (memberships (:id %))) (empty? (member-events (:id %)))
                             (member? (dissoc % :input-default))) added))
      (let [adjusted (-> ctx (assoc :check-outputs? true) (update-in [:target :members input] conj optional))
            {:keys [members routes events steps] :as frame} (candidate adjusted owner)
            helper (relay-source stock owner fields inherited? routes)
            source (get frames helper)
            ports (filter #(fields (:slot-id %)) (:members source))
            stamps (concat events (vals steps) (:events source) (vals (:steps source))
                           (vals (:births source)) (get-in histories [:fn owner]))]
        (when (and frame source (= (set added) (conj (set members) optional))
                   (not-any? frame [:constraint :retirement :request])
                   (every? empty? (map frame [:edits :defaults :slots]))
                   (get-in source [:births (:slot-id optional)])
                   (= 2 (count ports))
                   (= (set (map (juxt :slot-id :input-default) added)) (set (map (juxt :slot-id :input-default) ports)))
                   (every? #(and (= root (:branch-id %)) (inst? (:created-at %))
                                 (nil? (:change-id %)) (nil? (:change-revision %))) stamps)
                   (apply = (map (comp class :created-at) stamps)))
          (assoc frame :members (ordered added) :births (current-births added routes stamps)))))))


(defn- child-attributes
  "Replay explicit nil attributes from an approved conversion only for
   original child items with no attribute source of their own."
  [{:keys [target stock installed original graph root histories projected timeline] :as ctx} id]
  (let [hiccup (ids/fn-id "web.html" :hiccup)
        attrs (ids/slot-id hiccup :attrs)
        additions (remove (comp (:by-id target) :id) (get-in stock [:bindings id]))]
    (when (and (seq additions) (= [hiccup] (get-in graph [:fn-map id :parent-ids]))
               (every? #(and (= [attrs] (:target-path %)) (= 2 (count (:scope-path %)))) additions))
      (let [writer (get-in graph [:binding-by-fn-slot [id (ids/slot-id hiccup :children)]])
            edge (:id writer)
            children (into {} (map (fn [r]
                                     (let [item (peek (:scope-path r))]
                                       [item (get-in target [:by-id item :ref-fn-id])]))) additions)
            events (original-events ctx (installed id) nil)
            steps (into {} (map (fn [e] [e (revisions/historical-event root (projected e))])) (cons edge (keys children)))
            frame {:owner id :input (get-in target [:fns id :input-type-fn-id])
                   :events events :steps steps :routes (ordered additions)}]
        (when (and writer (:list-append writer) events (= (count additions) (count children))
                   (migration/same-edn? (installed id) (original id))
                   (every? (:reader-isolated? @timeline) (cons id (vals children)))
                   (every? (fn [r]
                             (let [item (peek (:scope-path r))
                                   birth (revisions/historical-event root (get-in histories [:item item]))]
                               (and birth (= edge (:binding-id birth)) (= (children item) (:ref-fn-id birth))
                                    (not (projected (:id r)))
                                    (= {:id (:id r) :fn-id id :scope-path [edge item] :target-path [attrs]
                                        :value-present true :expression-kind "value"} (payload r))))) additions)
                   (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) (vals steps))
                   (apply = (map (comp class :created-at) (concat events (vals steps))))
                   (migration/same-edn? (contract stock id) (contract (add-frame target frame) id))
                   (execution-items/omitted-child-attrs? graph id edge children))
          frame)))))


(defn- candidate-frames
  "Resolve direct frames first. A dependent candidate can use only those
   independent proofs, regardless of iteration order."
  [{:keys [installed] :as ctx} graph trusted]
  (let [owners (keys installed)
        direct (into {} (keep (fn [id]
                                (when-let [frame (or (candidate ctx id)
                                                     (child-attributes ctx id)
                                                     (nested-alias-frame ctx id)
                                                     (replaced-native-port ctx trusted id)
                                                     (when (contains? trusted id)
                                                       (local-delegate ctx graph trusted id)))]
                                  [id frame]))) owners)
        requests (into {} (keep (fn [id] (when-let [frame (request-reader ctx direct id)] [id frame]))) (remove direct owners))
        shared (into {} (keep (fn [id] (when-let [frame (shared-port ctx id)] [id frame]))) (remove requests (remove direct owners)))
        initial (merge direct requests shared)
        relays (into {} (keep (fn [id] (when-let [frame (paired-relay ctx direct id false)] [id frame])))
                     (remove initial owners))
        resolved (merge initial relays)]
    (into resolved (keep (fn [id]
                           (when-let [frame (or (inherited-optional-writer ctx direct id)
                                                (paired-relay ctx relays id true)
                                                (query-argument ctx direct id)
                                                (inherited-request ctx direct id)
                                                (inherited-retirement ctx direct id)
                                                (shared-parent-reader ctx shared id))]
                             [id frame])))
          (remove resolved owners))))


(defn- move-origins
  "Retire old addresses together. A scope move can reuse another writer's
   original address, including in a swap."
  [origins moves]
  (let [vacated (reduce dissoc origins (map first moves))]
    (reduce (fn [m [_ destination id]] (assoc m destination id)) vacated moves)))


(defn- native-receipt?
  "A trusted leaf can recover its archived field revisions independently
   of callers. Only amend the single generated input version. Compilation
   checks the logical signature against the trusted implementation."
  [{:keys [root input-events target]} trusted id
   {:keys [owner input constraint routes members edits defaults slots request retirement transition input-revision]}]
  (and (= id owner) (get-in trusted [id :impl])
       (not (or request retirement transition input-revision))
       (not-any? seq [routes members edits defaults slots (get-in target [:bindings id])])
       (nil? (get-in target [:fns input :constraint]))
       (revisions/single-root-event root (input-events input))
       (receipt/receipt? constraint) (= receipt/tag (first constraint))
       (seq (second constraint))
       (every? (fn [{:keys [field-id type-id type]}]
                 (let [field (get-in target [:fields field-id])
                       revision (history/resolve-token type)]
                   (and revision (= field-id (:id revision) (history/revision-id field))
                        (= type-id (:type-fn-id field) (:before-id revision)))))
               (receipt/entries constraint))))


(defn- lexical-receiver
  "Check a single lexical reference against the installed graph, after
   inheritance and public names have been resolved."
  [{:keys [target stock graph] :as ctx} trusted id]
  (let [owner (get-in target [:by-id id :fn-id])
        {:keys [events steps births] :as frame} (when owner (candidate ctx owner))]
    (when-let [{:keys [source field route]} (reader-history/single-reference ctx frame id)]
      (let [trial (add-frame target frame)
            active (:created-at (route-stamp events steps births route))]
        (when (and (migration/same-edn? (contract stock owner) (contract trial owner))
                   (= :ordered (checked-inputs ctx graph trial trusted owner)))
          (let [analysis (checked-analysis trial trusted owner)]
            (when (and (= #{(select-keys route [:scope-path :target-path])}
                          (set (projection-leaves owner [field] (:projections analysis))))
                       (some #(and (= [[owner []] [field]] (:from %)) (= id (:binding-id %))
                                   (= (:ref-fn-id source) (:target-fn-id %))
                                   (#{:value :graph-callable} (:mode %))) (:dependencies analysis))
                       (reader-history/stable? ctx source route active))
              frame)))))))


(defn- receiver-move
  [{:keys [target stock installed original] :as ctx} trusted id]
  (when-let [{:keys [source active later row via callback] :as move}
             (or (reader-history/relocation ctx id) (reader-history/delayed-callback ctx id))]
    (let [owner (:fn-id row)
          input (get-in target [:fns owner :input-type-fn-id])
          edit {:scope-path via}
          dest (merge row edit)
          frame {:owner owner :input input :edits {id edit}}
          moved (add-frame target frame)
          missing (remove (comp (:by-id target) :id) (get-in stock [:bindings owner]))
          defaults (if callback
                     (when-let [labels (candidate (assoc ctx :target moved) owner)]
                       (when (only-public-names? labels)
                         (select-keys labels [:events :steps :routes :births])))
                     (when-not later (history-requests/pinned-defaults ctx moved trusted source via missing)))
          frame (merge frame defaults)
          trial (if defaults (add-frame target frame) moved)]
      (when (and input (installed owner) (migration/same-edn? (installed owner) (original owner))
                 (original-events ctx (installed owner) nil)
                 (migration/same-edn? (contract stock owner) (contract trial owner))
                 (every? #(migration/same-edn? (payload (get-in target [:by-id %]))
                                               (payload (get-in stock [:by-id %]))) via)
                 (= :ordered (checked-inputs ctx (:graph ctx) trial trusted owner))
                 (some #(and (= id (:binding-id %)) (= (:ref-fn-id row) (:target-fn-id %))
                             (= [[owner via] (:target-path row)] (:from %)) (= :graph-callable (:mode %)))
                       (:dependencies (checked-analysis trial trusted owner)))
                 (or (not callback) (reader-history/nullary-receiver? (checked-analysis trial trusted owner) move))
                 (reader-history/stable? ctx source dest (:created-at active)))
        (cond-> frame
          later (assoc :transition (ordinary/projection-version later (dissoc dest :author-id :author-label))))))))


(defn- receiver-moves
  [ctx trusted issues]
  (let [proposals (into {} (keep (fn [{:keys [code id] :as issue}]
                                   (when (= :cross-reference-input code)
                                     (when-let [frame (or (receiver-move ctx trusted id)
                                                          (lexical-receiver ctx trusted id))]
                                       [issue frame])))) issues)
        owners (set (map :owner (vals proposals)))]
    (into {} (filter (fn [[_ {:keys [owner]}]]
                       (matched-closure (:target ctx) #(or (= owner %) (not (owners %))) owner)))
          proposals)))


(defn- input-versions
  "An absent constraint in a generated birth must resolve to SQL NULL
   even when the identity now carries a later constraint."
  [versions constraints revisions]
  (let [later (set (map :fn-id revisions))]
    (into (mapv (fn [event]
                  (if (later (:fn-id event))
                    (assoc event :constraint (:constraint event))
                    (project constraints :fn-id event))) versions)
          revisions)))


(defn- install-support
  [target plan support lifted]
  (let [request (first (sort-by (comp (juxt :created-at :id) :event) (keep :request support)))
        edits (into {} (mapcat :edits) support)
        revisions (keep :input-revision support)
        response-fields (keep :response-field support)
        transitions (keep :transition support)
        defaults (into {} (mapcat :defaults) support)
        constraints (into {} (keep (fn [{:keys [input constraint]}] (when constraint [input {:constraint constraint}]))) support)
        address (juxt (juxt :fn-id :scope-path) :target-path)
        moves (keep (fn [[id edit]]
                      (when (or (:target-path edit) (:scope-path edit))
                        (let [row (get-in target [:by-id id])]
                          [(address row) (address (merge row edit)) id]))) edits)]
    (if (seq support)
      (-> plan
          (update-in [:mapping :binding-origins] move-origins moves)
          (cond-> (seq response-fields) (update-in [:changes :slot] (fnil into []) response-fields))
          (cond-> request (query/install-request-type (:type request) (:event request)))
          (as-> moved (reduce install moved support))
          (update-in [:additions :fn-slot] #(mapv (partial project defaults :id) %))
          (update-in [:additions :fn-slot-version] #(mapv (partial project defaults :fn-slot-id) %))
          (update-in [:additions :fn] #(mapv (partial project constraints :id) %))
          (update-in [:additions :fn-version] input-versions constraints revisions)
          (apply-writer-edits edits transitions)
          (assoc-in [:mapping :package-reference] (:pins *reference*))
          (update :exceptions #(filterv (complement (set lifted)) %)))
      plan)))


(defn- narrowed-alias?
  "An unversioned record split can narrow an existing alias to one
   declared arm of the new union. Only the later annotation names it."
  [{:keys [histories root target]} field birth before after]
  (let [old (:type-override-fn-id before)
        new (:type-override-fn-id after)
        declaration (revisions/historical-event root (get-in histories [:fn new]))
        versions (get-in histories [:fn old])
        [initial split] (sort-by :created-at versions)
        union (get-in target [:fns old :constraint])
        shape #(dissoc (payload %) :created-at :id :type-override-fn-id)]
    (and declaration (uuid? old) (uuid? new) (not= old new)
         (= new (:type-fn-id field) (:fn-id declaration))
         (= 2 (count versions)) (every? #(revisions/historical-event root [%]) versions)
         (= old (:fn-id initial) (:fn-id split)) (nil? (:constraint initial))
         (string? (:name declaration)) (vector? (:constraint split)) (vector? union)
         (= :union (first (:constraint split)) (first union))
         (= (count (:constraint split)) (count union))
         (some #{[(keyword (:name declaration)) [:graphden.input/nominal (str new)]]}
               (map vector (rest (:constraint split)) (rest union)))
         (= (shape before) (shape after)) (false? (:value-present before))
         (not-any? before [:ref-fn-id :resolver-fn-id :org-id :value])
         (let [times (map :created-at [initial birth before declaration split after])]
           (and (apply = (map class times)) (every? neg? (map compare times (rest times))))))))


(defn- released-reference
  "Restore the latest alias after a reference replacement or a type
   split. Keep the identity and the earlier version intact."
  [{:keys [histories root projected member-events origins] :as ctx} owner member row field]
  (let [{:keys [id target-path]} row
        events (get-in histories [:binding id])
        [before after] (sort-by :created-at events)
        birth (revisions/historical-event root (get-in histories [:fn-slot (:id member)]))
        copy (migration/derived-id :membership owner (:id member))
        emitted (revisions/historical-event root (member-events copy))
        path [(:source-slot-id field)]]
    (when (and (uuid? id) (uuid? (:id field)) (uuid? (:source-slot-id field)) birth emitted (= 2 (count events)) (every? #(revisions/historical-event root [%]) events)
               (= id (:binding-id before) (:binding-id after) (get origins [[owner []] path]))
               (= owner (:fn-id before) (:fn-id after) (:fn-id birth) (:fn-id row))
               (= (:id member) (:fn-slot-id birth)) (= copy (:fn-slot-id emitted))
               (= (migration/derived-id :input-type owner) (:fn-id emitted))
               (= (:id field) (:slot-id member) (:slot-id birth) (:slot-id emitted))
               (= (:created-at birth) (:created-at emitted))
               (not= (:id before) (:id after))
               (= path target-path [(:slot-id before)] [(:slot-id after)])
               (= (dissoc (payload row) :type-override-fn-id)
                  {:id id :fn-id owner :scope-path [] :target-path path :value-present false})
               (= (:type-override-fn-id row) (:type-override-fn-id after))
               (or (and (nil? (:type-override-fn-id row)) (uuid? (:ref-fn-id before))
                        (neg? (compare (:created-at before) (:created-at birth)))
                        (neg? (compare (:created-at birth) (:created-at after))))
                   (narrowed-alias? ctx field birth before after))
               (migration/same-edn? (mapv #(migration/path-binding {} % true) [before after])
                                    (vec (sort-by :created-at (projected id)))))
      {:version (:id after)
       :edit {:expression-kind "projection" :projection-scope-path [] :projection-path [(:id field)]}})))


(defn- released-alias
  [{:keys [installed original target stock graph] :as ctx} trusted owner]
  (let [[_ members fields :as frame] (installed owner)
        input (get-in target [:fns owner :input-type-fn-id])]
    (when (and input frame (not (get-in target [:fns owner :branch-local?])) (migration/same-edn? frame (original owner)))
      (some (fn [{:keys [source-slot-id id] :as field}]
              (when (uuid? source-slot-id)
                (let [member (some #(when (= id (:slot-id %)) %) members)
                      row (some #(when (and (= [] (:scope-path %)) (= [source-slot-id] (:target-path %))) %)
                                (get-in target [:bindings owner]))]
                  (when-let [{:keys [edit] :as proposal} (and member row (released-reference ctx owner member row field))]
                    (let [change {:owner owner :input input :edits {(:id row) edit}}
                          trial (add-frame target change)]
                      (when (and (migration/same-edn? (contract stock owner) (contract trial owner))
                                 (= :ordered (checked-inputs ctx graph trial trusted owner)))
                        (assoc proposal :frame change :writer (:id row))))))))
            fields))))


(defn- release-aliases
  "Apply independently checked alias transitions before their callers.
   Preserve the original identity row and all earlier versions."
  [ctx plan trusted]
  (let [found (into {} (keep (fn [{:keys [code id] :as issue}]
                               (when (= :rename-projection-required code)
                                 (when-let [change (released-alias ctx trusted id)]
                                   [issue change])))) (:exceptions plan))
        owners (set (map :id (keys found)))
        accepted (into {} (filter (fn [[{:keys [id]}]]
                                    (matched-closure (:target ctx) #(or (= id %) (not (owners %))) id)))
                       found)
        edits (into {} (map (juxt :version :edit)) (vals accepted))]
    (if (seq edits)
      [(-> ctx
           (update :target #(reduce add-frame % (map :frame (vals accepted))))
           (update :projected (fn [versions]
                                (reduce (fn [m {:keys [writer]}]
                                          (update m writer #(mapv (partial project edits :id) %)))
                                        versions (vals accepted)))))
       (-> plan
           (assoc-in [:mapping :package-reference] (:pins *reference*))
           (update-in [:additions :input-binding-version] #(mapv (partial project edits :id) %))
           (update :exceptions #(filterv (complement accepted) %)))]
      [ctx plan])))


(defn- revised-projections?
  "All paths were introduced by the same numbered change as the last
   owner event. Preserve earlier result declarations and all local writers."
  [history {:keys [routes steps defaults members edits slots constraint retirement request]}]
  (let [latest (last (sort-by :created-at history))
        stamp (juxt :branch-id :change-id :change-revision)
        expected (stamp latest)]
    (and (uuid? (:change-id latest)) (pos-int? (:change-revision latest))
         (not (or constraint retirement request))
         (every? empty? [defaults members edits slots])
         (seq steps) (seq routes)
         (every? #(and (= [] (:projection-scope-path %)) (route? %)
                       (= "projection" (:expression-kind %))
                       (every? (fn [id] (= expected (stamp (get steps id)))) (:scope-path %)))
                 routes))))


(defn- documented-birth
  "Keep the original declaration when a numbered update changes only documentation."
  [root history]
  (when (and (next history) (every? #(revisions/single-root-event root [%]) history)
             (apply = (map (comp class :created-at) history))
             (= (count history) (count (set (map :id history))) (count (set (map :created-at history)))))
    (let [[birth & later :as events] (sort-by :created-at history)
          shape #(dissoc % :id :change-id :change-revision :created-at :description :author-id :author-label)]
      (when (and (uuid? (:fn-id birth)) (every? (comp pos-int? :change-revision) events)
                 (apply < (map :change-revision events))
                 (every? #(migration/same-edn? (shape birth) (shape %)) later))
        birth))))


(defn- copied-defaults
  "A child repeats inherited memberships in its own input descriptor.
   All copies of an optional field must agree with the parent."
  [{:keys [target stock memberships installed original] :as ctx} owner ports defaults]
  (let [copies (for [[child {:keys [input-type-fn-id]}] (:fns target)
                     :when (and input-type-fn-id (not= child owner))
                     row (get-in target [:members input-type-fn-id])
                     :when (ports (:slot-id row))]
                 [child row])]
    (when (every? (fn [[child {:keys [id] :as row}]]
                    (let [origin (memberships id)]
                      (and (= [owner] (get-in target [:fns child :parent-ids]))
                           (= owner (:fn-id origin))
                           (defaults (migration/derived-id :membership owner (:id origin)))
                           (installed child) (migration/same-edn? (installed child) (original child))
                           (some #(migration/same-edn? (payload row) (payload %)) (get-in stock [:members (:fn-id row)]))
                           (copied-port-version ctx child row revisions/single-root-event))))
                  copies)
      {:default-inputs (into #{} (map (comp :fn-id second)) copies)
       :defaults (into defaults (map (fn [[_ row]] [(:id row) {:input-default {:value nil}}])) copies)})))


(defn- documented-projections
  "Reinstalling the body can introduce new readers of old nullable arguments.
   Prove the copied defaults at birth and each projection at its own later step."
  [{:keys [root histories installed original stock target] :as ctx} id]
  (let [history (get-in histories [:fn id])]
    (when-let [birth (documented-birth root history)]
      (when (and (= id (:fn-id birth)) (installed id) (migration/same-edn? (installed id) (original id)))
        (when-let [{:keys [input routes] :as frame} (candidate (assoc ctx :projection-birth birth) id)]
          (when (revised-projections? history frame)
            (let [fields (get-in installed [id 2])
                  ports (set (map :id fields))
                  rows (filter #(ports (:slot-id %)) (get-in target [:members input]))
                  approved (get-in stock [:fns input])
                  stamp (juxt :branch-id :change-id :change-revision)
                  defaults (into {} (keep #(omitted-nil ctx id approved % (assoc % :input-default {:value nil}))) rows)]
              (when (and (seq ports) (= (count ports) (count fields) (count rows) (count defaults))
                         (every? #(and (false? (:required %)) (forwarded/nullable-alias? %)) fields)
                         (every? #(= (stamp birth) (stamp (first (get-in ctx [:member-events %])))) (keys defaults))
                         (= (set (map vector ports)) (set (map :projection-path routes)))
                         (migration/same-edn? (contract stock id) (contract (add-frame target frame) id)))
                (when-let [copies (copied-defaults ctx id ports defaults)]
                  (merge frame copies {:local-revision? true}))))))))))


(defn- optional-proposals
  "An output-only revision need not block an optional input. Keep these
   proposals separate until every local output declaration has compiled
   with the original ordered inputs, including any restored public names."
  [{:keys [histories] :as ctx} frames roots]
  (into {}
        (keep (fn [id]
                (when (and (not (frames id))
                           (next (distinct (map :return-type-fn-id (get-in histories [:fn id])))))
                  (let [{:keys [defaults routes] :as frame} (candidate (assoc ctx :check-outputs? true) id)]
                    (when (or (and (seq defaults) (seq routes) (every? #(= "projection" (:expression-kind %)) routes))
                              (revised-projections? (get-in histories [:fn id]) frame))
                      [id frame])))))
        roots))


(defn- optional-call
  [{:keys [installed original target stock] :as ctx} id]
  (let [rows (get-in stock [:bindings id])
        supplied (group-by #(contains? (:by-id target) (:id %)) rows)
        missing (ordered (supplied false))]
    (when (and (some :ref-fn-id missing) (installed id)
               (migration/same-edn? (installed id) (original id)))
      (when-let [{:keys [routes stamps]} (optional-routes/adapters ctx id missing)]
        ;; Prove all other frame changes independently of the generated
        ;; rows, then compare the complete result to the original pin.
        (let [base (assoc-in ctx [:stock :bindings id] (supplied true))
              {:keys [defaults events] :as frame} (candidate (assoc base :check-outputs? true) id)
              stamp (first (vals stamps))]
          (when (and (seq defaults) (empty? (:routes frame)) (seq events)
                     (not-any? (comp (:births frame) :slot-id) (:members frame))
                     (apply = (map #(select-keys % [:branch-id :change-id :change-revision :created-at]) (vals stamps)))
                     (every? #(not (pos? (compare (:created-at %) (:created-at stamp)))) events))
            (-> frame
                (assoc :routes routes :adapter-stamps stamps)
                (update :births merge (zipmap (map :slot-id (:members frame)) (repeat stamp))))))))))


(defn- optional-revision
  [{:keys [target stock installed original] :as ctx} id]
  (when-let [{:keys [constraint] :as frame} (optional-routes/revision ctx id)]
    (when (and (installed id) (migration/same-edn? (installed id) (original id))
               (original-events ctx (installed id) nil)
               ;; The approved constraint is extended only with disjoint
               ;; original receipts. No local field loses its type.
               (migration/same-edn? (assoc-in (contract stock id) [1 :constraint] constraint)
                                    (contract (add-frame target frame) id)))
      (assoc frame :local-revision? true))))


(defn- optional-support
  [{:keys [target] :as ctx} frames roots]
  (let [calls (into {} (keep (fn [id]
                               (when-let [frame (or (optional-call ctx id) (documented-projections ctx id))] [id frame])))
                    (remove frames roots))
        dependencies (into #{} (mapcat #(matched-closure target (constantly true) %)) (keys calls))]
    (into calls (keep (fn [id]
                        (when-let [frame (optional-revision ctx id)] [id frame])))
          (remove #(or (frames %) (calls %)) dependencies))))


(defn- router-frame
  [ctx owner edits]
  (let [[[id [member position]] & more] (keep :move edits)
        change {id {:position position}}
        adjusted (update-in ctx [:target :members (:fn-id member)] #(mapv (partial project change :id) %))]
    (when (and id (empty? more) (copied-port-event ctx owner member))
      (when-let [frame (candidate adjusted owner)]
        (when (and (not-any? frame [:constraint :retirement :request])
                   (every? empty? (map frame [:edits :defaults :slots]))
                   (= (set (keep :member edits)) (set (:members frame)))
                   (every? (fn [event]
                             (let [[kind key] (cond (:binding-id event) [:binding :binding-id]
                                                    (:fn-slot-id event) [:fn-slot :fn-slot-id]
                                                    :else [:fn :fn-id])]
                               (= [event] (get-in ctx [:histories kind (key event)])))) (:events frame)))
          (assoc frame :defaults change))))))


(defn- router-support
  [{:keys [target stock graph] :as ctx} trusted frames selected application edits rows]
  (let [family (into {} (keep (fn [[owner changes]]
                                (when-let [frame (router-frame ctx owner changes)] [owner frame]))) edits)
        shapes #(frequencies (map (fn [row] (dissoc row :id)) %))]
    (when (and (= (count family) (count edits))
               (not-any? frames (keys family))
               (= (shapes rows) (shapes (mapcat :routes (vals family)))))
      ;; The application mounts a separately compiled method table. Only
      ;; traverse the router side of this boundary for dependency selection.
      (let [roots (keys (dissoc family application))
            deps (into #{} (mapcat #(matched-closure stock (constantly true) %)) roots)
            helpers (select-keys frames deps)
            all (merge helpers family)
            trial (reduce add-frame target (vals all))
            matches? #(migration/same-edn? (contract stock %) (contract trial %))]
        (when (and (matches? application)
                   (every? #(matched-closure trial matches? %) roots)
                   (every? (fn [[id frame]]
                             (and (or (not (selected id)) (= frame (selected id)))
                                  (seq (:routes frame))
                                  (every? empty? (map frame [:members :defaults :edits :slots]))
                                  (not-any? frame [:constraint :retirement :request :transition :input-revision]))) helpers)
                   (every? #(= :ordered (checked-inputs ctx graph trial trusted %)) (remove #{application} (keys all))))
          {:trial trial :support (keep all (sort (remove selected (keys all))))})))))


(defn- exported-members
  "Assign the original public order only when each exported name belongs
   to one distinct newly generated argument. Never move an installed port."
  [trial {:keys [owner input routes members]} names]
  (let [by-slot (into {} (map (juxt :slot-id identity)) members)
        exports (into {} (keep (fn [{:keys [public-name public-root scope-path expression-kind]}]
                                 (let [edge (get-in trial [:by-id (first scope-path)])
                                       [slot & more] (:target-path edge)]
                                   (when (and public-name public-root (nil? expression-kind)
                                              (= owner (:fn-id edge)) (= [] (:scope-path edge))
                                              (= "ref" (:expression-kind edge)) (empty? more) (by-slot slot))
                                     [(keyword public-name) (by-slot slot)])))) routes)
        rows (mapv exports names)
        positions (sort (map :position members))]
    (when (and (= (count routes) (count exports) (count names) (count members) (count (set positions)))
               (= (set members) (set rows))
               (every? #(and (member? %) (= input (:fn-id %))
                             (= (:id %) (ids/fn-slot-id input (:slot-id %)))) members)
               (not= positions (map :position rows)))
      (mapv #(assoc %1 :position %2) rows positions))))


(defn- wrapper-members
  "A generated request can feed a call that exposes an earlier argument.
   Only exchange the two new positions when both projections still read
   the original fields and the call owns the exported argument."
  [trial {:keys [owner input routes members]} names]
  (let [[request call] (sort-by :position members)
        field (:slot-id request)
        [reader] (filter #(= [field] (:projection-path %)) routes)
        [edge & deeper] (:scope-path reader)
        writer (get-in trial [:by-id edge])]
    (when (and (= 2 (count names) (count routes) (count members))
               (= (second names) (some-> (get-in trial [:fields field :name]) keyword))
               (every? #(and (member? %) (= input (:fn-id %))) members)
               (= (:id request) (migration/derived-id :json-wrapper-member owner field))
               (= (:id call) (ids/fn-slot-id input (:slot-id call)))
               (not= field (:slot-id call)) (< (:position request) (:position call))
               (= #{[field] [(:slot-id call)]} (set (map :projection-path routes)))
               (every? #(and (= owner (:fn-id %)) (= "projection" (:expression-kind %))
                             (= [] (:projection-scope-path %)) (= (:target-path %) (:projection-path %))) routes)
               edge (empty? deeper) (= owner (:fn-id writer))
               (= [] (:scope-path writer)) (= "ref" (:expression-kind writer))
               (= [(:slot-id call)] (:target-path writer)))
      [(assoc call :position (:position request)) (assoc request :position (:position call))])))


(defn- order-exports
  [{:keys [stock target graph] :as ctx} trial trusted {:keys [owner input routes members] :as frame}]
  (when (and (next members) (= (count members) (count routes))
             (= input (migration/derived-id :input-type owner))
             (nil? (get-in trial [:fns input :constraint]))
             (not-any? (set (map :position members)) (map :position (get-in target [:members input])))
             (migration/same-edn? (contract stock owner) (contract trial owner)))
    (let [names (:names (surface/surface-names owner graph))
          explicit? (every? :public-root routes)
          check (fn [g]
                  (if explicit?
                    (checked-inputs ctx graph g trusted owner)
                    (:match (restore-input-names ctx graph g trusted owner frame))))]
      (when-let [rows ((if explicit? exported-members wrapper-members) trial frame names)]
        (let [revised (assoc frame :members rows)
              amended (assoc-in trial [:members input] (get-in (add-frame target revised) [:members input]))]
          (when (and (= :named (check trial)) (= :ordered (check amended)))
            [owner revised]))))))


(defn- propose-frames
  "Build a trial graph without installing changes. Only verified owners may commit their dependencies."
  [{:keys [target stock] :as ctx} plan graph trusted frames issues]
  (let [bindings (into {} (map (juxt :id identity)) (mapcat val (:bindings-by-fn graph)))
        roots (into #{} (keep (fn [{:keys [id code]}]
                                (case code
                                  :rename-projection-required id
                                  :cross-reference-input (:fn-id (bindings id))
                                  nil))) issues)
        frames (reduce (fn [all {:keys [id code]}]
                         (if-let [frame (and (= :rename-atomic-origin-required code) (late-alias ctx id))]
                           (if (roots (:owner frame)) (assoc all (:owner frame) frame) all)
                           all))
                       frames issues)
        frames (reduce (fn [all {:keys [owner] :as frame}]
                         (if (and (not (all owner)) (get-in ctx [:installed owner])
                                  (migration/same-edn? (get-in ctx [:installed owner]) (get-in ctx [:original owner]))
                                  (migration/same-edn? (contract stock owner) (contract (add-frame target frame) owner)))
                           (assoc all owner frame)
                           all))
                       frames (inline-secret/installed-receipts ctx trusted roots))
        push (when-let [post (hub/installed-push ctx trusted candidate)]
               (when (and (roots (:owner post)) (not (frames (:owner post)))) post))
        frames (cond-> frames push (assoc (:owner push) (:frame push)))
        grouping (execution-items/installed-key ctx candidate add-frame
                                                #(migration/same-edn? (contract stock %2) (contract %1 %2)))
        target (cond-> (:target grouping target) push (hub/wire-header (:id push)))
        frames (cond-> frames grouping (assoc (:owner grouping) (:frame grouping)))
        response (response-domains/propose ctx plan {:contract contract :events original-events
                                                     :add-frame add-frame :route? route?})
        target (cond-> target response (assoc-in [:fns (get-in response [:row :id])] (:row response)))
        optional (merge (optional-proposals ctx frames roots) (optional-support ctx frames roots))
        frames (merge frames optional (:frames response))
        proposed (reduce add-frame target (vals frames))
        shared-members (into {} (keep (fn [id]
                                        (when-not (frames id)
                                          (when-let [frame (shared-member ctx proposed trusted id)]
                                            [id frame])))) roots)
        frames (merge frames shared-members)
        proposed (reduce add-frame proposed (vals shared-members))
        callback (cards/installed-callback ctx plan proposed trusted
                                           #(migration/same-edn? (contract stock %2) (contract %1 %2)))
        proposed (:trial callback proposed)
        reordered (into {} (keep #(order-exports ctx proposed trusted %)) (keep frames roots))
        frames (merge frames reordered)
        trial (reduce (fn [g {:keys [input] :as frame}]
                        (assoc-in g [:members input] (get-in (add-frame target frame) [:members input])))
                      proposed (vals reordered))]
    {:bindings bindings :roots roots :frames frames :trial trial :target target
     :grouping grouping :response response :callback callback :push push
     :optional optional :shared-members shared-members :reordered reordered}))


(defn- with-nested-readers
  "Retry the caller with the verified non-public projections its helpers
   will install. Public names belong only to each helper's own invocation."
  [ctx trial trusted frames tested owner deps]
  (let [additions (for [id (sort (disj deps owner))
                        :let [frame (frames id)]
                        :when (and frame (empty? (:routes frame)))
                        :let [verified (:frame (tested id))
                              readers (remove :public-root (:routes verified))]
                        :when (and (seq readers) (every? route? readers)
                                   (= (dissoc frame :steps :routes :adapter-stamps)
                                      (dissoc verified :steps :routes :adapter-stamps)))]
                    {:owner id :input (:input frame) :routes readers})]
    (when (seq additions)
      (let [amended (reduce add-frame trial additions)
            result (restore-input-names ctx (:graph ctx) amended trusted owner (frames owner))]
        (when (= :ordered (:match result)) result)))))


(defn- restore-html-inputs
  [{:keys [list-paths timeline projected root origins] :as ctx} graph trial trusted id frame pending]
  (when (and frame list-paths timeline)
    (let [rows (public/omitted-html-inputs graph id @pending @list-paths)]
      (when (and (seq rows) ((:reader-isolated? @timeline) id))
        (let [steps (into {} (map (fn [edge] [edge (revisions/historical-event root (projected edge))]))
                          (mapcat :scope-path rows))
              updated (-> frame (update :routes into rows) (update :steps merge steps))
              named (add-frame trial {:owner id :input (:input frame) :routes rows})]
          (when (and (not-any? #(or (projected (:id %)) (get-in trial [:by-id (:id %)])
                                    (origins [[id (:scope-path %)] (:target-path %)])) rows)
                     (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) (vals steps))
                     (apply = (map (comp class :created-at) (concat (:events frame) (vals steps)))))
            (if (= :ordered (checked-inputs ctx graph named trusted id))
              {:frame updated :match :ordered}
              (restore-input-names ctx graph named trusted id updated))))))))


(defn- check-frame
  [ctx graph trial trusted id frame optional?]
  (if-let [match (checked-inputs ctx graph trial trusted id)]
    {:match match :frame frame}
    (let [pending (delay (checked-analysis trial trusted id))]
      (or (restore-input-names (cond-> (assoc ctx ::trial-analysis pending) optional? (assoc :check-outputs? true))
                               graph trial trusted id frame)
          (when-not optional?
            (or (restore-alias-default ctx graph trial trusted id frame)
                (nested-callback ctx graph trial trusted id frame)
                (restore-html-inputs ctx graph trial trusted id frame pending)))))))


(defn- duplicate-readers
  "Require the caller to supply the record and each nested use from the
   very same address. Only newly generated readers can be redundant."
  [trial frame owner readers]
  (let [field (:projection-path (first readers))
        rows (:routes frame)
        [source & others] (filter #(and (= field (:target-path %))
                                        (= owner (get-in trial [:by-id (peek (:scope-path %)) :ref-fn-id]))) rows)
        prefix (:scope-path source)
        downstream (filter #(and (< (count prefix) (count (:scope-path %)))
                                 (= prefix (subvec (:scope-path %) 0 (count prefix)))) rows)
        address (juxt :scope-path :target-path)]
    (when (and source (empty? others) (seq prefix)
               (= (count readers) (count downstream))
               (root-projections? (cons source downstream))
               (not-any? :public-root (cons source downstream))
               (every? #(= (:projection-path source) (:projection-path %)) downstream)
               (= (set (map address downstream))
                  (set (map #(address (update % :scope-path (partial into prefix))) readers))))
      (set downstream))))


(defn- capture-labels
  [trial graph trusted owner]
  (try
    (let [a (:analysis (compile/analyze-stored (view/collect-frozen owner trial) owner trusted))
          entries (surface/public-free-entries owner graph)
          ports (into {} (map (juxt :slot-id :ext-name)) entries)]
      (when (and (some :captured? entries) (= (count entries) (count ports)))
        (public/labels owner ports a)))
    (catch clojure.lang.ExceptionInfo error
      (when-not (#{"input" "types" "compile"} (some-> error ex-data :type namespace))
        (throw error)))))


(defn- paired-readers
  [{:keys [graph projected] :as ctx} trial trusted frames owner readers]
  (let [via? #(some (fn [id] (= owner (get-in trial [:by-id id :ref-fn-id]))) (butlast (:scope-path %)))
        nested (filter via? (mapcat val (:bindings trial)))
        parent (:fn-id (first nested))
        caller (frames parent)
        removed (when caller (duplicate-readers trial caller owner readers))]
    (when (and (seq removed) (= removed (set nested)) (not-any? (comp projected :id) removed))
      (let [local (frames owner)
            t (-> trial
                  (update-in [:bindings parent] #(vec (remove removed %)))
                  (update :by-id #(apply dissoc % (map :id removed)))
                  (add-frame {:owner owner :input (:input local) :routes readers}))
            labels (capture-labels t graph trusted parent)
            additions (concat labels readers)
            step #(or (label-step ctx %) (current-label-step ctx labels %))
            steps (into {} (map (fn [id] [id (step id)])) (mapcat :scope-path additions))
            result (add-frame t {:owner parent :input (:input caller) :routes labels})]
        (when (and (seq labels) (not-any? #(or (projected (:id %)) (get-in trial [:by-id (:id %)])) additions)
                   (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) (vals steps))
                   (= :ordered (checked-inputs ctx graph result trusted owner))
                   (= :captured (checked-inputs ctx graph result trusted parent)))
          {owner (-> local (update :routes into readers) (update :steps merge steps))
           parent (-> caller (update :routes #(into (vec (remove removed %)) labels)) (update :steps merge steps))})))))


(defn- record-relays
  "Place record reads on the declaring helper only when the pinned caller
   has the exact equivalent projections. Check both resulting call forms."
  [{:keys [graph list-paths] :as ctx} trial trusted frames roots compatible?]
  (when list-paths
    (into {}
          (mapcat (fn [id]
                    (let [frame (frames id)]
                      (when (and (seq (:edits frame)) (empty? (:routes frame)) (compatible? id))
                        (when-let [a (checked-analysis trial trusted id)]
                          (when-let [readers (seq (public/local-record-readers id graph a @list-paths))]
                            (let [pair (paired-readers ctx trial trusted frames id readers)]
                              (when (every? compatible? (keys pair)) pair))))))))
          roots)))


(defn- prepare-relays
  [ctx plan graph trusted candidates issues]
  (let [{:keys [roots frames trial target optional reordered push] :as proposals}
        (propose-frames ctx plan graph trusted candidates issues)
        stock (reduce apply-copied-defaults (:stock push (:stock ctx)) (vals optional))
        compatible? (memoize (fn [id]
                               (and (get-in stock [:fns id]) (get-in trial [:fns id])
                                    (or (contains? reordered id) (:local-delegate? (frames id)) (:local-revision? (optional id))
                                        (migration/same-edn? (cond-> (contract stock id)
                                                               (:request-annotation (frames id))
                                                               (update 4 conj (:request-annotation (frames id))))
                                                             (contract trial id))
                                        (and (not (frames id)) (not (roots id)) (local-constant? ctx trial id))))))
        relays (record-relays ctx trial trusted frames roots compatible?)
        frames (merge frames relays)
        trial (reduce (fn [t [id frame]]
                        (let [rows (get-in (add-frame target frame) [:bindings id])]
                          (-> t
                              (assoc-in [:bindings id] rows)
                              (update :by-id #(into (apply dissoc % (map :id (get-in t [:bindings id]))) (map (juxt :id identity)) rows)))))
                      trial relays)]
    (assoc proposals :frames frames :trial trial :compatible? compatible? :stock stock)))


(defn- list-writer-revision
  "The storage type sequence loses the element domain. Install the
   verified domain on the generated input when the writer first exists."
  [{:keys [root histories input-events projected target] :as ctx}
   {:keys [owner input constraint]} {:keys [id scope fk domain] :as entry}]
  (let [row (get-in target [:by-id id])
        birth (revisions/single-root-event root (input-events input))
        source (revisions/single-root-event root (get-in histories [:binding id]))
        event (revisions/single-root-event root (projected id))]
    (when (and birth source event (nil? (:constraint birth)) (= input (:fn-id birth))
               (= owner (:owner entry) (:fn-id row)) (= [] scope (:scope-path row))
               (= (:target entry) (:target-path row)) (= 1 (count (:target entry)))
               (= (ids/primitive-fn-id :sequence) fk (:type-override-fn-id row))
               (types/list-type? domain) (= "ref" (:expression-kind row)) (uuid? (:ref-fn-id row))
               (= id (:binding-id source) (:input-binding-id event))
               (same-writer-event? ctx source event row)
               (= (class (:created-at birth)) (class (:created-at event)))
               (neg? (compare (:created-at birth) (:created-at event))))
      (merge birth (select-keys event [:branch-id :change-id :change-revision :created-at :author-id :author-label])
             {:id (migration/derived-id :list-writer-input-version input (:id event))
              :constraint constraint}))))


(defn- shared-list-writer
  [{:keys [graph stock target] :as ctx} trusted {:keys [owner constraint] :as frame}]
  (when (and (receipt/binding-domains? constraint) (empty? (second constraint))
             (shared-label-frame? graph owner (dissoc frame :constraint)))
    (let [[entry & extra] (receipt/bindings constraint)
          revision (when (and entry (empty? extra)) (list-writer-revision ctx frame entry))]
      (when revision
        (let [trial (add-frame target frame)]
          (when (and (migration/same-edn? (contract stock owner) (contract trial owner))
                     (matched-closure trial (partial same-nested-call? stock trial) owner)
                     (= :ordered (checked-inputs ctx graph trial trusted owner)))
            (assoc frame :input-revision revision)))))))


(defn- apply-frames
  [ctx plan graph trusted candidates issues]
  (let [{:keys [bindings roots frames trial target grouping response callback optional shared-members push stock compatible?]}
        (prepare-relays ctx plan graph trusted candidates issues)
        verified-ancestor? (memoize (fn [id]
                                      (and (compatible? id)
                                           (= :ordered (checked-inputs ctx graph trial trusted id)))))
        children (into #{} (keep (fn [{:keys [id code]}]
                                   (when (and (= code :rename-projection-required)
                                              (not (frames id))
                                              (literal-child? ctx trial frames id)
                                              (= {:names [] :accepted #{}} (surface/surface-names id graph))
                                              (= :ordered (checked-inputs ctx graph trial trusted id)))
                                     id))) issues)
        inherited (into children (keep (fn [{:keys [id code]}]
                                         (when (and (= code :rename-projection-required)
                                                    (not (seq (:routes (frames id))))
                                                    (compatible? id)
                                                    (inherited-aliases? (assoc ctx :verified-ancestor? verified-ancestor?)
                                                                        trial frames id))
                                           id))) issues)
        exposed (into {} (keep (fn [{:keys [id code]}]
                                 (when (and (= code :rename-projection-required)
                                            (not (frames id))
                                            (matched-closure trial compatible? id)
                                            (not (checked-inputs ctx graph trial trusted id)))
                                   (when-let [result (public-only ctx graph trial trusted id)]
                                     [id result])))) issues)
        frames (into frames (map (fn [[id result]] [id (:frame result)])) exposed)
        initial (memoize (fn [id]
                           (cond
                             (exposed id) (exposed id)
                             (shared-members id) (restore-input-names ctx graph trial trusted id (frames id))
                             :else (check-frame ctx graph trial trusted id (frames id) (optional id)))))
        nested? (memoize (fn [id]
                           (or (compatible? id)
                               (and (not (frames id))
                                    (or (same-nested-call? stock trial id)
                                        (reordered-aliases? ctx trial trusted id))))))
        closure (fn [id]
                  (matched-closure trial #(if (= id %) (or (children id) (compatible? id)) (nested? %)) id))
        tested (memoize (fn [id]
                          (or (initial id)
                              (when (and (roots id) (next (:members (frames id)))
                                         (empty? (:routes (frames id))) (not (optional id)) (not (shared-members id)))
                                (when-let [deps (closure id)]
                                  (with-nested-readers ctx trial trusted frames initial id deps))))))
        inputs (fn [id]
                 (let [match (:match (tested id))]
                   (when (or (not (or (optional id) (shared-members id))) (= :ordered match)) match)))
        checked (into {} (keep (fn [id]
                                 (when-let [deps (and (or (frames id) (inherited id)) (closure id))]
                                   ;; Nested helpers may use a different display order.
                                   ;; Their accepted names and callable parameters must be unchanged.
                                   (let [required (invocation-frames frames id deps)]
                                     (when (and (#{:ordered :captured} (inputs id)) (every? inputs (filter frames required)))
                                       [id required]))))) roots)
        verified (into frames (keep (fn [id] (when-let [frame (:frame (tested id))] [id frame]))) (keys checked))
        lifted (filter #(covered? (if (= :cross-reference-input (:code %)) verified frames)
                                  checked inherited (fn [row]
                                                      (or (inherited-reads? ctx trial trusted row)
                                                          (captured-annotation? ctx trial trusted row)))
                                  bindings %) issues)
        owners (set (map #(if (= :rename-projection-required (:code %)) (:id %) (:fn-id (bindings (:id %)))) lifted))
        ;; Dependencies already selected for an independently checked root
        ;; need no further edits to support a public name on another owner.
        selected (set (mapcat checked owners))
        remaining (apply dissoc frames (concat selected (keys optional)))
        labels (public-owners trial (default-labels remaining roots compatible? tested) roots compatible? inputs)
        shared (shared-label-owners ctx graph trial trusted remaining roots compatible?)
        natives (keep (fn [[id frame]]
                        (when (and (native-receipt? ctx trusted id frame) (compatible? id)
                                   (= :ordered (checked-inputs ctx graph trial trusted id)))
                          id)) remaining)
        support (keep #(when (frames %) (if (shared %) (frames %) (:frame (tested %))))
                      (sort (into (into (into labels selected) shared) natives)))
        blocked (into (set (map :owner support)) roots)
        writers (keep (fn [id]
                        (when-not (blocked id)
                          (shared-list-writer ctx trusted (remaining id))))
                      (sort (keys remaining)))
        support (into (vec support) writers)
        plan (if (and callback (selected (:owner callback))) (:plan callback) plan)
        plan (if (and push (selected (:owner push))) (hub/install-push plan push) plan)
        plan (if (and grouping (selected (:owner grouping))) (execution-items/install-key plan grouping) plan)
        plan (if (and response (selected (:owner response)))
               (-> plan
                   (update-in [:changes :fn] conj (:row response))
                   (update-in [:changes :fn-version] conj (:version response)))
               plan)
        group (router/installed ctx issues trusted
                                #(router-support ctx trusted frames (into {} (map (juxt :owner identity)) support) %1 %2 %3))]
    (cond-> (install-support target plan (concat support (:support group)) (concat lifted (:lifted group)))
      group (update-in [:mapping :proved-rename-memberships] (fnil conj #{}) (:alias group)))))


(defn- original-item-stamp
  [{:keys [histories root projected] :as ctx} {:keys [item-id] :as reader}]
  (let [birth (revisions/historical-event root (get-in histories [:item item-id]))
        row (revisions/historical-event root (projected item-id))]
    (when (and birth row (= item-id (:item-id birth) (:input-binding-id row)) (= (:id birth) (:id row))
               (= (:created-at birth) (:created-at row)) (original-item? ctx reader))
      row)))


(defn- installed-chain
  [{:keys [target stock fixed projected graph] :as ctx} trial trusted]
  (when-let [{:keys [owner readers projections]} (branch-chain/installed-arguments ctx)]
    (when (and fixed
               (not-any? (comp (:by-id trial) :id) projections))
      (let [initial (add-frame trial {:owner owner :input (get-in trial [:fns owner :input-type-fn-id])
                                      :routes projections})
            defaults (branch-chain/installed-defaults graph (checked-analysis initial trusted owner))
            routes (into projections defaults)
            steps (route-steps ctx routes [] false false)
            items (map (partial original-item-stamp ctx) readers)
            stamps (concat items (vals steps))]
        (when (and (seq defaults) (every? some? stamps)
                   (every? #(= "ref" (:expression-kind %)) (vals steps))
                   (not-any? #(or (get-in target [:by-id (:id %)]) (projected (:id %))) routes)
                   (every? #(migration/same-edn? % (get-in stock [:by-id (:id %)])) routes)
                   (apply = (map (comp class :created-at) stamps)))
          (let [last-step (last (sort-by (juxt :created-at :id) stamps))
                proof (update-in ctx [:stock :bindings owner] #(remove (set defaults) %))
                frame (candidate proof owner)
                complete (assoc frame :routes (vec (sort-by :id routes)) :steps steps
                                :adapter-stamps (zipmap (map :id routes) (repeat last-step)))]
            (when (and frame (= (set projections) (set (:routes frame)))
                       (not-any? seq (map frame [:edits :members :slots :defaults]))
                       (not-any? frame [:constraint :retirement :request])
                       (every? #(not (pos? (compare (:created-at %) (:created-at last-step)))) (:events frame))
                       (@fixed owner last-step)
                       (= :ordered (checked-inputs ctx graph (add-frame trial complete) trusted owner)))
              (if-let [{:keys [stamp dormant fallback]} (branch-chain/early-operands ctx complete last-step)]
                (-> complete
                    (assoc-in [:adapter-stamps fallback] stamp)
                    (assoc :prior-readers [(ordinary/projection-version stamp dormant)]))
                complete))))))))


(defn- replay-frames
  [ctx plan graph trusted]
  (let [frames (candidate-frames ctx graph trusted)
        trial (reduce add-frame (:target ctx) (vals frames))
        chain (installed-chain ctx trial trusted)]
    (apply-frames ctx plan graph trusted (cond-> frames chain (assoc (:owner chain) chain)) (:exceptions plan))))


(defn- missing-projections
  [ctx id]
  (let [{:keys [routes defaults edits slots constraint retirement request] :as frame} (candidate ctx id)]
    (when (and (root-projections? routes) (not-any? seq [defaults edits slots])
               (not (or constraint retirement request)))
      frame)))


(defn- replay-inherited-projections
  "A committed parent default can complete the copied input receipt.
   Reconsider only missing readers on those inputs and their callees."
  [{:keys [graph target] :as ctx} prior plan trusted]
  (let [owner (fn [{:keys [id code]}]
                (case code
                  :rename-projection-required id
                  :cross-reference-input (:fn-id (get-in target [:by-id id]))
                  nil))
        proposal (memoize (partial missing-projections ctx))
        issues (filterv (fn [issue]
                          (when-let [id (owner issue)]
                            (let [input (get-in target [:fns id :input-type-fn-id])
                                  path [:fns input :constraint]]
                              (and input (not= (get-in prior path) (get-in target path)) (proposal id)))))
                        (:exceptions plan))]
    (if (seq issues)
      (let [ids (into #{} (mapcat #(matched-closure target (constantly true) (owner %))) issues)
            frames (into {} (keep (fn [id] (when-let [frame (proposal id)] [id frame]))) ids)]
        (apply-frames ctx plan graph trusted frames issues))
      plan)))


(defn- installed-inherited-read?
  "A previous stage may already have restored the exact member and writer.
   Recheck the installed contract and all historical readers without adding rows."
  [{:keys [target stock graph] :as ctx} trusted {:keys [code id]}]
  (when (= :cross-reference-input code)
    (let [{:keys [fn-id target-path]} (get-in target [:by-id id])
          input (get-in target [:fns fn-id :input-type-fn-id])
          writer (get-in graph [:binding-by-fn-slot [fn-id (first target-path)]])]
      (and input (= id (:id writer)) (uuid? (:ref-fn-id writer))
           (some #(= target-path [(:slot-id %)]) (get-in target [:members input]))
           (migration/same-edn? (contract stock fn-id) (contract target fn-id))
           (= :ordered (checked-inputs ctx graph target trusted fn-id))
           (inherited-reads? ctx target trusted writer)))))


(defn- installed-context
  [ctx source plan]
  (when-let [resolved (revisions/structured-root source plan (:root ctx))]
    (assoc ctx :target (ordinary/index-target resolved {})
           :origins (get-in plan [:mapping :binding-origins])
           :member-events (group-by :fn-slot-id (get-in plan [:additions :fn-slot-version]))
           :input-events (group-by :fn-id (get-in plan [:additions :fn-version]))
           :projected (group-by :input-binding-id (get-in plan [:additions :input-binding-version])))))


(defn- mounted-omission
  [{:keys [stock target root installed original histories projected origins graph] :as ctx} trusted
   {:keys [fn-id ref-fn-id id scope-path target-path expression-kind]}]
  (let [pinned (get-in stock [:by-id id])
        via (:scope-path pinned)]
    (when (and (= "ref" expression-kind) (= [] scope-path)
               (= target-path [(migration/derived-id :lexical-field id)])
               (= [method/method-port] (:target-path pinned))
               (= ref-fn-id (:ref-fn-id pinned)) (seq via)
               (= id (origins [[fn-id []] target-path]))
               (installed fn-id) (migration/same-edn? (installed fn-id) (original fn-id)))
      (let [source (revisions/historical-event root (get-in histories [:binding id]))
            [missing & more] (remove (comp (:by-id target) :id) (get-in stock [:bindings fn-id]))
            path (:target-path missing)
            full (:scope-path missing)]
        (when (and (= [fn-id id method/method-port ref-fn-id]
                      ((juxt :fn-id :binding-id :slot-id :ref-fn-id) source))
                   (empty? more) (= "value" (:expression-kind missing)) (true? (:value-present missing))
                   (nil? (:value missing)) (not (projected (:id missing)))
                   (vector? full) (= (conj via id) (take (inc (count via)) full)))
          (let [scope (subvec full (count via))
                row {:fn-id fn-id :id (:id missing) :scope-path scope :target-path path
                     :expression-kind "value" :value-present true :value nil}
                analysis (checked-analysis target trusted fn-id)
                [field & extra] (filter #(= :input-field (:kind %)) (vals (get-in analysis [:public-input :routes])))
                frame {:owner fn-id :input (get-in target [:fns fn-id :input-type-fn-id]) :routes [row]}]
            (when (and (empty? extra) (:whole-bindable? field) (false? (:required-now? field))
                       (= [[fn-id scope] path] (:address field)) (not (origins (:address field)))
                       (every? #(migration/same-edn? (payload (get-in stock [:by-id %]))
                                                     (payload (get-in target [:by-id %]))) (rest scope))
                       (= :ordered (checked-inputs ctx graph (add-frame target frame) trusted fn-id)))
              (when-let [stamp (reader-history/absent-operand-stamp ctx source row (:name field))]
                (assoc frame :adapter-stamps {(:id row) stamp})))))))))


(defn- close-mounted-inputs
  [ctx plan trusted handlers]
  (or (when (seq handlers)
        (when-let [{:keys [target] :as after} (installed-context ctx (:source ctx) plan)]
          (let [support (keep #(when (handlers (:ref-fn-id %)) (mounted-omission after trusted %))
                              (vals (:by-id target)))]
            (install-support target plan support []))))
      plan))


(defn- installed-native-reference?
  "An earlier step may already have moved a reference onto its physical
   operand. Verify the unchanged writer and version at every reader cutoff."
  [{:keys [root graph target stock projected installed original histories origins] :as ctx} trusted {:keys [code id]}]
  (when (= :cross-reference-input code)
    (let [{:keys [fn-id target-path scope-path] :as row} (get-in target [:by-id id])
          source (revisions/single-root-event root (get-in histories [:binding id]))
          writer (get-in graph [:binding-by-fn-slot [fn-id (:slot-id source)]])
          event (revisions/single-root-event root (projected id))]
      (and source event (= [] scope-path) (= 1 (count target-path)) (not= target-path [(:slot-id source)])
           (= id (:binding-id source) (:id writer) (origins [[fn-id []] target-path]))
           (uuid? (:ref-fn-id writer)) (installed fn-id)
           (migration/same-edn? (installed fn-id) (original fn-id))
           (migration/same-edn? (contract stock fn-id) (contract target fn-id))
           (migration/same-edn? (assoc (migration/path-binding {} writer false) :target-path target-path) row)
           (migration/same-edn? (assoc (migration/path-binding {} source true) :target-path target-path) event)
           (= target-path [(native-links/direct-native-reader graph fn-id writer)])
           (= :ordered (checked-inputs ctx graph target trusted fn-id))
           (reader-history/stable? ctx source row (:created-at source))))))


(defn- complete-selector
  [plan ctx trusted]
  (or (when-let [{:keys [target graph stock] :as actual} (installed-context ctx (:source ctx) plan)]
        (when-let [{:keys [frame issues]} (semver/installed-inputs actual (:exceptions plan)
                                                                   (partial candidate actual)
                                                                   (partial copied-port-event actual))]
          (let [owner (:owner frame)
                trial (add-frame target frame)]
            (when (and (migration/same-edn? (contract stock owner) (contract trial owner))
                       (= :ordered (checked-inputs actual graph trial trusted owner)))
              (install-support target plan [frame] issues)))))
      plan))


(defn- replay-receivers
  [ctx source plan trusted]
  (if-let [updated (installed-context ctx source plan)]
    (let [projected (replay-inherited-projections updated (:target ctx) plan trusted)
          after (when-not (identical? plan projected) (installed-context ctx source projected))
          updated (or after updated)
          target (:target updated)
          plan (update (if after projected plan) :exceptions #(filterv (complement (partial installed-inherited-read? updated trusted)) %))
          receivers (receiver-moves updated trusted (:exceptions plan))
          moved (install-support target plan (sort-by :owner (vals receivers)) (keys receivers))
          verify (fn [updated-plan owner]
                   (when-let [after (revisions/structured-root source updated-plan (:root ctx))]
                     (= :ordered (checked-inputs updated (:graph ctx) (ordinary/index-target after {}) trusted owner))))
          closed (close-mounted-inputs updated moved trusted (set (keep #(when (:transition %) (:owner %)) (vals receivers))))
          dependencies (when-let [actual (installed-context updated source closed)]
                         (dependencies/replay-installed
                           actual closed trusted (partial install-support (:target actual))
                           (fn [proposed chain]
                             (when-let [after (installed-context actual source proposed)]
                               (every? #(= :ordered (checked-inputs after (:graph after) (:target after) trusted %)) chain)))))
          selected (semver/replay-installed source (or dependencies closed) updated verify)]
      (cond-> selected
        (not (identical? selected closed)) (complete-selector updated trusted)
        (not (identical? selected moved)) (assoc-in [:mapping :package-reference] (:pins *reference*))))
    plan))


(defn- supplied-sites
  [graph owner]
  (mapv (fn [{:keys [ext-name slot-id]}]
          [ext-name slot-id
           (into #{} (map #(select-keys % [:fn-id :uses :slot-id :item-id :callbacks]))
                 (:readers (routes/supplied-reader-ownership graph owner ext-name)))])
        (surface/public-free-entries owner graph)))


(defn- installed-record-labels
  "The retained record check inserts one scope in front of the old writer.
   Recover direct calls as well as calls through the recursive descriptor."
  [{:keys [root graph projected histories list-paths target]} {:keys [cuts] :as history} writer owner analysis]
  (let [stamp (revisions/single-root-event root (get-in histories [:fn owner]))
        revision (:change-revision stamp)
        guard (migration/derived-id :archived-checked-record-type writer)
        uses (assoc @list-paths writer {:path [guard writer]})
        labels (public/supplied-labels owner (surface/public-free-entries owner graph) analysis graph uses)
        edges (set (mapcat #(concat (:scope-path %) (:projection-scope-path %)) labels))
        steps (into {} (map #(vector % (revisions/single-root-event root (projected %)))) edges)
        expected (supplied-sites graph owner)
        change (juxt :change-id :change-revision)]
    (when (and revision (seq labels) (edges guard) (edges writer)
               (= revision (get-in history [:births owner]))
               (not-any? #(or (projected (:id %)) (get-in target [:by-id (:id %)])
                              (get-in histories [:binding (:id %)])) labels)
               (every? (fn [[id event]]
                         (and (= id (:input-binding-id event)) (= (change stamp) (change event))
                              (= "ref" (:expression-kind event))
                              (= (:ref-fn-id event) (get-in target [:by-id id :ref-fn-id])))) steps)
               (every? #(= expected (supplied-sites ((:graph history) %) owner)) (subseq cuts >= revision)))
      {:owner owner :input (get-in target [:fns owner :input-type-fn-id])
       :routes labels :steps steps :events [stamp]})))


(defn- isolated-form-closure
  [{:keys [graph stock timeline target]} owner]
  (let [isolated? (fn [id]
                    (if (get-in graph [:fn-map id])
                      ((:reader-isolated? @timeline) id)
                      (and (get-in stock [:fns id])
                           (migration/same-edn? (contract stock id) (contract target id)))))]
    (matched-closure target isolated? owner)))


(defn- installed-record-inputs
  [{:keys [graph stock installed original] :as ctx} trusted plan history writer owners]
  (when-let [{:keys [target] :as updated} (installed-context ctx (:source ctx) plan)]
    (let [closure (isolated-form-closure updated (last owners))
          recover (fn [id]
                    (when (and closure (closure id) (installed id)
                               (migration/same-edn? (installed id) (original id))
                               (migration/same-edn? (contract stock id) (contract target id)))
                      (when-let [analysis (checked-analysis target trusted id)]
                        (installed-record-labels updated history writer id analysis))))
          frames (mapv recover owners)]
      (when (every? some? frames)
        (let [trial (reduce add-frame target frames)]
          (when (every? #(= :ordered (checked-inputs updated graph trial trusted %)) owners)
            (reduce install plan frames)))))))


(defn- resolver-contracts?
  [stock owners replacements target]
  (let [normalize (fn [m] (update m :id #(get replacements % %)))
        input-ids (keep #(get-in target [:fns % :input-type-fn-id]) owners)
        comparable (reduce #(update-in %1 [:members %2] (partial mapv normalize)) target input-ids)]
    (every? #(migration/same-edn? (contract stock %) (contract comparable %)) owners)))


(defn- selector-origins
  "Include projections from the earlier scoped pass only when their unique
   live address and numbered origin agree with the installed selector."
  [{:keys [root projected target]} origins {:keys [owner events]}]
  (let [address (juxt (juxt :fn-id :scope-path) :target-path)
        change (juxt :change-id :change-revision)
        stamp (first events)
        rows (get-in target [:bindings owner])
        missing (remove (comp origins address) rows)
        known (set (vals origins))]
    (when (and (:change-revision stamp) (= (count rows) (count (set (map address rows))))
               (every? #(= (:id %) (get origins (address %) (:id %))) rows)
               (every? (fn [{:keys [id] :as row}]
                         (let [event (revisions/single-root-event root (projected id))]
                           (and (= "projection" (:expression-kind row)) (not (known id))
                                (= id (:input-binding-id event)) (= (address row) (address event))
                                (= (change stamp) (change event))))) missing))
      (into origins (map (juxt address :id)) missing))))


(defn- replay-selectors
  [{:keys [timeline graph histories installed original root target] :as ctx} plan trusted]
  (let [registry (ids/fn-id "app.forms" :form-registry-target)
        pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        writers (filter #(and (pending (:id %))
                              (some #{registry} (lookups/inheritance-chain* (:fn-id %) graph)))
                        (mapcat val (:bindings-by-fn graph)))
        history (delay (revisions/numbered-root-readers @timeline histories root))
        recover (fn [{:keys [fn-id] :as writer}]
                  (when (and @history (installed fn-id) (migration/same-edn? (installed fn-id) (original fn-id))
                             (isolated-form-closure ctx fn-id))
                    (when-let [frame (layout/installed-selector ctx @history trusted writer)]
                      (when (= :ordered (checked-inputs ctx graph (add-frame target frame) trusted fn-id))
                        [(first (:events frame)) frame]))))
        frames (keep recover (sort-by :id writers))
        resolved (set (map (comp :binding-id first) frames))]
    (if (seq frames)
      (if-let [origins (reduce (fn [index [_ frame]]
                                 (or (selector-origins ctx index frame) (reduced nil)))
                               (get-in plan [:mapping :binding-origins]) frames)]
        (-> (reduce install (assoc-in plan [:mapping :binding-origins] origins) (map second frames))
            (update :exceptions #(filterv (fn [{:keys [code id]}]
                                            (not (and (= :cross-reference-input code) (resolved id)))) %)))
        plan)
      plan)))


(defn- branch-members
  "The installed alias selectors precede the newly exposed type input.
   Preserve existing positions and append missing members in reference order."
  [expected current]
  (let [positions (into {} (map (juxt :id :position)) current)
        missing (sort-by :position (remove (comp positions :id) expected))
        first-free (inc (reduce max -1 (vals positions)))
        order (into positions (map-indexed (fn [n row] [(:id row) (+ first-free n)]) missing))]
    (mapv #(assoc % :position (order (:id %))) expected)))


(defn- form-step?
  "An inherited reader can predate numbered installs. Require the exact
   reference in the approved frame and its sole, earlier root version."
  [{:keys [stock target root projected]} stamp [id event]]
  (let [change (juxt :change-id :change-revision)
        row (get-in target [:by-id id])]
    (or (= (change stamp) (change event))
        (and (nil? (:change-revision event)) (nil? (:change-id event))
             (= event (revisions/single-root-event root (projected id)))
             (= id (:input-binding-id event)) (= "ref" (:expression-kind event))
             (uuid? (:ref-fn-id event)) (= (:ref-fn-id event) (:ref-fn-id row))
             (neg? (compare (:created-at event) (:created-at stamp)))
             (migration/same-edn? (payload row) (payload (get-in stock [:by-id id])))))))


(defn- branch-labels
  [{:keys [graph list-paths projected root] :as ctx} history trial trusted {:keys [owner input] :as frame}]
  (let [entries (surface/public-free-entries owner graph)
        ;; Discover candidate names before lowering. The completed group
        ;; must still compile with every historical declaration.
        analysis (stored-analysis compile/analyze-stored trial trusted owner)
        index (ids/slot-id (ids/fn-id "app.forms" :_render-indexed-branch) :branches)
        [reader & more] (when (= owner (ids/fn-id "app.forms" :_render-branch-fits?))
                          (:readers (routes/supplied-reader-ownership graph owner :branches)))
        labels (if (and (= index (:slot-id reader)) (empty? more) (empty? (:callbacks reader)))
                 (let [ports (into {} (map (fn [{:keys [slot-id ext-name]}]
                                             [(if (#{:current-value :value} ext-name)
                                                (ids/slot-id owner ext-name) slot-id) ext-name])) entries)]
                   (public/labels owner ports analysis))
                 (public/supplied-labels owner entries analysis graph @list-paths))
        edges (set (mapcat #(concat (:scope-path %) (:projection-scope-path %)) labels))
        steps (into {} (map #(vector % (revisions/single-root-event root (projected %)))) edges)
        stamp (first (:events frame))
        revision (:change-revision stamp)
        sites (supplied-sites graph owner)
        change (juxt :change-id :change-revision)]
    (when (and input revision (= revision (get-in history [:births owner])) (seq labels)
               (or (nil? reader)
                   (and (= 1 (count labels)) (= (:uses reader) (:scope-path (first labels)))
                        (= [index] (:target-path (first labels)))))
               (not-any? #(or (projected (:id %)) (get-in trial [:by-id (:id %)])
                              (get-in ctx [:histories :binding (:id %)])) labels)
               (every? #(= (change stamp) (change %)) (:events frame))
               (every? (partial form-step? ctx stamp) (:steps frame))
               (every? (fn [[id event]]
                         (and (= id (:input-binding-id event)) (form-step? ctx stamp [id event])
                              (= "ref" (:expression-kind event))
                              (= (:ref-fn-id event) (get-in trial [:by-id id :ref-fn-id])))) steps)
               (every? #(= sites (supplied-sites ((:graph history) %) owner)) (subseq (:cuts history) >= revision)))
      (-> frame (update :routes into labels) (update :steps merge steps)))))


(defn- verify-form-group
  [{:keys [graph stock target] :as ctx} plan history trusted owners prepare]
  (let [proposals (mapv (partial candidate ctx) owners)
        bindings (into {} (map (juxt :id identity)) (mapcat #(get-in graph [:bindings-by-fn %]) owners))]
    (when (every? (fn [{:keys [edits slots] :as proposal}]
                    (and proposal (empty? (:defaults proposal)) (not-any? proposal [:request :constraint :retirement])
                         (= (count edits) (count slots))
                         (every? (fn [[id edit]]
                                   (let [slot (migration/derived-id :lexical-field id)]
                                     (and (get slots slot) (= {:target-path [slot]} edit)))) edits)))
                  proposals)
      (let [reference (reduce add-frame target proposals)]
        (when (every? #(migration/same-edn? (contract stock %) (contract reference %)) owners)
          (when-let [[updated completed] (prepare ctx proposals)]
            (let [trial (reduce add-frame target completed)
                  named (mapv (partial branch-labels updated history trial trusted) completed)]
              (when (every? some? named)
                (let [final (reduce add-frame target named)
                      frames (into {} (map (juxt :owner identity)) named)
                      issues (filterv #(or (bindings (:id %)) (frames (:id %))) (:exceptions plan))]
                  (when (and (seq issues)
                             (every? #(covered? frames (set owners) #{} (constantly false) bindings %) issues)
                             (every? #(= :ordered (checked-inputs updated graph final trusted %)) owners))
                    (install-support target plan named issues)))))))))))


(defn- verify-branch
  [{:keys [target] :as ctx} plan history trusted [predicate :as owners]]
  (let [input (get-in target [:fns predicate :input-type-fn-id])
        adjusted (update-in ctx [:stock :members input] branch-members (get-in target [:members input]))]
    (verify-form-group adjusted plan history trusted owners vector)))


(defn- replay-union
  [{:keys [installed original graph timeline histories root] :as ctx} plan trusted]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))]
    (or (when-let [[adapted owners] (form-branch/union-proposal ctx)]
          (when (every? #(and (installed %) (migration/same-edn? (installed %) (original %))
                              (some (comp pending :id) (get-in graph [:bindings-by-fn %]))
                              (isolated-form-closure ctx %)) owners)
            (when-let [history (revisions/numbered-root-readers @timeline histories root)]
              (verify-form-group adapted plan history trusted owners vector))))
        plan)))


(defn- replay-renderers
  [{:keys [graph target timeline histories root installed original stock] :as ctx} plan trusted]
  (let [history (delay (revisions/numbered-root-readers @timeline histories root))
        pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        same? #(and (installed %) (migration/same-edn? (installed %) (original %)) (isolated-form-closure ctx %))
        approved? #(and (same? %) (migration/same-edn? (contract target %) (contract stock %)))
        prepare #(form-branch/prepare-render %1 %2 approved?)]
    (reduce (fn [current owners]
              (or (when (and (every? uuid? owners) (= (count owners) (count (set owners)))
                             (every? #(some (comp pending :id) (get-in graph [:bindings-by-fn %])) owners)
                             (every? same? owners) @history)
                    (verify-form-group ctx current @history trusted owners prepare))
                  current))
            plan (form-branch/render-groups target))))


(defn- replay-branch
  [{:keys [graph timeline histories root installed original source] :as ctx} plan trusted]
  (let [predicate (ids/fn-id "app.forms" :_render-branch-fits?)
        [writer & others] (filter #(nil? (:ref-fn-id %)) (get-in graph [:bindings-by-fn predicate]))
        [edge & more] (filter #(= predicate (:ref-fn-id %)) (mapcat val (:bindings-by-fn graph)))
        owners [predicate (:fn-id edge)]]
    (or (when (and writer edge (empty? others) (empty? more)
                   (some #(= [:cross-reference-input (:id writer)] ((juxt :code :id) %)) (:exceptions plan))
                   (every? #(and (installed %) (migration/same-edn? (installed %) (original %))
                                 (isolated-form-closure ctx %)) owners))
          (when-let [history (revisions/numbered-root-readers @timeline histories root)]
            (when-let [proposal (form-aliases/installed-proposal ctx plan history writer)]
              (when-let [updated (installed-context ctx source proposal)]
                (verify-branch updated proposal history trusted owners)))))
        plan)))


(defn- nullable-caller
  [{:keys [stock target graph installed original] :as ctx} {:keys [code id] :as issue}]
  (when (= :cross-reference-input code)
    (let [owner (get-in target [:by-id id :fn-id])
          [parent & more] (get-in target [:fns owner :parent-ids])
          approved? (fn [item]
                      (and (installed item) (migration/same-edn? (installed item) (original item))
                           (migration/same-edn? (contract stock item) (contract target item))
                           (original-events ctx (installed item) nil)))
          claim (when (and parent (empty? more)) (nullable-types/claim ctx parent approved?))]
      (when (and claim (get-in graph [:fn-map owner])
                 (isolated-form-closure ctx owner))
        (when-let [frame (candidate ctx owner)]
          (let [trial (add-frame target frame)]
            (when (and (migration/same-edn? (contract stock owner) (contract trial owner))
                       (matched-closure trial (partial same-nested-call? stock trial) owner))
              {:parent parent :owner owner :frame frame :issue issue
               :claim claim})))))))


(defn- nullable-support
  [{:keys [graph target] :as ctx} trusted {:keys [parent owner frame issue]}]
  (let [trial (add-frame target frame)
        result (restore-input-names ctx graph trial trusted owner frame)
        verified (:frame result)
        binding (some #(when (= (:id issue) (:id %)) %) (get-in graph [:bindings-by-fn owner]))]
    (when (and (= :ordered (:match result))
               (covered? {owner verified} #{owner} #{} (constantly false) {(:id issue) binding} issue))
      (when-let [exposed (public-only ctx graph target trusted parent)]
        [verified (:frame exposed)]))))


(defn- replay-nullable-types
  [{:keys [source] :as ctx} plan trusted]
  (let [calls (keep #(nullable-caller ctx %) (:exceptions plan))
        owners (mapcat (juxt :parent :owner) calls)]
    (or (when (and (seq calls) (apply distinct? owners))
          (when-let [proposal (reduce (fn [current call]
                                        (or (nullable-types/proposal ctx current (:claim call)) (reduced nil)))
                                      plan calls)]
            (when-let [updated (installed-context ctx source proposal)]
              (let [support (mapv (partial nullable-support updated trusted) calls)]
                (when (every? some? support)
                  (let [result (install-support (:target updated) proposal (mapcat identity support) (map :issue calls))]
                    (when-let [actual (installed-context updated source result)]
                      (when (every? #(= :ordered (checked-inputs actual (:graph actual) (:target actual) trusted %)) owners)
                        result))))))))
        plan)))


(defn- installed-writer-frame
  [{:keys [installed original target stock origins projected] :as ctx} index owner]
  (when (and (installed owner) (migration/same-edn? (installed owner) (original owner)))
    (when-let [{:keys [input shadow members routes] :as frame} (or (inherited-writers/proposal ctx index owner)
                                                                   (inherited-writers/annotated-input ctx index owner))]
      (let [events (original-events ctx (installed owner) nil)
            steps (into {} (map (fn [edge] [edge (label-step ctx edge)])) (mapcat :scope-path routes))
            trial (add-frame (update-in target [:members input] #(remove #{shadow} %)) frame)]
        (when (and events (isolated-form-closure ctx owner)
                   (every? #(copied-port-version ctx owner % revisions/single-root-event) (get-in target [:members input]))
                   (every? member? members)
                   (every? #(and (route? %) (not (projected (:id %)))
                                 (not (origins [[owner (:scope-path %)] (:target-path %)]))) routes)
                   (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) (vals steps))
                   (apply = (map (comp class :created-at) (concat events (vals steps))))
                   (migration/same-edn? (contract stock owner) (contract trial owner))
                   (matched-closure trial (partial same-nested-call? stock trial) owner))
          (assoc frame :events events :steps steps
                 :births (into {} (map (fn [r] [(first (:projection-path r)) (route-stamp events steps {} r)])) routes)))))))


(defn- service-frame
  [{:keys [target stock installed original origins projected root] :as ctx}
   {:keys [owner input shadow members routes] :as frame}]
  (let [events (original-events ctx (installed owner) nil)
        parent (first (get-in target [:fns owner :parent-ids]))
        [preset & more] (get-in target [:bindings parent])
        writer (revisions/single-root-event root (projected (:id preset)))
        steps (route-steps ctx routes events false false)
        trial (add-frame (update-in target [:members input] #(remove #{shadow} %)) frame)]
    (when (and events writer (empty? more) (installed owner)
               (migration/same-edn? (installed owner) (original owner))
               (isolated-form-closure ctx owner)
               (every? #(copied-port-version ctx owner % revisions/single-root-event) (get-in target [:members input]))
               (every? member? members)
               (every? #(and (not (projected (:id %))) (not (get-in target [:by-id (:id %)]))
                             (or (:public-name %) (not (origins [[owner (:scope-path %)] (:target-path %)])))) routes)
               (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) (vals steps))
               (apply = (map (comp class :created-at) (concat events [writer] (vals steps))))
               (neg? (compare (:created-at writer) (:created-at (first events))))
               (migration/same-edn? (contract stock owner) (contract trial owner)))
      (let [births (into {} (for [[field reads] (group-by (comp first :projection-path) routes)
                                  :when field]
                              [field (first (sort-by (juxt :created-at :id) (map #(route-stamp events steps {} %) reads)))]))]
        (assoc frame :events events :steps steps :births births
               :labels (filterv :public-name routes) :routes (filterv (complement :public-name) routes)
               :adapter-stamps (into {} (keep (fn [{:keys [id target-path public-name]}]
                                                (when-let [event (and public-name (births (first target-path)))]
                                                  [id event]))) routes))))))


(defn- replay-inherited-writers
  [{:keys [source root graph target] :as ctx} plan trusted]
  (let [index (delay (native-links/child-index source root))
        pending (filter #(= :rename-projection-required (:code %)) (:exceptions plan))
        services (service-calls/installed-frames ctx (set (map :id pending)) trusted)
        verified (mapv (partial service-frame ctx) services)
        frames (into (if (every? some? verified) (into {} (map (juxt :owner identity)) verified) {})
                     (keep (fn [{:keys [id]}]
                             (when-let [frame (installed-writer-frame ctx index id)]
                               [id frame]))) pending)]
    (or (when (seq frames)
          (let [support (map frames (sort (keys frames)))
                clean (inherited-writers/remove-copies plan support)
                result (install-support target clean support (filter (comp frames :id) pending))]
            (when-let [actual (installed-context ctx source result)]
              (when (every? #(= :ordered (checked-inputs actual graph (:target actual) trusted %)) (keys frames))
                result))))
        plan)))


(defn- reordered-frame
  [{:keys [target stock installed original root histories origins projected] :as ctx}
   {:keys [owner input shadow members routes published] :as frame}]
  (let [birth (revisions/historical-function root (get-in histories [:fn owner]))
        steps (route-steps ctx routes [birth] false false)
        local (remove #{shadow} (get-in target [:members input]))
        defaults (into {} (map (fn [m] [(:id m) {:input-default (:input-default m)}])) published)
        trial (add-frame (assoc-in target [:members input] local) (assoc frame :defaults defaults))
        positions (into {} (map (juxt :id :position)) local)
        pinned (update-in stock [:members input]
                          (partial mapv #(cond-> % (positions (:id %)) (assoc :position (positions (:id %))))))]
    (when (and birth (installed owner) (migration/same-edn? (installed owner) (original owner))
               (isolated-form-closure ctx owner)
               (every? member? members)
               (every? #(and (route? %) (not (projected (:id %)))
                             (not (origins [[owner (:scope-path %)] (:target-path %)]))) routes)
               (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) (vals steps))
               (apply = (map (comp class :created-at) (cons birth (vals steps))))
               (migration/same-edn? (contract pinned owner) (contract trial owner)))
      (let [reads (group-by (comp first :projection-path) routes)
            first-read #(first (sort-by (juxt :created-at :id) (map (partial route-stamp [birth] steps {}) (reads %))))]
        (when (every? (comp reads :slot-id) members)
          (assoc frame :events [birth] :steps steps
                 :births (into {} (map (fn [{:keys [slot-id]}] [slot-id (first-read slot-id)])) members)))))))


(defn- replay-reordered
  [{:keys [source graph target] :as ctx} plan trusted]
  (let [pending (filter #(= :rename-projection-required (:code %)) (:exceptions plan))
        groups (group-by :declaration (keep #(reordered/frame ctx (:id %)) pending))]
    (reduce (fn [current frames]
              (or (when-let [[stamp defaults] (reordered/publication ctx frames)]
                    (let [support (mapv (partial reordered-frame ctx) frames)
                          owners (set (map :owner frames))]
                      (when (every? some? support)
                        (let [clean (-> current
                                        (inherited-writers/remove-copies frames)
                                        (update-in [:additions :fn-slot-version] into (map (partial member-version stamp) defaults)))
                              result (install-support target clean support (filter (comp owners :id) pending))]
                          (when-let [actual (installed-context ctx source result)]
                            (when (every? #(= :ordered (checked-inputs actual graph (:target actual) trusted %)) owners)
                              result))))))
                  current))
            plan (vals groups))))


(defn- forwarded-support
  [{:keys [target stock] :as ctx} inputs]
  (let [frames (mapv (fn [{:keys [owner slots]}]
                       (when-let [frame (candidate ctx owner)]
                         (update frame :slots merge slots))) inputs)]
    (when (every? some? frames)
      (let [trial (reduce add-frame target frames)
            compatible? (memoize (partial same-nested-call? stock trial))
            owners (map :owner frames)
            closure (set (mapcat #(matched-closure trial (constantly true) %) owners))
            missing (sort (remove compatible? closure))
            helpers (mapv (partial candidate ctx) missing)]
        (when (and (not-any? (set owners) missing) (every? some? helpers))
          (let [complete (reduce add-frame trial helpers)
                matched? (memoize (partial same-nested-call? stock complete))]
            (when (every? #(matched-closure complete matched? %) owners)
              (into frames helpers))))))))


(defn- forwarded-family
  [{:keys [source graph target] :as ctx} plan trusted {:keys [owners fields]}]
  (let [inputs (mapv (partial forwarded/installed-input ctx) (sort owners))]
    (when (and (every? some? inputs)
               (every? #(isolated-form-closure ctx %) owners)
               (every? (fn [{:keys [owner input]}]
                         (every? #(copied-port-version ctx owner % revisions/single-root-event) (get-in target [:members input])))
                       inputs))
      (when-let [published (forwarded/install-defaults source plan target fields)]
        (let [prepared (inherited-writers/remove-copies published inputs)]
          (when-let [local (installed-context ctx source prepared)]
            (let [adjusted (reduce (fn [current {:keys [input pinned slots]}]
                                     (-> current
                                         (assoc-in [:stock :members input] pinned)
                                         (update-in [:target :fields] merge slots)))
                                   local inputs)]
              (when-let [support (forwarded-support adjusted inputs)]
                (let [lifted (filter #(and (= :rename-projection-required (:code %)) (owners (:id %))) (:exceptions plan))
                      result (install-support (:target local) prepared support lifted)]
                  (when-let [actual (installed-context ctx source result)]
                    (when (every? #(= :ordered (checked-inputs actual graph (:target actual) trusted (:owner %))) support)
                      result)))))))))))


(defn- replay-forwarded
  [ctx plan trusted]
  (let [pending (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan))]
    (reduce (fn [current family] (or (forwarded-family ctx current trusted family) current))
            plan (forwarded/families ctx pending))))


(defn- header-frame
  [{:keys [root histories installed target projected origins] :as ctx} {id :root rows :rows}]
  (let [events (original-events ctx (installed id) nil)
        steps (route-steps ctx rows events false false)
        stamp (juxt :change-id :change-revision)
        source (fn [slot]
                 (let [versions (get-in histories [:fn-slot (ids/fn-slot-id id slot)])]
                   (or (revisions/single-root-event root versions)
                       (revisions/installed-position root versions))))
        fields (into {} (map (fn [r] (let [slot (first (:projection-path r))] [slot (source slot)]))) rows)]
    (when (and events (seq steps) (every? some? (vals fields))
               (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))
                             (pos-int? (:change-revision %))) (vals steps))
               (apply = (map stamp (vals steps)))
               (apply = (map (comp class :created-at) (concat events (vals fields) (vals steps))))
               (every? #(and (not (projected (:id %))) (not (origins [[id (:scope-path %)] (:target-path %)]))) rows))
      {:owner id :input (get-in target [:fns id :input-type-fn-id]) :routes rows
       :events events :births fields :steps steps})))


(defn- header-caller
  [{:keys [graph stock target] :as ctx} plan trusted known issues owner]
  (let [closure (matched-closure target (constantly true) owner known)
        rows (get-in target [:bindings owner])]
    (when (and (seq rows) (every? (comp issues :id) rows) (some known closure)
               (not (known owner)) (isolated-form-closure ctx owner))
      (let [missing (sort (remove #(or (known %) (same-nested-call? stock target %)) (disj closure owner)))
            frame (candidate ctx owner)
            helpers (mapv (partial candidate ctx) missing)]
        (when (and frame (every? some? helpers)
                   (not-any? (fn [id] (some (comp issues :id) (get-in target [:bindings id]))) missing))
          (let [trial (reduce add-frame (add-frame target frame) helpers)
                matched? #(or (known %) (same-nested-call? stock trial %))]
            (when (matched-closure trial matched? owner known)
              (let [checked (restore-input-names (assoc ctx ::alias-peers true) graph trial trusted owner frame)]
                (when (= :ordered (:match checked))
                  (let [support (conj helpers (:frame checked))
                        result (install-support target plan support (map (comp issues :id) rows))]
                    (when-let [actual (installed-context ctx (:source ctx) result)]
                      (when (every? #(= :ordered (checked-inputs actual graph (:target actual) trusted (:owner %))) support)
                        [actual result owner]))))))))))))


(defn- header-callers
  [ctx plan trusted owners]
  (loop [{:keys [target] :as current} ctx result plan verified owners]
    (let [issues (into {} (keep #(when (= :cross-reference-input (:code %)) [(:id %) %])) (:exceptions result))
          callers (into (sorted-set) (comp (keep #(get-in target [:by-id % :fn-id])) (remove verified)) (keys issues))]
      (if-let [[updated installed owner] (some #(header-caller current result trusted verified issues %) callers)]
        (recur updated installed (conj verified owner))
        result))))


(defn- replay-headers
  [{:keys [target graph source installed] :as ctx} plan trusted]
  (let [pending (filter #(= :rename-projection-required (:code %)) (:exceptions plan))]
    (or (when-let [groups (headers/installed-groups graph (set (map :id pending)))]
          (let [owners (set (mapcat :owners groups))
                parents (mapv (partial header-frame ctx) groups)]
            (when (and (every? some? parents) (every? #(isolated-form-closure ctx %) owners))
              (let [trial (reduce add-frame target parents)
                    children (sort (remove (set (map :owner parents)) owners))
                    restore (fn [id]
                              (when-let [events (original-events ctx (installed id) nil)]
                                (let [frame {:owner id :input (get-in target [:fns id :input-type-fn-id]) :events events}]
                                  (if (= :ordered (checked-inputs ctx graph trial trusted id))
                                    frame
                                    (:frame (restore-input-names ctx graph trial trusted id frame))))))
                    frames (into parents (map restore) children)]
                (when (every? some? frames)
                  (let [result (install-support target plan frames (filter (comp owners :id) pending))]
                    (when-let [actual (installed-context ctx source result)]
                      (when (and (headers/verified? (:target actual) trusted groups)
                                 (every? #(= :ordered (checked-inputs actual graph (:target actual) trusted %)) owners))
                        (header-callers actual result trusted owners)))))))))
        plan)))


(defn- writer-history
  "A root reference can change its callee without changing its input field.
   Preserve both versions. Only the field exists from the first write."
  [{:keys [root histories projected target origins] :as ctx} id]
  (let [rows (get-in histories [:binding id])
        [before after] (sort-by :created-at rows)
        row (get-in target [:by-id id])
        path (:target-path row)
        stable #(dissoc % :created-at :author-id :author-label :id :ref-fn-id :change-id :change-revision)]
    (when (and (= 2 (count rows)) (every? #(revisions/single-root-event root [%]) rows)
               (= (class (:created-at before)) (class (:created-at after)))
               (neg? (compare (:created-at before) (:created-at after)))
               (not= (:id before) (:id after)) (= (stable before) (stable after))
               (= id (:binding-id before) (:id row) (origins [[(:fn-id row) []] path]))
               (= [] (:scope-path row)) (= [(:slot-id before)] path)
               (= (:fn-id before) (:fn-id row)) (= "ref" (:expression-kind row))
               (every? uuid? [(:ref-fn-id before) (:ref-fn-id after) (:slot-id before)])
               (not= (:ref-fn-id before) (:ref-fn-id after)) (= (:ref-fn-id after) (:ref-fn-id row))
               (migration/same-edn? (sort-by :id (map #(migration/path-binding {} % true) rows))
                                    (sort-by :id (projected id))))
      (assoc ctx ::writer id ::writer-birth before ::writer-current (last (sort-by :created-at (projected id)))))))


(defn- shared-writer-routes?
  "All archived readers receive the same complete field. Only restore
   the public labels after the nested helper contracts are in place."
  [members routes]
  (and (= 1 (count members)) (next routes)
       (every? #(and (= "projection" (:expression-kind %)) (= [] (:projection-scope-path %))
                     (seq (:scope-path %)) (= [(first members)] (:target-path %) (:projection-path %))) routes)))


(defn- writer-members
  [{:keys [target origins] :as proof} owner issues]
  (when-let [frame (candidate proof owner)]
    (let [members (set (map :slot-id (:members frame)))
          writers (map #(get-in target [:by-id (:id %)]) issues)]
      (when (and (= (count issues) (count members))
                 (= members (set (map (comp first :target-path) writers)))
                 (every? #(and (= [] (:scope-path %)) (= "ref" (:expression-kind %))
                               (= 1 (count (:target-path %)))
                               (= (:id %) (origins [[owner []] (:target-path %)]))) writers)
                 (not-any? seq ((juxt :edits :defaults :slots) frame))
                 (or (empty? (:routes frame)) (shared-writer-routes? members (:routes frame)))
                 (not-any? frame [:constraint :retirement :request]))
        frame))))


(defn- same-member-set?
  [stock target owner]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        local (get-in target [:members input])
        positions (into {} (map (juxt :id :position)) (get-in stock [:members input]))]
    (and (seq local) (= (count local) (count positions))
         (every? #(contains? positions (:id %)) local)
         (same-nested-call? stock (assoc-in target [:members input]
                                            (mapv #(assoc % :position (positions (:id %))) local)) owner))))


(defn- restored-helper?
  "A previously restored helper may already forward a writer to its
   aliases. Verify every original read including implicit dependencies."
  [{:keys [target stock installed original graph histories] :as ctx} trusted owner]
  (when (and (installed owner) (migration/same-edn? (installed owner) (original owner)))
    (let [rows (get-in target [:bindings owner])
          added (remove #(get-in stock [:by-id (:id %)]) rows)
          projections (remove :public-root added)
          ;; Sibling references in a conditional are independent. Require
          ;; one writer for the common source of every restored projection.
          source (:projection-path (first projections))
          [writer & other] (filter #(and (:ref-fn-id %) (= source (:target-path %))) rows)
          [slot] (:target-path writer)]
      (and (or (same-member-set? stock target owner)
               (and writer (empty? other) (seq projections)
                    (every? #(and (route? %) (nil? (get-in histories [:binding (:id %)]))
                                  (nil? (get-in histories [:item (:id %)]))) added)
                    (every? #(= ["projection" [] [slot]]
                                (mapv % [:expression-kind :projection-scope-path :projection-path])) projections)
                    (same-nested-call? stock (update-in target [:bindings owner] (partial remove (set added))) owner)
                    (when-let [analysis (checked-analysis target trusted owner)]
                      (matching-ports? ctx {:fn-id owner :binding-id (:id writer) :slot-id slot}
                                       (concat projections (hidden-writer-reads analysis owner slot))))))
           (= :ordered (checked-inputs ctx graph target trusted owner))))))


(defn- writer-support
  [{:keys [target stock graph] :as ctx} proof trusted {:keys [owner members] :as frame}]
  (when-let [closure (isolated-form-closure ctx owner)]
    (let [needed (sort (remove #(same-nested-call? stock target %) (disj closure owner)))
          restored (set (filter (partial restored-helper? ctx trusted) needed))
          helpers (mapv (partial candidate ctx) (remove restored needed))]
      (when (and (or (next members) (::writer proof) (seq restored)) (every? some? helpers))
        (let [trial (reduce add-frame (add-frame target frame) helpers)]
          (when (matched-closure trial #(or (restored %) (same-nested-call? stock trial %)) owner)
            (let [checked (restore-input-names (assoc proof ::installed-readers true) graph trial trusted owner frame)
                  routes (:routes (:frame checked))
                  sources (set (keep #(when (= [] (:projection-scope-path %)) (:projection-path %)) routes))]
              (when (and (= :ordered (:match checked))
                         (every? #(sources [(:slot-id %)]) members))
                (let [named (mapv (fn [{:keys [owner] :as helper}]
                                    (if (or (empty? (:routes frame))
                                            (= :ordered (checked-inputs ctx graph trial trusted owner)))
                                      helper
                                      (:frame (restore-input-names (assoc proof ::installed-readers true)
                                                                   graph trial trusted owner helper)))) helpers)]
                  (when (every? some? named) (conj named (:frame checked))))))))))))


(defn- writer-family
  [{:keys [target installed original graph] :as ctx} plan trusted owner issues]
  (let [[edge & more] (filter #(next (get-in ctx [:histories :binding %])) (map :id issues))]
    (when (and (empty? more) (installed owner)
               (migration/same-edn? (installed owner) (original owner)))
      (when-let [proof (if edge (writer-history ctx edge) ctx)]
        (when-let [frame (writer-members proof owner issues)]
          (when-let [support (writer-support ctx proof trusted frame)]
            (let [result (install-support target plan support issues)]
              (when-let [actual (installed-context ctx (:source ctx) result)]
                (when (every? #(= :ordered (checked-inputs actual graph (:target actual) trusted (:owner %))) support)
                  [actual result])))))))))


(defn- install-filter-defaults
  "Existing memberships keep their old versions. Add the defaults at
   the actual installation revision, retaining the current positions."
  [plan frame]
  (let [stamp (first (:events frame))
        members (:installed-defaults frame)
        defaults (into {} (map (juxt :id #(select-keys % [:input-default]))) members)]
    (-> plan
        (update-in [:additions :fn-slot] #(mapv (partial project defaults :id) %))
        (update-in [:additions :fn-slot-version] into (map #(member-version stamp (payload %)) (ordered members))))))


(defn- filter-support
  [{:keys [target stock] :as ctx} parent child frames]
  (when-let [closure (isolated-form-closure ctx child)]
    (let [changed (sort (remove #(same-nested-call? stock target %) (disj closure child parent)))
          adjusted (assoc ctx :stock (filters/comparison ctx changed))
          helpers (mapv (partial candidate adjusted) changed)
          support (into frames helpers)]
      (when (and (closure parent) (every? some? helpers)
                 (filters/single-installation? ctx support))
        [(:stock adjusted) support]))))


(defn- filter-family
  [{:keys [graph target] :as ctx} plan trusted owner pending issues]
  (let [[parent & more] (get-in target [:fns owner :parent-ids])]
    (when (and (empty? more) (pending owner) (pending parent) (next issues))
      (when-let [frames (filters/proposals ctx parent owner issues)]
        (when-let [[index support] (filter-support ctx parent owner frames)]
          (let [lifted (conj issues (pending parent) (pending owner))
                amended (reduce install-filter-defaults (install-support target plan support lifted) frames)
                result (filters/complete-readers ctx amended support)]
            (when-let [actual (and result (installed-context ctx (:source ctx) result))]
              (let [compiled (:target actual)]
                (when (and (every? #(migration/same-edn? (contract index (:owner %)) (contract compiled (:owner %))) support)
                           (matched-closure compiled (partial same-nested-call? index compiled) owner)
                           (every? #(= :ordered (checked-inputs actual graph compiled trusted %)) [parent owner]))
                  [actual result])))))))))


(defn- replay-filters
  [ctx plan trusted]
  (let [pending (into {} (keep #(when (= :rename-projection-required (:code %)) [(:id %) %])) (:exceptions plan))
        groups (group-by #(get-in ctx [:target :by-id (:id %) :fn-id])
                         (filter #(= :cross-reference-input (:code %)) (:exceptions plan)))]
    (second (reduce (fn [[current result :as state] [owner issues]]
                      (or (filter-family current result trusted owner pending issues) state))
                    [ctx plan] (sort-by key groups)))))


(defn- replay-inherited-conditions
  [{:keys [graph target] :as ctx} plan trusted]
  (let [groups (group-by #(get-in target [:by-id (:id %) :fn-id])
                         (filter #(= :cross-reference-input (:code %)) (:exceptions plan)))]
    (reduce (fn [current [owner issues]]
              (or (when-let [aligned (conditional-inputs/inherited ctx owner)]
                    (when-let [frame (candidate aligned owner)]
                      (apply-frames aligned current graph trusted {owner frame} issues)))
                  current))
            plan (sort-by key groups))))


(defn- forwarded-member
  "A helper may have no unresolved writer yet expose a nested operand
   instead of its original argument. Require an unchanged physical field
   at every forwarding site and a single public argument in the source."
  [{:keys [graph target]} {:keys [members routes owner] :as frame}]
  (let [[{field :slot-id} & others] members
        label (get-in target [:fields field :name])]
    (when (and field (empty? others) (string? label)
               (every? #(and (not (:public-root %)) (= [field] (:target-path %) (:projection-path %))) routes)
               (= {:names [(keyword label)] :accepted #{(keyword label)}} (surface/surface-names owner graph)))
      frame)))


(defn- forwarded-existing?
  "An inherited member and a downstream reader can have distinct IDs.
   Match the public declaration to the original read, then follow only
   unchanged references to that exact physical address."
  [{:keys [graph stock target root projected]} {:keys [input owner routes]}]
  (let [[{:keys [scope-path target-path projection-path public-root]} & extra] routes
        [field] projection-path
        label (some-> (get-in target [:fields field :name]) keyword)
        [member & more] (filter #(= field (:slot-id %)) (get-in target [:members input]))]
    (when (and member (empty? more) (empty? extra) (not public-root)
               (= projection-path [field]) (= 1 (count target-path)) label
               (= label (some-> (get-in target [:fields (first target-path) :name]) keyword))
               (some #(and (= label (:ext-name %)) (= target-path [(:slot-id %)]) (not (:captured? %)))
                     (surface/public-free-entries owner graph))
               (every? (fn [id]
                         (let [edge (get-in target [:by-id id])]
                           (and (= "ref" (:expression-kind edge))
                                (revisions/single-root-event root (projected id))
                                (same-nested-call? stock target (:ref-fn-id edge)))))
                       scope-path))
      (try
        (let [reads (:readers (routes/supplied-reader-ownership graph owner label))
              [site & others] (filter #(= target-path [(:slot-id %)]) reads)]
          (and site (empty? others) (empty? (:callbacks site)) (= scope-path (:uses site))))
        (catch clojure.lang.ExceptionInfo error
          (when-not (= ::routes/unsupported (:type (ex-data error))) (throw error)))))))


(defn- replay-forwarded-members
  [{:keys [graph target stock installed] :as ctx} plan trusted]
  (let [available (into {} (keep (fn [id]
                                   (when-let [frame (missing-projections ctx id)]
                                     [id frame]))) (keys installed))
        frames (into {} (filter #(forwarded-member ctx (val %))) available)
        trial (reduce add-frame target (vals frames))
        compatible? (memoize (partial same-nested-call? stock trial))
        ordered? (memoize #(= :ordered (checked-inputs ctx graph trial trusted %)))
        ;; Install a whole dependency chain or leave it unchanged. A
        ;; successful check may have relied on another proposed field.
        complete? (fn [id]
                    (when-let [dependencies (matched-closure trial compatible? id)]
                      (every? ordered? (filter frames dependencies))))
        support (map frames (filter complete? (sort (keys frames))))
        base (reduce add-frame target support)
        existing (keep (fn [[id frame]]
                         (when (and (empty? (:members frame)) (forwarded-existing? ctx frame))
                           (let [result (add-frame base frame)]
                             (when (and (same-nested-call? stock result id)
                                        (= :ordered (checked-inputs ctx graph result trusted id)))
                               frame)))) available)]
    (install-support target plan (concat support (sort-by :owner existing)) [])))


(defn- shared-condition-port
  "Both branches read the same slot through one root argument. A
   specialization may fix this argument while still sharing other inputs."
  [rows]
  (let [[a b & more] (filter :projection-path rows)
        edges (set (keep #(when (and (= "ref" (:expression-kind %)) (= [] (:scope-path %))) (:id %)) rows))
        port (:projection-path a)]
    (when (and (= 2 (count edges)) b (empty? more)
               (= 1 (count port)) (uuid? (first port))
               (= 1 (count (:target-path a))) (= (:target-path a) (:target-path b))
               (= port (:projection-path b))
               (= [] (:projection-scope-path a) (:projection-scope-path b))
               (= edges (set (map (comp first :scope-path) [a b])))
               (not-any? :public-root rows))
      port)))


(defn- replay-native-references
  [ctx plan trusted]
  (let [resolved (set (filter (partial installed-native-reference? ctx trusted) (:exceptions plan)))]
    (if (seq resolved)
      (update plan :exceptions #(filterv (complement resolved) %))
      plan)))


(defn- replay-condition-labels
  "Recover direct-call names even when the archived conditional has no
   rename issue of its own. Public rows stay local to each invocation."
  [{:keys [graph target] :as ctx} plan trusted]
  (let [conditional (ids/fn-id "core.logic" :if)
        family (fn [[owner children]]
                 (when (= [conditional] (get-in target [:fns owner :parent-ids]))
                   (when-let [port (shared-condition-port (get-in target [:bindings owner]))]
                     (cons owner
                           (filter (fn [id]
                                     (let [[row & more] (get-in target [:bindings id])]
                                       (and (empty? more) (= [owner] (get-in target [:fns id :parent-ids]))
                                            (= [] (:scope-path row)) (= port (:target-path row))
                                            (= "value" (:expression-kind row)) (:value-present row))))
                                   children)))))
        owners (sort (set (mapcat family (:children-by-fn graph))))
        support (keep (fn [id]
                        (when (isolated-form-closure ctx id)
                          (let [frame (:frame (public-only ctx graph target trusted id))]
                            (when (and frame (every? :public-root (:routes frame))) frame))))
                      owners)]
    (if (seq support)
      (let [result (install-support target plan support [])
            current (installed-context ctx (:source ctx) result)]
        (if (and current (every? #(= :ordered (checked-inputs current graph (:target current) trusted (:owner %))) support))
          result
          plan))
      plan)))


(defn- replay-query-parser
  [{:keys [graph] :as ctx} plan trusted]
  (query-parser/replay-direct ctx plan install-support (partial installed-context ctx (:source ctx))
                              (fn [current owner]
                                (= :ordered (checked-inputs current graph (:target current) trusted owner)))))


(defn- replay-validated-inputs
  [expected propose {:keys [target graph] :as ctx} plan trusted]
  (let [groups (group-by #(get-in target [:by-id (:id %) :fn-id])
                         (filter #(= :cross-reference-input (:code %)) (:exceptions plan)))
        pair (fn [[owner issues]]
               (when-let [frame (propose ctx trusted owner issues)]
                 (when (and (isolated-form-closure ctx owner)
                            (= expected (checked-inputs ctx graph (add-frame target frame) trusted owner)))
                   [frame issues])))
        pairs (keep pair (sort-by key groups))]
    (install-support target plan (map first pairs) (mapcat second pairs))))


(defn- replay-journals
  [ctx plan trusted]
  (let [events #(original-events ctx ((:installed ctx) %) nil)]
    (replay-validated-inputs :captured #(attempts/shared-journal %1 %2 %3 %4 events) ctx plan trusted)))


(defn- replay-validations
  [ctx plan trusted]
  (replay-validated-inputs :ordered (fn [current _ owner issues] (validation-inputs/frame current owner issues)) ctx plan trusted))


(defn- replay-exports
  [{:keys [graph] :as ctx} plan trusted]
  (let [ordered? (fn [current owner]
                   (= :ordered (checked-inputs current graph (:target current) trusted owner)))]
    (exports/replay ctx plan {:candidate (partial candidate ctx) :install install-support
                              :copied-port copied-port-event
                              :analyze #(checked-analysis %1 trusted %2)
                              :resolve-plan (partial installed-context ctx (:source ctx))
                              :ordered? ordered? :request request-readers/installed-relay})))


(defn- replay-request-readers
  [observe? {:keys [target graph] :as ctx} plan trusted]
  (let [pending (into #{} (map #(or (get-in target [:by-id (:id %) :fn-id]) (:id %))) (:exceptions plan))
        checks (assoc ctx :accept-analysis? (fn [analysis]
                                              (and (request-readers/compatible-query? analysis)
                                                   (or (not observe?) (request-readers/single-effect? trusted analysis)))))
        ordered? (fn [trial owner]
                   (and (or (not observe?) (matched-closure trial (complement pending) owner))
                        (= :ordered (checked-inputs checks graph trial trusted owner))))
        support (request-readers/frames ctx pending add-frame ordered? observe?)]
    (install-support target plan support [])))


(defn- view-pair
  [{:keys [graph target stock] :as ctx} trusted [id [issue & more]]]
  (let [row (get-in target [:by-id (:id issue)])
        [parent & extra] (get-in target [:fns id :parent-ids])]
    (when (and parent (empty? extra) (empty? more)
               (= "inputs" (get-in target [:fields (first (:target-path row)) :name]))
               (empty? (get-in graph [:children-by-fn id]))
               (= #{id} (set (get-in graph [:children-by-fn parent]))))
      (when-let [outer (shared-port ctx parent)]
        (when-let [inner (shared-parent-reader ctx {parent outer} id)]
          (let [pair [outer inner]
                trial (reduce add-frame target pair)]
            (when (and (get-in inner [:edits (:id issue)])
                       (every? #(and (= (contract stock %) (contract trial %))
                                     (= :ordered (checked-inputs ctx graph trial trusted %))) [id parent]))
              pair)))))))


(defn- replay-view-inputs
  "Restore an inherited inputs record and its original writer together."
  [{:keys [graph target] :as ctx} plan trusted]
  (let [groups (group-by #(get-in target [:by-id (:id %) :fn-id])
                         (filter #(= :cross-reference-input (:code %)) (:exceptions plan)))
        current (assoc ctx :current-projections? true :view-inputs? true)
        pairs (keep (partial view-pair current trusted) (sort-by (comp str key) groups))
        support (vec (mapcat identity pairs))]
    (if (seq support)
      (let [issues (mapcat (comp groups :owner second) pairs)
            result (install-support target plan support issues)
            after (:target (installed-context ctx (:source ctx) result))]
        (if (and after (every? #(= :ordered (checked-inputs ctx graph after trusted (:owner %))) support))
          result plan))
      plan)))


(defn- replay-shared-requests
  [{:keys [graph target] :as ctx} plan trusted]
  (let [groups (group-by #(get-in target [:by-id (:id %) :fn-id])
                         (filter #(= :cross-reference-input (:code %)) (:exceptions plan)))
        ordered? (fn [trial id] (= :ordered (checked-inputs ctx graph trial trusted id)))
        support (vec (keep (fn [[owner issues]]
                             (when owner
                               (request-readers/shared ctx owner issues #(ordered? (add-frame target %) owner))))
                           (sort-by key groups)))]
    (if (seq support)
      (let [owners (map :owner support)
            result (install-support target plan support (mapcat groups owners))
            actual (installed-context ctx (:source ctx) result)]
        (if (and actual (every? (partial ordered? (:target actual)) owners)) result plan))
      plan)))


(defn- empty-tag-children
  [ctx trusted]
  (let [options (assoc ctx :current-projections? true :empty-tag-children? true)
        stamp (fn [rows id] (or (label-step ctx id) (current-operand options rows id)))]
    #(execution-items/empty-children ctx % trusted stamp)))


(defn- replay-tag-inputs
  "An unbound optional argument of a child tag can surface as an input of
   a static page. Install only groups reachable from a checked public root."
  [{:keys [graph target] :as ctx} plan trusted]
  (let [hiccup (ids/fn-id "web.html" :hiccup)
        empty-children (empty-tag-children ctx trusted)
        owners (sort (get-in graph [:children-by-fn hiccup]))
        frames (into [] (comp (mapcat #(vector (child-attributes ctx %) (empty-children %)))
                              (remove nil?)) owners)
        trial (reduce add-frame target frames)
        roots (distinct (map :owner frames))
        ordered? (fn [t id] (= :ordered (checked-inputs ctx graph t trusted id)))
        checked (filterv (partial ordered? trial) roots)
        supported (into #{} (mapcat (partial isolated-form-closure ctx)) checked)
        support (filterv (comp supported :owner) frames)]
    (or (when (seq support)
          (let [updated (install-support target plan support [])
                actual (installed-context ctx (:source ctx) updated)]
            (when (and actual (every? (partial ordered? (:target actual)) checked)) updated)))
        plan)))


(defn- mounted-method-literal
  [{:keys [target graph timeline] :as ctx} trusted owner id blocked]
  (let [row (get-in target [:by-id id])
        eligible? (fn [i]
                    (and (not (blocked i))
                         (or (not (get-in graph [:fn-map i])) ((:reader-isolated? @timeline) i))))]
    (when (and (= "value" (:expression-kind row)) (= [] (:scope-path row))
               (= ["method"] (mapv #(get-in target [:fields % :name]) (:target-path row))))
      (when-let [nodes (matched-closure target eligible? owner)]
        (let [stamp (last (sort-by (juxt :created-at :id) (revisions/closure-events ctx nodes)))]
          (when (revisions/single-root-event (:root ctx) [stamp])
            (when-let [frame (method-readers/mounted-literal ctx owner id stamp)]
              (when (= :ordered (checked-inputs ctx graph (add-frame target frame) trusted owner))
                frame))))))))


(defn- replay-mounted-literals
  [{:keys [target] :as ctx} plan trusted]
  (let [owner (fn [{:keys [id]}] (or (get-in target [:by-id id :fn-id]) id))
        pending (group-by owner (:exceptions plan))
        blocked (set (keys pending))
        pairs (keep (fn [[i [{:keys [code id] :as issue} & others]]]
                      (when (and (empty? others) (= code :cross-reference-input))
                        (when-let [frame (mounted-method-literal ctx trusted i id (disj blocked i))]
                          [frame issue])))
                    (sort-by key pending))]
    (install-support target plan (map first pairs) (map second pairs))))


(defn- replay-method-readers
  [{:keys [target] :as ctx} plan trusted]
  (let [groups (group-by #(get-in target [:by-id (:id %) :fn-id])
                         (filter #(= :cross-reference-input (:code %)) (:exceptions plan)))
        ready? (memoize (fn [id] (not (groups id))))
        support (keep (fn [[owner [issue & extra]]]
                        (let [id (:id issue)
                              edge (get-in target [:by-id id])]
                          (when (and owner (empty? extra) (= [method/method-port] (:target-path edge))
                                     (:ref-fn-id edge) (matched-closure target ready? (:ref-fn-id edge)))
                            (when-let [frame (method-readers/frame ctx owner id
                                                                   #(checked-analysis (add-frame target %) trusted owner))]
                              [frame issue]))))
                      (sort-by key groups))]
    (install-support target plan (map first support) (map second support))))


(defn- replay-secret-handlers
  [ctx plan trusted]
  (inline-secret/replay-handlers ctx plan
                                 {:add-frame add-frame :install install-support
                                  :resolve-plan (partial installed-context ctx (:source ctx))
                                  :ordered? (fn [actual id]
                                              (= :ordered (checked-inputs actual (:graph ctx) (:target actual) trusted id)))}))


(defn- inherited-lexical-path
  "When a parent shares a writer, its projection occupies the old path.
   A child must bind inside the physical reference, before the projection."
  [{:keys [stock target] :as ctx} parent scope stamp]
  (let [changed (remove #(migration/same-edn? (payload (get-in stock [:by-id %]))
                                              (payload (get-in target [:by-id %]))) scope)
        [id & others] changed
        {prefix :scope-path path :target-path :as expected} (get-in stock [:by-id id])
        writer (get-in target [:by-id id])]
    (when (and writer (seq prefix) (empty? others) (= parent (:fn-id expected))
               (= "ref" (:expression-kind expected)) (= (conj prefix id) (take (inc (count prefix)) scope))
               (migration/same-edn? (payload writer)
                                    (payload (assoc expected :scope-path [] :target-path [(migration/derived-id :lexical-field id)]))))
      (let [relay-id (migration/derived-id :lexical-read id prefix path)
            relay (get-in target [:by-id relay-id])
            stable? (fn [edge]
                      (when-let [event (label-step ctx edge)]
                        (and (= (class (:created-at event)) (class (:created-at stamp)))
                             (not (pos? (compare (:created-at event) (:created-at stamp)))))))]
        (when (and (root-projections? [relay]) (not (:public-root relay))
                   (= [parent prefix path (:target-path writer)]
                      (mapv relay [:fn-id :scope-path :target-path :projection-path]))
                   (every? stable? (conj scope relay-id)))
          (subvec scope (count prefix)))))))


(defn- inherited-literal
  [{:keys [target root graph projected original installed origins] :as ctx} trusted id]
  (let [{owner :fn-id [field] :target-path :as writer} (get-in target [:by-id id])
        [parent & extra] (get-in target [:fns owner :parent-ids])
        stamp (revisions/single-root-event root (projected id))]
    (when (and stamp parent (empty? extra) (= ["value" [] [field]] (mapv writer [:expression-kind :scope-path :target-path]))
               (installed parent) (migration/same-edn? (installed parent) (original parent)))
      (when-let [{:keys [members routes edits defaults slots] :as frame} (candidate ctx owner)]
        (let [[reader] routes]
          (when (and (= 1 (count members) (count routes)) (= field (:slot-id (first members)))
                     (not-any? seq [edits defaults slots]) (not-any? frame [:constraint :retirement :request])
                     (root-projections? routes) (= [field] (:projection-path reader)))
            (when-let [path (inherited-lexical-path ctx parent (:scope-path reader) stamp)]
              (let [adjusted (assoc-in frame [:routes 0 :scope-path] path)]
                (when (and (not (origins [[owner path] (:target-path reader)]))
                           (= :ordered (checked-inputs ctx graph (add-frame target adjusted) trusted owner)))
                  adjusted)))))))))


(defn- replay-inherited-literals
  [{:keys [target] :as ctx} plan trusted]
  (let [proved (keep (fn [{:keys [id code] :as issue}]
                       (when (= :cross-reference-input code)
                         (when-let [frame (inherited-literal ctx trusted id)]
                           [frame issue]))) (:exceptions plan))]
    (install-support target plan (map first proved) (map second proved))))


(defn- mounted-labels
  [{:keys [graph target] :as ctx} trusted {writer :source stamp :activation :as proposal}]
  (let [{caller :fn-id owner :ref-fn-id} writer
        frame {:owner owner :input (get-in target [:fns owner :input-type-fn-id])
               :events [stamp] :routes []}]
    (when (= [[(:id writer) caller]] (mapv #(subvec % 0 2) (callback-map/entries proposal)))
      (let [named (restore-input-names (assoc ctx ::mounted-site true) graph target trusted owner frame)
            support (:frame named)]
        (when (and (= :ordered (:match named))
                   (every? #(not (pos? (compare (:created-at %) (:created-at stamp)))) (vals (:steps support))))
          (:routes support))))))


(defn- request-default-row
  [{:keys [target origins] :as ctx} {:keys [source scope prefix]} reads fields pins selectors-cover? direct-relay]
  (let [{caller :fn-id owner :ref-fn-id writer :id} source
        {:keys [scope-path target-path projection-path]} direct-relay
        path (into (conj scope writer) scope-path)
        address [[caller path] target-path]
        field (fields address)
        initial (filter #(= :request (:name (key %))) (:observations prefix))
        stable? (and prefix (empty? pins) (= [direct-relay] (:direct-relays prefix))
                     (= (set initial) (set reads)) (= "projection" (:expression-kind direct-relay))
                     (= owner (:fn-id direct-relay)) (:public-root direct-relay)
                     (some #(and (= projection-path [(:slot-id (key %))])
                                 (let [path (into [writer] (:projection-scope-path direct-relay))
                                       [uses] (scoped/replay-address @(:list-paths ctx) [(:uses (key %)) []])]
                                   (= path (take (count path) uses)))) reads))
        exported? (and (:public-root direct-relay) (= "request" (:public-name direct-relay))
                       (nil? (:expression-kind direct-relay)) (= 1 (count scope-path))
                       (= owner (:fn-id direct-relay))
                       (every? #(= [writer (first scope-path)] (take 2 (:uses (key %)))) reads))
        pinned (pins [(if exported? (conj scope writer) path) target-path])
        id (if (or stable? selectors-cover?) (migration/derived-id :archived-request caller path target-path) (:id pinned))]
    (when (and (= owner (:fn-id direct-relay))
               (or exported?
                   (and (= "projection" (:expression-kind direct-relay))
                        (some #(= projection-path [(:slot-id (key %))]) reads)))
               (:whole-bindable? field) (false? (:required-now? field))
               (= [:request :any address] (mapv field [:name :type :address]))
               (not (origins address)) (uuid? id)
               (not (get-in ctx [:projected id])) (not (get-in target [:by-id id]))
               (or stable? selectors-cover?
                   (= [caller (if exported? (conj scope writer) path) target-path "value" true nil]
                      (mapv pinned [:fn-id :scope-path :target-path :expression-kind :value-present :value]))))
      {:id id :fn-id caller :scope-path path :target-path target-path
       :expression-kind "value" :value-present true :value nil})))


(defn- mounted-request-default
  "Close the optional request inputs left by direct calls only when the
   factory supplies none of them and every address has its own proof."
  [{:keys [target stock installed original] :as ctx} trusted
   {:keys [source direct-relays activation observations prefix] :as proposal}]
  (let [{caller :fn-id owner :ref-fn-id} source
        reads (filter #(= :request (:name (key %))) observations)
        unused (remove (comp (:by-id target) :id) (get-in stock [:bindings caller]))
        pinned (into {} (map (juxt (juxt :scope-path :target-path) identity)) unused)
        selectors-cover? (and (empty? unused) prefix (seq reads) (next direct-relays)
                              (= direct-relays (:direct-relays prefix))
                              (= (set reads) (set (filter #(= :request (:name (key %))) (:observations prefix))))
                              (every? (fn [version]
                                        (every? (partial callback-maps/covered-request? @(:list-paths ctx) version reads)
                                                direct-relays))
                                      [prefix proposal]))
        analysis (checked-analysis target trusted caller)
        inputs (filter #(= :input-field (:kind %)) (vals (get-in analysis [:public-input :routes])))
        fields (into {} (map (juxt :address identity)) inputs)]
    (when (and (seq direct-relays) (seq reads) (every? #(= [:absent] (mapv :kind (val %))) reads)
               (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) [caller owner])
               (= {:names [] :accepted #{}} (surface/surface-names caller (:graph ctx)))
               (= (count fields) (count inputs) (count direct-relays))
               (= (count pinned) (count unused))
               (or selectors-cover? (= (count pinned) (count fields)) (and prefix (empty? pinned) (= 1 (count fields)))))
      (let [rows (mapv (partial request-default-row ctx proposal reads fields pinned selectors-cover?) direct-relays)
            ids (set (map :id rows))]
        (when (and (every? some? rows) (= (count ids) (count rows))
                   (= (count fields) (count (set (map (juxt :scope-path :target-path) rows)))))
          {:owner caller :adapter-stamps (zipmap ids (repeat (:activation prefix activation)))
           :routes rows})))))


(defn- switched-operand
  "Recover the path through a list whose operand became a reference or changed callees.
   Keep the final reader stamp separate from single-event list proofs."
  [{:keys [histories root target installed original projected]} [id events]]
  (when (next events)
    (let [{edge :binding-id :keys [position]} (first events)
          binding (revisions/single-root-event root (get-in histories [:binding edge]))
          owner (:fn-id binding)
          frame (installed owner)
          item (some #(when (= id (:id %)) %) (nth frame 4 nil))
          builder (get-in target [:by-id edge :ref-fn-id])
          {:keys [fn-id target-path ref-fn-id scope-path]} (get-in target [:by-id id])]
      (when (and (:list-append binding) (nat-int? position) item (uuid? ref-fn-id) (uuid? builder) (= fn-id builder)
                 (= [] scope-path) (= 1 (count target-path)) (uuid? (first target-path))
                 (= [edge position ref-fn-id] (mapv item [:binding-id :position :ref-fn-id]))
                 (migration/same-edn? frame (original owner))
                 (every? #(and (revisions/historical-event root [%])
                               (= [edge id position] (mapv % [:binding-id :item-id :position]))
                               (not-any? % [:literal :org-id])
                               (if (nil? (:ref-fn-id %))
                                 (some? (:value %))
                                 (and (uuid? (:ref-fn-id %)) (nil? (:value %))))) events)
                 (apply = (map (comp class :created-at) events))
                 (= (count events) (count (set (map :created-at events))) (count (set (map :id events))))
                 (migration/same-edn? (sort-by :id (map (partial projected-item-version builder target-path) events))
                                      (sort-by :id (projected id))))
        (let [latest (last (sort-by :created-at events))]
          (when (= ref-fn-id (:ref-fn-id latest))
            [id {:path [edge id] :reader-event latest}]))))))


(defn- with-reader-history
  "Include changed callees only for readers that verify historical paths.
   Keep the single-event index intact for other migration stages."
  [{:keys [histories list-paths] :as ctx}]
  (assoc ctx :list-paths
         (delay (merge @list-paths (into {} (keep (partial switched-operand ctx)) (:item histories))))))


(defn- replay-writers
  "Prove the writer before deriving new public inputs. A replaced list
   operand may still carry reads of that writer in its current revision."
  [ctx plan trusted]
  (let [ctx (with-reader-history ctx)
        issues (filter #(= :cross-reference-input (:code %)) (:exceptions plan))
        groups (group-by #(get-in ctx [:target :by-id (:id %) :fn-id]) issues)]
    (second (reduce (fn [[current result :as state] [owner pending]]
                      (or (writer-family current result trusted owner pending) state))
                    [ctx plan] (sort-by key groups)))))


(defn- usage-reports
  "Restore request arguments on usage readers before forwarding them
   through their callers. Check the physical input after each layer."
  [{:keys [source graph installed original] :as ctx} trusted plan stamp owners]
  (loop [current plan pending owners]
    (if-let [{:keys [target] :as actual} (and (seq pending) (installed-context ctx source current))]
      (let [issues (filter #(and (= :rename-projection-required (:code %))
                                 (pending (:id %))) (:exceptions current))
            support (keep (fn [{:keys [id]}]
                            (when (and (installed id) (migration/same-edn? (installed id) (original id)))
                              (request-readers/installed-relay actual id stamp))) issues)
            lifted (set (map :owner support))]
        (if (seq lifted)
          (let [result (install-support target current support (filter (comp lifted :id) issues))
                trial (installed-context ctx source result)
                callers (into #{} (keep (fn [{:keys [id code]}]
                                          (when (and (= :rename-projection-required code)
                                                     (some (comp lifted :ref-fn-id) (get-in target [:bindings id])))
                                            id))) (:exceptions result))]
            (if (and trial (every? #(= :ordered (checked-inputs trial graph (:target trial) trusted %)) lifted))
              (recur result callers)
              current))
          current))
      current)))


(defn- replay-usage
  [ctx plan trusted]
  (usage-rollups/installed-usage ctx plan trusted (partial usage-reports ctx trusted)))


(defn- numbered-reader
  "A newly installed list item can make its containing function callable.
   Date the read at the item, retaining the original list owner for the
   earlier invalid-parameter check. Never change the stored event."
  [{:keys [histories root target installed original projected]} id {:keys [revision path] :as evidence}]
  (or (when (pos-int? revision)
        (let [event (revisions/single-root-event root (get-in histories [:item id]))
              edge (:binding-id event)
              binding (revisions/single-root-event root (get-in histories [:binding edge]))
              owner (:fn-id binding)
              builder (get-in target [:by-id edge :ref-fn-id])
              {:keys [fn-id target-path ref-fn-id scope-path]} (get-in target [:by-id id])
              batch (juxt :change-id :change-revision)]
          (when (and (= id (:item-id event)) (= [edge id] path) (= revision (:change-revision event))
                     (:list-append binding) (= (batch binding) (batch event))
                     (= (class (:created-at binding)) (class (:created-at event)))
                     (not (pos? (compare (:created-at binding) (:created-at event))))
                     (uuid? owner) (installed owner) (migration/same-edn? (installed owner) (original owner))
                     (uuid? builder) (= fn-id builder) (= [] scope-path)
                     (= 1 (count target-path)) (uuid? (first target-path))
                     (uuid? ref-fn-id) (= ref-fn-id (:ref-fn-id event))
                     (not-any? event [:value :literal :org-id])
                     (migration/same-edn? (projected-item-version builder target-path event)
                                          (revisions/single-root-event root (projected id))))
            (assoc evidence :reader-event (assoc event :fn-id owner)))))
      evidence))


(defn- replay-inherited-targets
  [{:keys [target stock source] :as ctx} plan trusted]
  (let [renames (set (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan)))
        claims (keep (fn [{:keys [id code]}]
                       (let [owner (get-in target [:by-id id :fn-id])]
                         (when (and (= :cross-reference-input code) (renames owner))
                           (when-let [{:keys [projection] :as claim}
                                      (reference-owners/installed-target ctx owner id (partial isolated-form-closure ctx))]
                             (let [trial (add-frame target {:owner owner :input (get-in target [:fns owner :input-type-fn-id])
                                                            :routes [projection]})]
                               (when (migration/same-edn? (contract stock owner) (contract trial owner))
                                 claim))))))
                     (:exceptions plan))]
    (or (when (seq claims)
          (reference-owners/install-targets ctx plan claims (partial installed-context ctx source) trusted))
        plan)))


(defn- replay-usage-rows
  [{:keys [target graph source] :as ctx} plan trusted]
  (let [owner usage-rows/owner
        pending (filterv #(and (= :cross-reference-input (:code %))
                               (= owner (get-in target [:by-id (:id %) :fn-id]))) (:exceptions plan))]
    (or (when (and (= 2 (count pending))
                   (= #{"names" "reasons"}
                      (set (map #(get-in target [:fields (first (get-in target [:by-id (:id %) :target-path])) :name]) pending))))
          (when-let [frames (usage-rows/frames ctx (candidate ctx owner) (isolated-form-closure ctx owner))]
            (let [trial (install-support target plan frames pending)]
              (when-let [updated (installed-context ctx source trial)]
                (when (= :ordered (checked-inputs updated graph (:target updated) trusted owner))
                  trial)))))
        plan)))


(defn- install-ordered-pairs
  [{:keys [target graph source] :as ctx} plan trusted pairs]
  (or (when (seq pairs)
        (let [trial (install-support target plan (map second pairs) (map first pairs))]
          (when-let [updated (installed-context ctx source trial)]
            (when (every? #(= :ordered (checked-inputs updated graph (:target updated) trusted (:owner (second %)))) pairs)
              trial))))
      plan))


(defn- replay-usage-lookup
  [owner ctx plan trusted]
  (let [pending (filter #(and (= :rename-projection-required (:code %)) (= owner (:id %))) (:exceptions plan))]
    (or (when (= 1 (count pending))
          (when-let [frame (let [closure (isolated-form-closure ctx owner)]
                             (if (= usage-rows/lookup owner)
                               (usage-rows/lookup-frame ctx closure)
                               (usage-rows/deletion-frame ctx (candidate ctx owner) closure)))]
            (install-ordered-pairs ctx plan trusted [[(first pending) frame]])))
        plan)))


(defn- replay-form-dispatch
  [{:keys [graph source target] :as ctx} plan trusted]
  (let [groups (group-by #(get-in target [:by-id (:id %) :fn-id])
                         (filter #(= :cross-reference-input (:code %)) (:exceptions plan)))
        body (groups dispatch/attempt)
        caller (groups dispatch/handler)]
    (or (when (and (= 2 (count body)) (= 2 (count caller)) (isolated-form-closure ctx dispatch/attempt))
          (when-let [dispatcher (dispatch/selector-frame ctx body)]
            (when-let [handler (dispatch/handler-frame ctx caller dispatcher)]
              (let [trial (install-support target plan [dispatcher handler] (concat body caller))]
                (when-let [current (installed-context ctx source trial)]
                  (when (every? #(= :ordered (checked-inputs current graph (:target current) trusted %))
                                [dispatch/dispatcher dispatch/attempt dispatch/handler])
                    trial))))))
        plan)))


(defn- published-order
  "A later writer installation can change public order. Only permute
   copies of the owner's own fields, keeping their original versions."
  [{:keys [root memberships] :as ctx} owner local approved stamp]
  (let [positions (into {} (map (juxt :id :position)) approved)
        moved (filter #(not= (:position %) (positions (:id %))) local)
        versions (fn [{:keys [id] :as member}]
                   (when-let [before (copied-port-event ctx owner member)]
                     (let [after (member-version stamp (assoc before :id id :position (positions id)))]
                       (when (= owner (:fn-id (memberships id)))
                         (revisions/installed-position root [before after])))))]
    (when (and (seq moved) (= (count approved) (count positions))
               (= (count moved) (count (set (map :position moved))))
               (= (set (map :position moved)) (set (map (comp positions :id) moved))))
      (let [events (mapv versions (ordered moved))]
        (when (every? some? events) events)))))


(defn- update-aliases?
  "Every declared input must feed its own source under the atomic writer."
  [fields rows writer]
  (let [aliases (set (map :id fields))
        links (filter #(aliases (first (:projection-path %))) rows)
        expected (map (juxt :id :source-slot-id) fields)]
    (and (= 5 (count fields) (count aliases) (count links) (count (set (map :source-slot-id fields))))
         (every? #(and (uuid? (:source-slot-id %)) (true? (:required %))) fields)
         (every? #(and (= writer (first (:scope-path %))) (= "projection" (:expression-kind %))
                       (= [] (:projection-scope-path %))) links)
         (= (set (map (partial mapv vector) expected))
            (set (map (juxt :projection-path :target-path) links))))))


(defn- update-alias-plan
  [{:keys [installed original target stock]} plan owner writer]
  (let [issue {:code :rename-projection-required :entity :fn :id owner}
        definition (installed owner)]
    (if (and definition (migration/same-edn? definition (original owner))
             (migration/same-edn? (contract stock owner) (contract target owner))
             (update-aliases? (nth definition 2) (get-in target [:bindings owner]) writer))
      (update plan :exceptions #(filterv (partial not= issue) %))
      plan)))


(defn- replay-update-writers
  [{:keys [target stock graph source projected root] :as ctx} plan trusted]
  (let [owner (ids/fn-id "web.crud" :try-apply-update)
        input (get-in target [:fns owner :input-type-fn-id])
        local (get-in target [:members input])
        approved (get-in stock [:members input])
        positions (into {} (map (juxt :id :position)) local)
        prior (mapv #(cond-> % (positions (:id %)) (assoc :position (positions (:id %)))) approved)
        issues (filter #(and (= :cross-reference-input (:code %))
                             (= owner (get-in target [:by-id (:id %) :fn-id]))) (:exceptions plan))
        writers (mapv #(revisions/single-root-event root (projected (:id %))) issues)
        stamp (first (sort-by :id writers))
        batch (juxt :change-id :change-revision :created-at :author-id :author-label)]
    (or (when (and (= 2 (count writers)) (every? some? writers) (:change-id stamp)
                   (apply = (map batch writers)) (= #{"value" "ref"} (set (map :expression-kind writers))))
          (when-let [events (published-order ctx owner local approved stamp)]
            (when-let [frame (candidate (assoc-in ctx [:stock :members input] prior) owner)]
              (when (and (= (set (map :id issues)) (set (keys (:edits frame))))
                         (= 2 (count (:members frame)) (count (:births frame)))
                         (every? #(= (batch stamp) (batch %)) (vals (:births frame))))
                (let [result (update-in (install-support target plan [frame] issues)
                                        [:additions :fn-slot-version] into events)]
                  (when-let [actual (installed-context ctx source result)]
                    (let [current (:target actual)]
                      (when (and (same-nested-call? stock current owner)
                                 (= :ordered (checked-inputs actual graph current trusted owner)))
                        (update-alias-plan actual result owner (:input-binding-id (first (filter :ref-fn-id writers))))))))))))
        plan)))


(defn- parsed-write-types
  [{:keys [stock] :as ctx} rows]
  (let [tag (fn [row]
              (let [id (:id row)
                    pinned (get-in stock [:by-id id])
                    event (forms/reader-version ctx id)
                    edit (select-keys pinned [:type-override-fn-id])]
                (when (and event (nil? (:type-override-fn-id row)) (declared-type? ctx pinned)
                           (migration/same-edn? (merge (payload row) edit) (payload pinned)))
                  [(:id event) edit])))
        entries (mapv tag rows)]
    (when (and (seq entries) (every? some? entries))
      (into {} entries))))


(defn- replay-update-result
  "The UUID reader replaced an older reference. Annotate only the
   current versions and date each parsed projection by its own path."
  [{:keys [target stock graph source installed original timeline projected origins member-events] :as ctx} plan trusted]
  (let [owner (ids/fn-id "web.crud" :_update-apply-result)
        pending (filter #(and (= owner (:id %)) (= :rename-projection-required (:code %))) (:exceptions plan))
        input (get-in target [:fns owner :input-type-fn-id])
        prior (set (map :id (get-in target [:members input])))
        [member & more] (remove (comp prior :id) (get-in stock [:members input]))
        field (:slot-id member)
        rows (get-in target [:bindings owner])]
    (or (when (and (= 1 (count pending)) member (empty? more) (member? member)
                   (= "parsed" (get-in target [:fields field :name])) (not (member-events (:id member)))
                   (installed owner) (migration/same-edn? (installed owner) (original owner))
                   ((:reader-isolated? @timeline) owner) (= 5 (count rows))
                   (same-nested-call? stock target (ids/fn-id "web.crud" :try-apply-update)))
          (when-let [frame (forms/direct-readers ctx owner :parsed field (count rows))]
            (when-let [edits (parsed-write-types ctx rows)]
              (when (every? #(and (route? %) (not (projected (:id %)))
                                  (not (origins [[owner (:scope-path %)] (:target-path %)]))) (:routes frame))
                (let [events (sort-by (juxt :created-at :id) (vals (:adapter-stamps frame)))
                      support (assoc frame :members [member] :events events)
                      result (update-in (install-support target plan [support] pending)
                                        [:additions :input-binding-version] #(mapv (partial project edits :id) %))]
                  (when-let [actual (installed-context ctx source result)]
                    (let [current (:target actual)]
                      (when (and (same-nested-call? stock current owner)
                                 (= :ordered (checked-inputs actual graph current trusted owner)))
                        result))))))))
        plan)))


(defn- write-annotation
  [{:keys [target] :as ctx} owner]
  (let [[row & more] (filter #(= (ids/fn-id "web.crud" :_apply-entity-type-str) (:ref-fn-id %))
                             (get-in target [:bindings owner]))]
    (when (and row (empty? more))
      (reference-type ctx row (assoc row :type-override-fn-id (ids/primitive-fn-id :text))))))


(defn- write-support
  [ctx trusted family issue]
  (reduce (fn [[{:keys [target stock] :as current} frames] owner]
            (let [action? (some #{owner} (take 2 family))
                  annotation (when action? (write-annotation current owner))
                  top? (= owner (peek family))
                  input (get-in target [:fns owner :input-type-fn-id])
                  result (when top? (filter #(= "result" (get-in stock [:fields (:slot-id %) :name]))
                                            (get-in stock [:members input])))
                  base {:owner owner :input input :edits (when annotation (into {} [annotation])) :members result}
                  trial (add-frame target base)
                  analysis (checked-analysis trial trusted owner)]
              (if-let [frame (when (and (or (not action?) annotation) (or (not top?) (= 1 (count result))))
                               (dispatch/write-frame current owner analysis (when top? issue)))]
                (let [frame (assoc frame :edits (:edits base))
                      advance (fn [c m]
                                (assoc-in c [:member-events (:id m)]
                                          [(member-version (get-in frame [:births (:slot-id m)]) m)]))]
                  [(reduce advance (update current :target add-frame frame) (:members frame)) (conj frames frame)])
                (reduced nil))))
          [ctx []] family))


(defn- replay-write-family
  [operation {:keys [target graph source] :as ctx} plan trusted]
  (let [family (dispatch/write-family operation)
        [issue & others] (filter #(and (= :cross-reference-input (:code %))
                                       (= (peek family) (get-in target [:by-id (:id %) :fn-id]))) (:exceptions plan))]
    (or (when (and issue (empty? others))
          (when-let [[_ support] (write-support ctx trusted family issue)]
            (let [result (install-support target plan support [issue])]
              (when-let [actual (installed-context ctx source result)]
                (when (every? #(= :ordered (checked-inputs actual graph (:target actual) trusted %)) family)
                  result)))))
        plan)))


(defn- command-analysis
  [actual trusted id]
  (let [frozen (view/collect-frozen id (:target actual))]
    (when-let [parts (scopes/command-partitions frozen id)]
      (:analysis (compile/compile-stored (assoc frozen ::scopes/partitions parts) id trusted)))))


(defn- replay-inheritance-command
  [{:keys [source target] :as ctx} plan trusted]
  (let [id inheritance-command/command-parser
        issue {:code :rename-projection-required :entity :fn :id id}]
    (or (when (some #{issue} (:exceptions plan))
          (when-let [frame (inheritance-command/command-frame ctx)]
            (let [trial (install-support target plan [frame] [issue])]
              (when-let [actual (installed-context ctx source trial)]
                (when (inheritance-command/command-input? actual (command-analysis actual trusted id))
                  trial)))))
        plan)))


(defn- replay-command-requests
  [{:keys [source target] :as ctx} plan trusted]
  (let [pending (set (:exceptions plan))
        issue (fn [id] {:code :rename-projection-required :entity :fn :id id})]
    (if (pending (issue inheritance-command/command-parser))
      plan
      (reduce (fn [current {:keys [owner] :as frame}]
                (if-let [problem (pending (issue owner))]
                  (let [trial (install-support target current [frame] [problem])
                        actual (installed-context ctx source trial)]
                    (if (and actual (inheritance-command/request-input? actual owner (command-analysis actual trusted owner)))
                      trial current))
                  current))
              plan (inheritance-command/command-requests ctx (partial isolated-form-closure ctx))))))


(defn- replay-inheritance-presentation
  [ctx plan trusted]
  (inheritance-presentation/replay-installed
    ctx plan {:closure (partial isolated-form-closure ctx) :add-frame add-frame :install install-support
              :resolve-plan (partial installed-context ctx (:source ctx))
              :analyze #(checked-analysis %1 trusted %2)}))


(defn- replay-inheritance-operations
  [{:keys [target source] :as ctx} plan trusted]
  (let [issues (into {} (keep #(when (= :rename-projection-required (:code %)) [(:id %) %])) (:exceptions plan))]
    (reduce (fn [current {:keys [owner] :as frame}]
              (let [trial (install-support target current [frame] [(issues owner)])
                    actual (installed-context ctx source trial)]
                (if (and actual (inheritance-command/operation-input? actual owner (command-analysis actual trusted owner)))
                  trial current)))
            plan (inheritance-command/operation-frames ctx issues))))


(defn- replay-inheritance-intent
  [ctx plan trusted]
  (inheritance-intent/replay ctx plan trusted install-support (partial installed-context ctx (:source ctx))))


(defn- replay-inheritance-parsers
  [ctx plan trusted]
  (inheritance-command/replay-installed
    ctx plan {:resolve-plan (partial installed-context ctx (:source ctx))
              :analyze #(checked-analysis %1 trusted %2)
              :isolated? (partial isolated-form-closure ctx)}))


(defn- replay-action-handlers
  [ctx plan trusted]
  (let [pairs (for [issue (:exceptions plan)
                    :when (and (= :rename-projection-required (:code issue)) (dispatch/action-handlers (:id issue)))
                    :let [frame (dispatch/action-frame ctx (:id issue))]
                    :when frame]
                [issue frame])]
    (install-ordered-pairs ctx plan trusted pairs)))


(defn- replay-entity-processes
  [{:keys [target source graph] :as ctx} plan trusted]
  (let [groups (group-by #(get-in target [:by-id (:id %) :fn-id])
                         (filter #(= :cross-reference-input (:code %)) (:exceptions plan)))
        pending (select-keys groups dispatch/processes)
        frames (keep #(dispatch/process-frame ctx % (pending %)) (sort (keys pending)))]
    (or (when (seq frames)
          (let [result (install-support target plan frames (mapcat (comp pending :owner) frames))]
            (when-let [actual (installed-context ctx source result)]
              (when (every? #(= :ordered (checked-inputs actual graph (:target actual) trusted (:owner %))) frames)
                result))))
        plan)))


(defn- replay-form-validations
  [{:keys [target] :as ctx} plan trusted]
  (let [groups (group-by #(get-in target [:by-id (:id %) :fn-id])
                         (filter #(= :cross-reference-input (:code %)) (:exceptions plan)))
        pairs (for [owner dispatch/validations
                    :let [[issue & more] (groups owner)]
                    :when (and issue (empty? more))
                    :let [frame (dispatch/validation-frame ctx owner issue)]
                    :when frame]
                [issue frame])]
    (install-ordered-pairs ctx plan trusted pairs)))


(defn- replay-form-parser
  [{:keys [graph source target installed original] :as ctx} plan trusted]
  (let [owner (ids/fn-id "web.crud" :parse-fn-from-form)
        family (conj (set (get-in graph [:children-by-fn owner])) owner)
        pending (filter #(and (= :rename-projection-required (:code %)) (family (:id %))) (:exceptions plan))]
    (or (when (and (= family (set (map :id pending)))
                   (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) family))
          (when-let [frames (forms/parser-support ctx owner (isolated-form-closure ctx owner))]
            (let [trial (install-support target plan frames pending)]
              (when-let [current (installed-context ctx source trial)]
                (when (every? #(= :ordered (checked-inputs current graph (:target current) trusted %))
                              (conj family (:owner (first frames))))
                  trial)))))
        plan)))


(defn- replay-inherited-requests
  [{:keys [target] :as ctx} plan trusted]
  (let [used (request-readers/occupied target)
        pairs (keep (fn [{:keys [id code] :as issue}]
                      (when (= :rename-projection-required code)
                        (when-let [frame (request-readers/inherited-relay ctx id used (partial isolated-form-closure ctx))]
                          [issue frame]))) (:exceptions plan))]
    (install-ordered-pairs ctx plan trusted pairs)))


(defn- replay-resolver-requests
  [{:keys [target graph source] :as ctx} plan trusted]
  (let [groups (group-by #(get-in target [:by-id (:id %) :fn-id])
                         (filter #(= :cross-reference-input (:code %)) (:exceptions plan)))
        claims (keep (fn [[owner [issue & others]]]
                       (when (and owner (empty? others))
                         (when-let [frames (request-readers/resolver-transfer ctx owner (:id issue) (partial isolated-form-closure ctx))]
                           [issue frames]))) (sort-by key groups))]
    (or (when (seq claims)
          (let [frames (mapcat second claims)
                trial (install-support target plan frames (map first claims))]
            (when-let [updated (installed-context ctx source trial)]
              (when (every? #(= :ordered (checked-inputs updated graph (:target updated) trusted (:owner %))) frames)
                trial))))
        plan)))


(defn- replay-constant-readers
  [{:keys [target graph installed original] :as ctx} plan trusted]
  (let [isolated (fn [owner]
                   (when-let [closure (isolated-form-closure ctx owner)]
                     (when (every? #(or (= owner %) (not (get-in graph [:fn-map %]))
                                        (and (installed %) (migration/same-edn? (installed %) (original %)))) closure)
                       closure)))
        groups (group-by #(get-in target [:by-id (:id %) :fn-id])
                         (filter #(= :cross-reference-input (:code %)) (:exceptions plan)))
        pairs (keep (fn [[_ [issue & more]]]
                      (when (empty? more)
                        (when-let [frame (constant-readers/candidate ctx (:id issue) isolated (partial label-step ctx))]
                          [issue frame])))
                    (sort-by key groups))]
    (install-ordered-pairs ctx plan trusted pairs)))


(defn- declared-alias-frame
  [{:keys [target stock installed original] :as ctx} owner]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        published (get-in stock [:bindings owner])
        routes (remove (comp (:by-id target) :id) published)]
    (when (and input (root-projections? routes)
               (installed owner) (migration/same-edn? (installed owner) (original owner))
               (same-rows? published (get-in target [:bindings owner])))
      (let [steps (route-steps ctx routes [] false false)]
        (when (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))
                            (pos-int? (:change-revision %))) (vals steps))
          (when-let [closure (isolated-form-closure ctx owner)]
            (when (every? #(or (not (get-in ctx [:graph :fn-map %]))
                               (and (installed %) (migration/same-edn? (installed %) (original %)))) closure)
              (when-let [frame (declared/frame ctx owner routes steps (revisions/closure-cuts ctx closure))]
                (when (migration/same-edn? (contract stock owner) (contract (add-frame target frame) owner))
                  frame)))))))))


(defn- replay-declared-aliases
  [ctx plan trusted]
  (let [pairs (keep (fn [{:keys [id code] :as issue}]
                      (when (= :rename-projection-required code)
                        (when-let [frame (declared-alias-frame ctx id)] [issue frame])))
                    (:exceptions plan))]
    (install-ordered-pairs ctx plan trusted pairs)))


(defn- replay-collection-history
  [{:keys [target source graph] :as ctx} plan trusted]
  (let [groups (group-by #(get-in target [:by-id (:id %) :fn-id])
                         (filter #(= :cross-reference-input (:code %)) (:exceptions plan)))
        frames (keep (fn [[owner issues]] (collections/candidate ctx owner issues (partial matched-closure target)))
                     (sort-by key groups))]
    (or (when (seq frames)
          (let [base (install-support target plan frames (mapcat :issues frames))
                trial (reduce collections/append-rows base frames)]
            (when-let [updated (installed-context ctx source trial)]
              (when (every? (fn [{:keys [owner uses]}]
                              (when-let [analysis (checked-analysis (:target updated) trusted owner)]
                                (public/historical-collection-readers? graph analysis owner uses)))
                            frames)
                trial))))
        plan)))


(defn- replay-filtered-collections
  [{:keys [target source list-paths] :as ctx} plan trusted]
  (let [analyze #(checked-analysis (add-frame target %) trusted (:owner %))
        candidates (keep (fn [{:keys [id code] :as issue}]
                           (when (and (= :cross-reference-input code) (get-in target [:by-id id :ref-fn-id]))
                             (when-let [frame (filtered/candidate ctx id (partial isolated-form-closure ctx)
                                                                  analyze (partial label-step ctx))]
                               [issue frame])))
                         (:exceptions plan))]
    (or (when (seq candidates)
          (let [frames (map second candidates)
                trial (install-support target plan frames (map first candidates))]
            (when-let [updated (installed-context ctx source trial)]
              (when (every? (fn [{:keys [owner uses]}]
                              (when-let [analysis (checked-analysis (:target updated) trusted owner)]
                                (public/collection-readers? analysis @list-paths owner uses)))
                            frames)
                trial))))
        plan)))


(defn- replay-equality-captures
  [{:keys [target graph source] :as ctx} plan trusted]
  (let [matches (keep (fn [{:keys [code id] :as issue}]
                        (when (and (= :cross-reference-input code) (nil? (get-in target [:by-id id :expression-kind])))
                          (when-let [frame (equality/candidate ctx id (partial isolated-form-closure ctx) (partial label-step ctx))]
                            [issue frame])))
                      (:exceptions plan))]
    (or (when (seq matches)
          (let [frames (map second matches)
                trial (install-support target plan frames (map first matches))]
            (when-let [updated (installed-context ctx source trial)]
              (when (every? #(= :captured (checked-inputs updated graph (:target updated) trusted (:owner %))) frames)
                trial))))
        plan)))


(defn- replay-index-rows
  [{:keys [target graph source] :as ctx} plan trusted]
  (let [matches (graph-index/candidates ctx (:exceptions plan) (partial isolated-form-closure ctx))]
    (or (when (seq matches)
          (let [frames (mapcat second matches)
                trial (install-support target plan frames (map first matches))]
            (when-let [updated (installed-context ctx source trial)]
              (when (every? #(= :ordered (checked-inputs updated graph (:target updated) trusted (:owner %))) frames)
                trial))))
        plan)))


(defn- replay-search
  [{:keys [graph source installed original] :as ctx} plan trusted]
  (let [owner (ids/fn-id "web.crud" :graph-search)
        heirs (get-in graph [:children-by-fn owner])
        roots (conj (set heirs) owner)
        pending (filter #(and (= :rename-projection-required (:code %)) (roots (:id %))) (:exceptions plan))]
    (or
      (when (and (seq heirs) (= roots (set (map :id pending)))
                 (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) roots))
        (let [closures (mapv (partial isolated-form-closure ctx) roots)]
          (when (every? seq closures)
            (when-let [{trial :plan :keys [stamp options]}
                       (positional-callbacks/installed-search ctx plan trusted owner heirs (into #{} cat closures))]
              (when-let [{:keys [target] :as current} (installed-context ctx source trial)]
                (let [frames (mapv (fn [id]
                                     (let [frame {:owner id :input (get-in target [:fns id :input-type-fn-id])
                                                  :events [stamp] :routes []}
                                           named (restore-input-names current graph target trusted id frame)]
                                       (when (= :ordered (:match named)) (:frame named))))
                                   (sort heirs))]
                  (when (every? some? frames)
                    (let [result (install-support target trial frames pending)
                          actual (:target (installed-context ctx source result))]
                      (when (and actual (positional-callbacks/installed-search-inputs?
                                          actual graph owner roots options (partial checked-analysis actual trusted)))
                        result)))))))))
      plan)))


(defn- unary-request-frame
  [{:keys [graph target stock installed original list-paths projected member-events input-events root] :as ctx} trusted owner]
  (when (and (installed owner) (migration/same-edn? (installed owner) (original owner))
             (same-nested-call? stock target owner))
    (when-let [{:keys [routes members slots] :as frame}
               (public/unary-request target graph @list-paths owner (checked-analysis target trusted owner))]
      (let [steps (route-steps (assoc ctx :current-projections? true) routes [] true false)
            type-id (:type-fn-id (first (vals slots)))
            birth (revisions/single-root-event root (input-events type-id))
            occupied (set (map (juxt :scope-path :target-path) (get-in target [:bindings owner])))]
        (when (and birth (not (member-events (:id (first members))))
                   (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) (vals steps))
                   (apply = (map (comp class :created-at) (cons birth (vals steps))))
                   (not-any? #(or (projected (:id %)) (get-in target [:by-id (:id %)])
                                  (occupied [(:scope-path %) (:target-path %)])) routes))
          (let [events (mapv (partial route-stamp [birth] steps {}) routes)]
            (when (apply = (map :created-at events))
              (assoc frame :events [(first events)] :steps steps))))))))


(defn- replay-unary-methods
  [{:keys [source graph] :as ctx} plan trusted]
  (callback-maps/replay-installed-requests
    ctx plan trusted
    (fn [trial [_ owner :as owners]]
      (when-let [current (installed-context ctx source trial)]
        (let [accepted? (fn [actual]
                          (and actual (every? #(= :ordered (checked-inputs actual graph (:target actual) trusted %)) owners)))]
          (if (accepted? current)
            trial
            (when-let [frame (unary-request-frame current trusted owner)]
              (let [result (install-support (:target current) trial [frame] [])]
                (when (accepted? (installed-context ctx source result)) result)))))))))


(defn- replay-mounted-callbacks
  [published? {:keys [graph source] :as ctx} plan trusted]
  (callback-maps/replay-installed
    (assoc ctx :replaced-reference (partial replaced-reference ctx)
           :list-paths (delay (merge (into {} (keep (partial switched-operand ctx)) (get-in ctx [:histories :item]))
                                     (reduce-kv (fn [paths id evidence]
                                                  (assoc paths id (numbered-reader ctx id evidence)))
                                                {} @(:list-paths ctx)))))
    plan trusted (partial mounted-labels (with-reader-history ctx) trusted)
    (fn [trial {{caller :fn-id owner :ref-fn-id} :source :keys [direct-relays] :as proposal}]
      (when-let [{:keys [target] :as current} (installed-context ctx source trial)]
        (let [pending (filter #(and (= :cross-reference-input (:code %))
                                    (= caller (get-in target [:by-id (:id %) :fn-id]))) (:exceptions trial))
              literal (when (= 1 (count pending))
                        (method-readers/literal-frame current caller (:id (first pending)) (:prefix proposal proposal)))
              positioned (if literal (assoc current :target (add-frame target literal)) current)
              frame (when direct-relays (mounted-request-default positioned trusted proposal))
              support (keep identity [frame literal])
              rename (when (and frame (:prefix proposal) (isolated-form-closure current owner))
                       (filter #(= [:rename-projection-required :fn owner] ((juxt :code :entity :id) %)) (:exceptions trial)))
              result (install-support target trial support (concat rename (when literal pending)))
              actual (if (seq support) (installed-context ctx source result) current)]
          (when (and (or (not direct-relays) frame) actual
                     (let [proof (with-reader-history actual)]
                       (every? #(= :ordered (checked-inputs proof graph (:target actual) trusted %)) [owner caller])))
            result))))
    (when published? (partial conditional-requests/installed-arguments ctx))))


(defn- replay-operand-readers
  [{:keys [target stock graph] :as ctx} plan trusted]
  (let [pending (operand-readers/pending ctx (:exceptions plan))
        frames (into {} (keep (fn [owner]
                                (when-let [frame (candidate ctx owner)]
                                  (when (seq (:prior-readers frame)) [owner frame])))) (keys pending))]
    (if (seq frames)
      (let [dependencies (mapcat #(matched-closure target (constantly true) %) (keys frames))
            helpers (remove #(or (frames %) (same-nested-call? stock target %)) (set dependencies))
            support (into frames (keep (fn [id] (when-let [frame (candidate ctx id)] [id frame]))) helpers)]
        (apply-frames ctx plan graph trusted support (mapcat pending (sort (keys frames)))))
      plan)))


(defn- replay-refinements
  [{:keys [target stock graph source] :as ctx} plan trusted]
  (let [groups (group-by #(get-in target [:by-id (:id %) :fn-id])
                         (filter #(= :cross-reference-input (:code %)) (:exceptions plan)))
        frames (keep (fn [[owner issues]]
                       (when-let [frame (refinements/installed-frame ctx owner issues candidate)]
                         (let [trial (add-frame target frame)]
                           (when (and (isolated-form-closure ctx owner)
                                      (matched-closure trial (partial same-nested-call? stock trial) owner))
                             frame))))
                     (sort-by key groups))]
    (or (when (seq frames)
          (let [owners (set (map :owner frames))
                result (install-support target plan frames (mapcat groups owners))
                actual (installed-context ctx source result)
                heirs (keep (fn [[id f]] (when (some owners (:parent-ids f)) id)) (:fns target))]
            (when (and actual (every? #(and (isolated-form-closure actual %)
                                            (= :ordered (checked-inputs actual graph (:target actual) trusted %)))
                                      (into owners heirs)))
              result)))
        plan)))


(defn- repeated-alias-type?
  "An older declaration can repeat the type of the alias on its source.
   Require the same approved projection, including the native port type."
  [target id fields local approved]
  (let [[field & more] (filter #(= (:slot-id local) (:source-slot-id %)) fields)
        row (get-in target [:by-id (:id local)])
        declared (:type-override-fn-id approved)]
    (and field (empty? more) (uuid? declared) (uuid? (:type-fn-id field))
         (= (:type-fn-id field) (:type-override-fn-id local))
         (= declared (get-in target [:fields (:slot-id local) :type-fn-id]))
         (false? (:value-present local)) (not-any? local [:ref-fn-id :value :resolver-fn-id])
         (= local (assoc approved :type-override-fn-id (:type-fn-id field)))
         (= [id [] [(:slot-id local)] "projection" [] [(:id field)] declared]
            ((juxt :fn-id :scope-path :target-path :expression-kind :projection-scope-path
                   :projection-path :type-override-fn-id) row)))))


(defn- installed-alias-parent?
  [{:keys [installed original stock target]} id]
  (let [[_ _ fields bindings :as local] (installed id)
        approved (original id)
        inputs (get approved 3)]
    (and local approved (migration/same-edn? (contract stock id) (contract target id))
         (= (count inputs) (count bindings))
         (migration/same-edn? (assoc local 3 inputs) approved)
         (every? true? (map #(or (migration/same-edn? %1 %2)
                                 (repeated-alias-type? target id fields %1 %2)) bindings inputs)))))


(defn- closed-inherited-alias?
  [{:keys [graph target installed original root histories projected] :as ctx} trusted owner]
  (let [[child members _ [writer & extra] items :as local] (installed owner)
        [parent & others] (:parent-ids child)
        id (:id writer)
        row (get-in target [:by-id id])
        live (get-in graph [:binding-by-fn-slot [owner (:slot-id writer)]])
        source (revisions/single-root-event root (get-in histories [:binding id]))
        chain (when (and child writer (empty? extra) (empty? members))
                (matched-closure (select-keys target [:fns]) installed owner))
        ports (set (map :slot-id (get-in target [:members (get-in target [:fns owner :input-type-fn-id])])))
        aliases (for [ancestor (disj chain owner)
                      field (nth (installed ancestor) 2)
                      :when (:source-slot-id field)] [ancestor field])]
    (and chain parent (empty? others) (empty? items)
         (= [parent] (get-in target [:fns owner :parent-ids]))
         (or (true? (:value-present writer))
             (and (uuid? (:ref-fn-id writer)) (callback-map/packed? (get-in target [:fns owner]))))
         (migration/same-edn? local (original owner))
         source (uuid? id) (= id (:binding-id source) (:id live))
         (migration/same-edn? row (migration/path-binding {} live false))
         (migration/same-edn? (revisions/single-root-event root (projected id)) (migration/path-binding {} source true))
         (some #(= (:slot-id writer) (:id (second %))) aliases)
         (every? #(installed-alias-parent? ctx %) (disj chain owner))
         (every? #(original-events ctx (installed %) nil) chain)
         (every? (fn [[ancestor field]]
                   (and (ports (:id field)) (alias-read? (get-in target [:bindings ancestor]) field))) aliases)
         (isolated-form-closure ctx owner)
         (= :ordered (checked-inputs ctx graph target trusted owner)))))


(defn- replay-closed-aliases
  [ctx plan trusted]
  (update plan :exceptions
          #(filterv (fn [{:keys [id code]}]
                      (not (and (= :rename-projection-required code)
                                (closed-inherited-alias? ctx trusted id)))) %)))


(defn- replay-normalizer
  [{:keys [target graph] :as ctx} plan trusted]
  (let [owner (ids/fn-id "web.html" :hiccup-normalize)]
    (if-let [frame (when (get-in target [:fns owner])
                     (html-page/normalizer-frame ctx trusted (isolated-form-closure ctx owner)))]
      (if (= :ordered (checked-inputs ctx graph (add-frame target frame) trusted owner))
        (install-support target plan [frame] []) plan)
      plan)))


(defn- restored-option?
  [{:keys [histories root projected graph]} actual fields id]
  (let [row (get-in actual [:target :by-id id])
        owner (:fn-id row)
        versions (get-in histories [:binding id])
        field (:slot-id (first versions))
        original (get-in graph [:binding-by-fn-slot [owner field]])
        current (get-in actual [:projected id])
        retained (fn [r] (dissoc r :scope-path :target-path :type-override-fn-id))]
    (and (seq versions) (= id (:id original))
         (= id (get-in actual [:origins [[owner (:scope-path row)] (:target-path row)]]))
         (fields field) (= [(migration/derived-id :public-html-field field)] (:target-path row))
         (= (count versions) (count current) (count (projected id)))
         (every? #(and (= root (:branch-id %)) (= field (:slot-id %)) (= owner (:fn-id %))
                       (nil? (:deleted-at %))) versions)
         (every? #(= (select-keys row [:scope-path :target-path]) (select-keys % [:scope-path :target-path])) current)
         (migration/same-edn? (mapv retained (sort-by :id (projected id))) (mapv retained (sort-by :id current))))))


(defn- replay-html-routes
  [{:keys [graph target] :as ctx} plan trusted]
  (let [owners (get-in graph [:children-by-fn (ids/fn-id "app.page" :html-page-route)])
        pending (group-by #(get-in target [:by-id (:id %) :fn-id])
                          (filter #(= :cross-reference-input (:code %)) (:exceptions plan)))
        frames (keep (fn [id]
                       (when-let [issues (seq (pending id))]
                         (when-let [frame (html-page/installed-route ctx id (sort-by :id issues))]
                           (let [steps (route-steps ctx (:routes frame) (:events frame) false false)]
                             (when (and (isolated-form-closure ctx id)
                                        (every? member? (:members frame))
                                        (every? #(= "ref" (:expression-kind %)) (vals steps))
                                        (= :ordered (checked-inputs ctx graph (add-frame target frame) trusted id)))
                               (assoc frame :steps steps))))))
                     (sort owners))]
    (install-support target plan frames (mapcat (comp pending :owner) frames))))


(defn- preview-defaults
  [{:keys [graph target stock list-paths projected] :as ctx} trusted {:keys [owner] :as frame}]
  (let [trial (add-frame target frame)
        entries (surface/public-free-entries owner graph)]
    (when (and (= [:pv-title :pv-body :default] (mapv :ext-name entries))
               (every? :optional? entries) (same-nested-call? stock trial owner))
      (let [analysis (checked-analysis trial trusted owner)
            defaults (update-in analysis [:public-input :routes]
                                #(into {} (filter (fn [[path]] (= :default (peek path)))) %))
            labels (public/supplied-labels owner [(last entries)] defaults graph @list-paths)
            steps (route-steps ctx labels [] false false)
            occupied (set (map (juxt :scope-path :target-path) (get-in target [:bindings owner])))
            events (mapv #(first (projected (:id %))) (get-in target [:bindings owner]))]
        (when (and (seq labels) (every? :public-root labels)
                   (not-any? #(or (projected (:id %)) (get-in target [:by-id (:id %)])
                                  (occupied [(:scope-path %) (:target-path %)])) labels)
                   (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) (vals steps))
                   (apply = (map (comp class :created-at) (concat events (vals steps)))))
          (assoc frame :events events :steps steps :routes labels))))))


(defn- replay-preview-options
  [{:keys [graph source target] :as ctx} plan options trusted]
  (or (when-let [{:keys [owner] :as frame} (rendered-page/installed-preview ctx options)]
        (let [ids (set (map :id (get-in target [:bindings owner])))
              issues (filter #(or (and (= :cross-reference-input (:code %)) (ids (:id %)))
                                  (and (= :rename-projection-required (:code %)) (= owner (:id %)))) (:exceptions plan))]
          (when (and (= 5 (count issues)) (isolated-form-closure ctx owner)
                     (every? (partial restored-option? ctx ctx (set (map :field (vals options)))) ids))
            (when-let [support (preview-defaults ctx trusted frame)]
              (let [result (install-support target plan [support] issues)]
                (when-let [actual (installed-context ctx source result)]
                  (when (= :ordered (checked-inputs actual graph (:target actual) trusted owner))
                    result)))))))
      plan))


(defn- replay-html-page
  [{:keys [target root source graph installed original timeline] :as ctx} plan trusted]
  (let [page (ids/fn-id "web.html" :html-page)
        renderer (ids/fn-id "app.page" :html-page-rendered)
        eligible? (fn [id]
                    (or (not (get-in graph [:fn-map id]))
                        (and (installed id) ((:root-only? @timeline) id)
                             (migration/same-edn? (installed id) (original id)))))]
    (or (when (and root (some #{{:code :rename-projection-required :entity :fn :id page}} (:exceptions plan))
                   (matched-closure target eligible? page))
          (when-let [{:keys [options] :as prepared} (html-page/installed-page ctx plan)]
            (when-let [updated (rendered-page/installed-renderer ctx prepared)]
              (when (html-page/fresh-option-records? source plan updated)
                (when-let [actual (installed-context ctx source updated)]
                  (let [fields (set (map :field (vals options)))
                        children (set (get-in graph [:children-by-fn page]))
                        ordered? (memoize (fn [id] (= :ordered (checked-inputs actual graph (:target actual) trusted id))))
                        resolved? (fn [{:keys [code id]}]
                                    (case code
                                      :rename-projection-required
                                      (and (children id) ((:root-only? @timeline) id)
                                           (= fields (set (map :slot-id (get-in graph [:bindings-by-fn id]))))
                                           (ordered? id))
                                      :cross-reference-input
                                      (and (restored-option? ctx actual fields id)
                                           (ordered? (get-in target [:by-id id :fn-id])))
                                      false))]
                    (when (and (ordered? page) (ordered? renderer))
                      (replay-preview-options actual (update updated :exceptions #(filterv (complement resolved?) %)) options trusted))))))))
        plan)))


(defn- replay-reference-group
  [kind {:keys [graph target source origins] :as ctx} plan trusted]
  (let [parent (ids/fn-id "web.crud" :owner-live-fn-index)
        indexes (set (get-in graph [:children-by-fn parent]))
        getter (ids/fn-id "web.crud" :_delete-target-id)
        binding-of #(get-in target [:by-id (:id %)])
        owners (case kind
                 :indexes indexes
                 :filters reference-owners/installed-filters
                 :getters (into #{} (comp (mapcat #(get-in graph [:children-by-fn %]))
                                          (filter #(= getter (get-in target [:bindings % 0 :ref-fn-id]))))
                                reference-owners/installed-filters))
        dependencies (conj indexes (ids/fn-id "web.crud" :_ref-owner-item-owner-index))
        issues (filterv #(and (= :cross-reference-input (:code %))
                              (owners (:fn-id (binding-of %)))) (:exceptions plan))]
    (or (when (and (seq issues)
                   (if (= :filters kind)
                     (and (= (count issues) (count owners))
                          (= owners (set (map (comp :fn-id binding-of) issues)))
                          (every? #(and (= "ref" (:expression-kind %)) (dependencies (:ref-fn-id %)))
                                  (map binding-of issues)))
                     (= (set (map :id issues)) (set (mapcat #(map :id (get-in target [:bindings %])) owners)))))
          (let [frames (when-not (= :getters kind) (into {} (map (juxt identity (partial candidate ctx))) owners))
                closures (mapv (partial isolated-form-closure ctx) owners)
                closure (set (mapcat seq closures))]
            (when (and (every? some? (vals frames)) (every? seq closures))
              ;; List identities are normally indexed after package replay.
              ;; Use a temporary index for proofs, keeping the plan untouched
              ;; until the last list rewrite has chosen its destinations.
              (let [indexed (revisions/list-operand-origins source plan)
                    ctx (assoc ctx :origins (get-in indexed [:mapping :binding-origins]))]
                (when-let [{:keys [support affected]}
                           (case kind
                             :getters (when-let [rows (reference-owners/getter-frames ctx owners closure)]
                                        {:support rows :affected owners})
                             :filters (when-let [rows (reference-owners/installed-filter-frames ctx frames closure)]
                                        {:support rows :affected owners})
                             :indexes (reference-owners/installed-queries ctx frames closure))]
                  (let [result (install-support target plan support issues)
                        actual (installed-context ctx source result)
                        routes (mapcat :routes support)]
                    (when (and actual (= (+ (count origins) (count routes)) (count (:origins actual)))
                               (every? #(= :ordered (checked-inputs actual graph (:target actual) trusted %)) affected))
                      result)))))))
        plan)))


(defn- replay-provenance
  [{:keys [target graph] :as ctx} plan trusted]
  (if-let [frames (request-readers/provenance-frames ctx (partial isolated-form-closure ctx))]
    (let [result (install-support target plan frames [])
          actual (installed-context ctx (:source ctx) result)]
      (if (and actual (every? #(= :ordered (checked-inputs actual graph (:target actual) trusted (:owner %))) frames))
        result plan))
    plan))


(defn- replay-version-inputs
  [{:keys [installed original] :as ctx} plan trusted]
  (versions/replay-installed
    ctx plan {:install install-support :resolve-plan (partial installed-context ctx (:source ctx))
              :analyze #(checked-analysis %1 trusted %2)
              :approved? #(and (installed %) (migration/same-edn? (installed %) (original %))
                               (original-events ctx (installed %) nil) (isolated-form-closure ctx %))}))


(defn- replay-rendered-literals
  [{:keys [target installed original graph] :as ctx} plan trusted]
  (let [analyze (memoize #(checked-analysis target trusted %))
        frame (fn [{:keys [code id] :as issue}]
                (let [{owner :fn-id :as row} (get-in target [:by-id id])
                      [parent & extra] (get-in target [:fns owner :parent-ids])]
                  (when (and (= :cross-reference-input code) parent (empty? extra)
                             (= "value" (:expression-kind row)) (= [] (:scope-path row))
                             (= [row] (get-in target [:bindings owner]))
                             (not-any? row [:resolver-fn-id :type-override-fn-id :terminal])
                             (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) [owner parent]))
                    (when-let [closure (isolated-form-closure ctx owner)]
                      (when-let [support (representations/literal-frame ctx row parent (analyze parent) closure)]
                        (when (= :ordered (checked-inputs ctx graph (add-frame target support) trusted owner))
                          [support issue]))))))
        pairs (keep frame (:exceptions plan))]
    (install-support target plan (map first pairs) (map second pairs))))


(defn- replay-representations
  [{:keys [installed original] :as ctx} plan trusted]
  (representations/replay-installed
    ctx plan {:candidate (partial candidate ctx) :install install-support
              :resolve-plan (partial installed-context ctx (:source ctx))
              :analyze #(checked-analysis %1 trusted %2)
              :approved? #(and (installed %) (migration/same-edn? (installed %) (original %))
                               (original-events ctx (installed %) nil) (isolated-form-closure ctx %))}))


(defn- installed-reference-port
  [{:keys [histories root target stock projected] :as ctx} owner input issue]
  (let [id (:id issue)
        event (revisions/single-root-event root (get-in histories [:binding id]))
        slot (:slot-id event)
        [member & more] (filter #(= slot (:slot-id %)) (get-in stock [:members input]))
        readers (filterv #(and (= [slot] (:projection-path %)) (= [] (:projection-scope-path %))
                               (not (get-in target [:by-id (:id %)]))) (get-in stock [:bindings owner]))]
    (when (and event (= owner (:fn-id event)) (uuid? (:ref-fn-id event))
               (= [owner [] [slot] "ref" (:ref-fn-id event)]
                  (mapv (get-in target [:by-id id]) [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
               member (empty? more) (member? member)
               (not-any? #(= slot (:slot-id %)) (get-in target [:members input]))
               (migration/same-edn? (get-in target [:fields slot]) (get-in stock [:fields slot]))
               (migration/same-edn? (migration/path-binding {} event true)
                                    (revisions/single-root-event root (projected id)))
               (seq readers)
               (every? #(and (= "projection" (:expression-kind %)) (= owner (:fn-id %))
                             (= [slot] (callback-map/forwarding-source %)) (seq (:scope-path %))
                             (not (:public-root %)) (not (projected (:id %)))) readers)
               (matching-ports? ctx event readers))
      {:member member :event event :readers readers})))


(defn- reference-ports
  "Keep any existing lexical fields in place. Add missing reference ports
   after them and date each projection by its last participating reference."
  [{:keys [target stock installed original graph] :as ctx} trusted owner issues]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        existing (get-in target [:members input])
        next-position (inc (reduce max -1 (keep :position existing)))
        ports (mapv (partial installed-reference-port ctx owner input) issues)]
    (when (and input (every? some? ports) (= input (get-in stock [:fns owner :input-type-fn-id]))
               (empty? (get-in graph [:children-by-fn owner]))
               (installed owner) (migration/same-edn? (installed owner) (original owner))
               (isolated-form-closure ctx owner)
               (nil? (get-in target [:fns input :constraint])) (nil? (get-in stock [:fns input :constraint])))
      (let [events (mapv :event ports)
            routes (ordered (mapcat :readers ports))
            steps (into {} (map #(vector % (label-step ctx %))) (mapcat :scope-path routes))
            members (sort-by :id (map :member ports))
            frame {:owner owner :input input :events events :steps steps :routes routes
                   :births (into {} (map (juxt :slot-id identity)) events)
                   :members (mapv #(assoc %1 :position %2) members (iterate inc next-position))}]
        (when (and (= (count events) (count (:births frame)))
                   (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) (vals steps))
                   (apply = (map (comp class :created-at) (concat events (vals steps)))))
          (let [trial (add-frame target frame)
                match (checked-inputs ctx graph trial trusted owner)]
            (if (= :ordered match)
              frame
              (when-let [named (restore-input-names ctx graph trial trusted owner frame)]
                (when (= :ordered (:match named)) (:frame named))))))))))


(defn- replay-reference-ports
  [{:keys [target graph] :as ctx} plan trusted]
  (let [pending (group-by #(get-in target [:by-id (:id %) :fn-id])
                          (filter #(= :cross-reference-input (:code %)) (:exceptions plan)))
        frames (keep #(reference-ports ctx trusted % (sort-by :id (pending %))) (sort (keep identity (keys pending))))]
    (if (seq frames)
      (let [trial (reduce add-frame target frames)]
        (if (every? #(= :ordered (checked-inputs ctx graph trial trusted (:owner %))) frames)
          (install-support target plan frames (mapcat (comp pending :owner) frames))
          plan))
      plan)))


(defn- replay-cdn-script
  [ctx plan trusted]
  (cdn-script/replay-installed ctx plan trusted (partial isolated-form-closure ctx)
                               (partial installed-context ctx (:source ctx))))


(defn- package-operations
  [trusted ctx]
  {:list-revision list-writer-revision :route-steps (partial route-steps ctx) :trusted trusted :precision precision :empty-children (empty-tag-children ctx trusted) :repeated-capture? repeated-capture? :contract contract :candidate (partial candidate ctx) :install install-support :install-defaults install-filter-defaults :add-frame add-frame
   :analyze #(checked-analysis %1 trusted %2) :closure (partial isolated-form-closure ctx)
   :resolve-plan (partial installed-context ctx (:source ctx))})


(defn- replay-branch-popover
  [{:keys [graph stock target timeline] :as ctx} plan trusted]
  (let [ctx (with-reader-history ctx)
        isolated? (fn [id]
                    (if (get-in graph [:fn-map id])
                      ((:reader-isolated? @timeline) id)
                      (and (get-in stock [:fns id])
                           (or (migration/same-edn? (contract stock id) (contract target id))
                               (branch-popover/scoped-item? ctx id)))))]
    (branch-popover/installed ctx plan (assoc (package-operations trusted ctx)
                                              :closure (partial matched-closure target isolated?)))))


(defn- replay-execution-results
  [{:keys [graph] :as ctx} plan trusted]
  (let [ctx (with-reader-history ctx)]
    (execution-results/replay-installed ctx plan
                                        (assoc (package-operations trusted ctx)
                                               :ordered? #(= :ordered (checked-inputs %1 graph (:target %1) trusted %2))))))


(defn- replay-menu
  [{:keys [graph] :as ctx} plan trusted]
  (components/replay-installed-menu
    ctx plan (assoc (package-operations trusted ctx)
                    :ordered? #(= :ordered (checked-inputs ctx graph %1 trusted %2))
                    :isolated isolated-form-closure)))


(defn- replay-package-row
  [replay ctx plan trusted]
  (replay ctx plan (package-operations trusted ctx)))


(defn- replay-requests
  [ctx plan trusted]
  (conditional-requests/replay-requests ctx plan (partial package-operations trusted)))


(defn- replay-record-renderer
  [ctx plan trusted]
  (record-renderer/replay ctx plan {:candidate candidate :install install-support :add-frame add-frame
                                    :analyze #(checked-analysis %1 trusted %2) :closure (partial isolated-form-closure ctx)
                                    :resolve-plan (partial installed-context ctx (:source ctx))}))


(defn- replay-form-builder
  [ctx plan trusted]
  (record-renderer/replay-builder ctx plan trusted
                                  {:candidate candidate :install install-support :closure (partial isolated-form-closure ctx)
                                   :resolve-plan (partial installed-context ctx (:source ctx))}))


(defn- reader-addresses
  "Match one nested use per named field. A local projection must keep
   the original field identity. A label must stay on the original use."
  [owner writer route readers]
  (let [field (first (:target-path writer))
        projection? (= "projection" (:expression-kind route))
        name (if projection? (some (fn [[k sites]] (when (= field (:slot-id (first sites))) k)) readers)
                 (keyword (:public-name route)))
        site (first (get readers name))]
    (when (and site (every? #(= 1 (count %)) (vals readers))
               (every? (comp empty? :callbacks first) (vals readers))
               (seq (:uses site)) (= (:uses site) (:scope-path route))
               (= [(:slot-id site)] (:target-path route))
               (if projection?
                 (and (nil? (:expression-kind writer)) (= [field] (:projection-path route))
                      (empty? (:projection-scope-path route)))
                 (and (= "ref" (:expression-kind writer)) (= (:id writer) (first (:uses site)))
                      (:public-root route) (nil? (:expression-kind route))))
               (every? (comp empty? :uses first val) (dissoc readers name)))
      (into {} (map (fn [[k sites]]
                      (let [x (first sites)]
                        [k [[owner (if projection? [] (:uses x))] [(:slot-id x)]]]))) readers))))


(defn- same-declaration-readers?
  "A callback can be declared before its operands are installed. Leave
   the declaration pending if an earlier snapshot has no valid signature."
  [prior owner names readers]
  (try
    (and (= names (:names (surface/surface-names owner prior)))
         (= readers (public-readers/ownership prior owner)))
    (catch clojure.lang.ExceptionInfo error
      (let [{:keys [type fn-id unknown]} (ex-data error)]
        (if (and (= :compile/invalid-lambda-params type) (seq unknown) (uuid? fn-id))
          false
          (throw error))))))


(defn- restored-declaration?
  [{:keys [graph target timeline] :as ctx} trusted trial closure owner writer route event]
  (let [readers (public-readers/ownership graph owner)
        analysis (checked-analysis trial trusted owner)
        names (mapv :name (get-in analysis [:public-input :root :fields]))]
    (and readers (= (set names) (set (keys readers))) (= names (:names (surface/surface-names owner graph)))
         (= :checked (:status analysis))
         (if route
           (when-let [addresses (reader-addresses owner writer route readers)]
             (and (every? (fn [[k address]] (= address (get-in analysis [:public-input :routes [k] :address]))) addresses)
                  (every? (fn [cut]
                            (same-declaration-readers? ((:graph @timeline) cut) owner names readers))
                          (subseq (revisions/closure-cuts ctx closure) >= (:created-at event)))))
           ;; An inherited field already has a writer and all its projections.
           ;; A local declaration alone must not change any executable scope.
           (let [before (checked-analysis target trusted owner)]
             (and (= "ref" (:expression-kind writer))
                  (= (update before :public-input dissoc :snapshot-id)
                     (update analysis :public-input dissoc :snapshot-id))))))))


(defn- declaration-frame
  [{:keys [stock target root origins projected] :as ctx} trusted owner [issue & others]]
  (when (and owner (empty? others) (#{:cross-reference-input :rename-projection-required} (:code issue)))
    (when-let [{:keys [members routes events steps births] :as frame} (candidate ctx owner)]
      (let [field (:slot-id (first members))
            id (origins [[owner []] [field]])
            writer (get-in target [:by-id id])
            event (revisions/single-root-event root (projected id))
            route (first routes)]
        (when (and (= 1 (count members)) (<= (count routes) 1)
                   (not-any? frame [:retirement :request])
                   (or (nil? (:constraint frame)) (nil? route))
                   (every? empty? ((juxt :slots :edits :defaults :births) frame))
                   event (= [owner [] [field]] ((juxt :fn-id :scope-path :target-path) writer))
                   (= id (:binding-id (some #(when (= field (:slot-id %)) %) events)))
                   (= (:created-at event) (:created-at (some #(when (= id (:binding-id %)) %) events)))
                   (if route
                     (and (= [:cross-reference-input :binding id] ((juxt :code :entity :id) issue))
                          (= (:created-at event) (:created-at (route-stamp events steps births route))))
                     (= [:rename-projection-required :fn owner] ((juxt :code :entity :id) issue))))
          (when-let [closure (isolated-form-closure ctx owner)]
            (let [trial (add-frame target frame)]
              (when (and (migration/same-edn? (contract stock owner) (contract trial owner))
                         (restored-declaration? ctx trusted trial closure owner writer route event))
                [frame issue]))))))))


(defn- install-public-frame
  [{:keys [graph list-paths projected] :as ctx} trial trusted closure {:keys [owner] :as frame}]
  (when-let [stamp (registry-update/install-input-stamp ctx closure)]
    (let [analysis (checked-analysis trial trusted owner)
          entries (surface/public-free-entries owner graph)
          labels (public/supplied-labels owner entries (assoc analysis ::public/nested-get-defaults true) graph @list-paths)
          steps (route-steps ctx labels [] true true)
          occupied (set (map (juxt :scope-path :target-path) (get-in trial [:bindings owner])))
          named (assoc frame :routes labels)]
      (when (and (seq labels) (every? :public-root labels)
                 (not-any? #(or (projected (:id %)) (get-in trial [:by-id (:id %)])
                                (occupied [(:scope-path %) (:target-path %)])) labels)
                 (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))
                               (not (pos? (compare (:created-at %) (:created-at stamp))))) (vals steps))
                 (= :ordered (checked-inputs ctx graph (add-frame trial named) trusted owner)))
        (-> frame
            (update :routes into labels)
            (update :adapter-stamps merge (zipmap (map :id labels) (repeat stamp))))))))


(defn- record-labels
  [{:keys [graph target list-paths]} trusted {:keys [owner] :as frame} projections rebuilt]
  (let [base (add-frame target (assoc frame :routes projections))
        analysis (checked-analysis base trusted owner)
        entries (surface/public-free-entries owner graph)]
    (public/supplied-labels owner entries (assoc analysis ::public/rebuilt rebuilt) graph @list-paths)))


(defn- install-record-routes
  [{:keys [graph target projected origins] :as ctx} plan trusted issues
   {:keys [owner] :as frame} projections stamp labels]
  (let [rows (into projections labels)
        steps (route-steps ctx rows (:events frame) true true)
        patched (assoc frame :routes rows :steps steps :adapter-stamps (zipmap (map :id rows) (repeat stamp)))]
    (when (and (seq labels) (empty? (:routes frame))
               (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))
                             (not (pos? (compare (:created-at %) (:created-at stamp))))) (vals steps))
               (not-any? #(or (origins [[owner (:scope-path %)] (:target-path %)])
                              (projected (:id %)) (get-in target [:by-id (:id %)])) rows)
               (= :ordered (checked-inputs ctx graph (add-frame target patched) trusted owner)))
      (install-support target plan [patched] issues))))


(defn- install-record-inputs
  [ctx plan trusted issues frame projections stamp rebuilt]
  (install-record-routes ctx plan trusted issues frame projections stamp
                         (record-labels ctx trusted frame projections rebuilt)))


(defn- promoted-operand
  "An untyped literal became a reference at the same list position. Use
   the final event for reader paths only after checking both stored versions."
  [{:keys [histories target stock root projected]} [id events]]
  (when (and (= 2 (count events)) (every? #(revisions/historical-event root [%]) events))
    (let [[start end] (sort-by :created-at events)
          {:keys [binding-id position ref-fn-id]} end
          binding (revisions/single-root-event root (get-in histories [:binding binding-id]))
          builder (get-in target [:by-id binding-id :ref-fn-id])
          {:keys [fn-id target-path scope-path] :as row} (get-in target [:by-id id])
          versions (sort-by :created-at (projected id))]
      (when (and (:list-append binding) (= binding-id (:binding-id binding))
                 (nat-int? position) (uuid? builder) (= fn-id builder) (= [] scope-path)
                 (= 1 (count target-path)) (uuid? (first target-path))
                 (= ref-fn-id (:ref-fn-id row) (get-in stock [:by-id id :ref-fn-id])) (uuid? ref-fn-id)
                 (nil? (:ref-fn-id start)) (some? (:value start)) (nil? (:value end))
                 (not= (:id start) (:id end)) (neg? (compare (:created-at start) (:created-at end)))
                 (every? #(and (= [id binding-id position] (mapv % [:item-id :binding-id :position]))
                               (not-any? some? (map % [:literal :org-id :projection-slot-id]))) events)
                 (migration/same-edn? (map (partial projected-item-version builder target-path) [start end]) versions))
        [id {:path [binding-id id] :reader-event (last versions)}]))))


(defn- promoted-request
  "The producer and its callers share the approved request port. Recover
   it only when every path agrees with the installed reader observations."
  [{:keys [target stock graph list-paths] :as ctx} trusted]
  (let [id validation-inputs/producer]
    (when-let [{:keys [members routes] :as frame} (missing-projections ctx id)]
      (let [[member & more] members
            slot (:slot-id member)
            trial (add-frame target frame)
            analysis (checked-analysis target trusted id)
            labels (when analysis
                     (public/supplied-labels id (surface/public-free-entries id graph) analysis graph @list-paths))
            address (juxt :scope-path :target-path)]
        (when (and member (empty? more) (= "request" (get-in target [:fields slot :name]))
                   (isolated-form-closure ctx id)
                   (migration/same-edn? (contract stock id) (contract trial id))
                   (= (count routes) (count labels) (count (set (map address labels))))
                   (= (set (map address routes)) (set (map address labels)))
                   (every? #(= [slot] (:projection-path %)) routes)
                   (= :ordered (checked-inputs ctx graph trial trusted id)))
          frame)))))


(defn- replay-validation
  [{:keys [target stock installed original graph histories timeline list-paths] :as ctx} plan trusted]
  (let [owner validation-inputs/owner
        [issue & extra] (filter #(= owner (get-in target [:by-id (:id %) :fn-id])) (:exceptions plan))
        writer (get-in target [:by-id (:id issue)])
        slot (first (:target-path writer))
        binding (get-in graph [:binding-by-fn-slot [owner slot]])
        input (get-in target [:fns owner :input-type-fn-id])
        existing (get-in target [:members input])
        reserved (set (map :id existing))
        fields (get-in stock [:members input])
        [request parsed & more :as added] (sort-by :position (remove #(reserved (:id %)) fields))
        request-id (:slot-id request)]
    (or
      (when (and issue (empty? extra) (= [:cross-reference-input :binding] ((juxt :code :entity) issue))
                 (= (:id binding) (:id issue)) (= validation-inputs/producer (:ref-fn-id writer))
                 (= "parsed" (get-in target [:fields slot :name])) (= [] (:scope-path writer))
                 (migration/same-edn? (payload writer) (payload (get-in stock [:by-id (:id issue)])))
                 (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) [owner validation-inputs/producer])
                 parsed (empty? more) (= slot (:slot-id parsed)) (every? member? added)
                 (same-rows? fields existing) (not-any? #(get-in ctx [:member-events (:id %)]) added)
                 (= "request" (get-in target [:fields request-id :name]))
                 (every? #(migration/same-edn? (payload (get-in target [:fields %]))
                                               (payload (get-in stock [:fields %]))) [slot request-id]))
        (let [closure (matched-closure target (constantly true) owner)
              events (original-events ctx (installed owner) nil)
              frame {:owner owner :input input :members [(payload parsed)] :events events}]
          (when (and (seq events) (seq closure)
                     (every? (:reader-isolated? @timeline) (filter (:fn-map graph) closure)))
            (let [items (:item histories)
                  promoted (into {} (keep (partial promoted-operand ctx)) items)
                  switched (into {} (keep (partial switched-operand ctx)) items)
                  proof (assoc ctx :list-paths (delay (merge @list-paths promoted))
                               ::promoted-items promoted :annotation-steps (update-vals promoted :reader-event))]
              (when-let [producer (promoted-request proof trusted)]
                (let [current (update proof :target add-frame producer)
                      checked (checked-analysis (add-frame (:target current) frame) trusted owner)]
                  (when-let [[rows stamp] (validation-inputs/projections current closure binding checked switched)]
                    (let [labels (record-labels current trusted frame rows {})]
                      (install-record-routes current (install-support target plan [producer] []) trusted [issue]
                                             (assoc frame :members (ordered added) :births {request-id stamp})
                                             rows stamp (validation-inputs/shared-request labels request-id (:id issue)))))))))))
      plan)))


(defn- tool-labels
  [{:keys [origins projected graph list-paths] :as ctx} trial trusted stamp {:keys [owner events] :as frame}]
  (let [analysis (stored-analysis compile/analyze-stored trial trusted owner)
        entries (surface/public-free-entries owner graph)
        names (mapv :ext-name entries)]
    (when (and (= :checked (:status analysis)) (seq names))
      (if (= names (mapv :name (get-in analysis [:public-input :root :fields])))
        frame
        (let [labels (public/supplied-labels owner entries analysis graph @list-paths)
              steps (route-steps ctx labels events true true)]
          (when (and (seq labels) (every? :public-root labels)
                     (not-any? #(or (origins [[owner (:scope-path %)] (:target-path %)])
                                    (projected (:id %)) (get-in trial [:by-id (:id %)])) labels)
                     (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))
                                   (not (pos? (compare (:created-at %) (:created-at stamp))))) (vals steps)))
            (assoc frame :routes (into (:routes frame) labels)
                   :adapter-stamps (zipmap (map :id labels) (repeat stamp)))))))))


(defn- tool-issue?
  [target frames {:keys [code entity id]}]
  (case [code entity]
    [:rename-projection-required :fn] (contains? frames id)
    [:cross-reference-input :binding]
    (let [{:keys [fn-id target-path expression-kind]} (get-in target [:by-id id])
          {:keys [members edits]} (frames fn-id)]
      (and (= "ref" expression-kind)
           (or (get edits id) (some #(= target-path [(:slot-id %)]) members))))
    false))


(defn- replay-execute-tool
  "Restore the execute family together. Local condition lists differ from
   the package, so check every direct signature again after adding aliases."
  [{:keys [target stock installed original graph timeline histories list-paths] :as ctx} plan trusted]
  (let [tool validation-inputs/execute-tool
        pending (filter #(= tool (get-in target [:by-id (:id %) :fn-id])) (:exceptions plan))]
    (or
      (when (seq pending)
        (when-let [[child linked typed] (validation-inputs/inherited-row ctx plan)]
          (let [closure (matched-closure linked (constantly true) tool)
                affected (filter installed closure)
                proof (assoc ctx :target linked)
                frames (into {} (keep (fn [id] (when-let [frame (candidate proof id)] [id frame]))) affected)
                trial (reduce add-frame linked (vals frames))
                issues (filterv (partial tool-issue? target frames) (:exceptions plan))
                verified? (fn [id]
                            (and (migration/same-edn? (installed id) (original id))
                                 (migration/same-edn? (contract stock id) (contract trial id))
                                 (revisions/single-root-event (:root ctx) (get-in histories [:fn id]))))]
            (when (and (frames child) (frames tool) (seq issues) (every? (set issues) pending)
                       (every? (:reader-isolated? @timeline) (filter (:fn-map graph) closure))
                       (every? verified? (keys frames)))
              (when-let [stamp (validation-inputs/tool-activation ctx closure (keys frames))]
                (let [promoted (into {} (keep (partial promoted-operand ctx)) (:item histories))
                      current (assoc proof :list-paths (delay (merge @list-paths promoted))
                                     :annotation-steps (update-vals promoted :reader-event))
                      support (mapv (partial tool-labels current trial trusted stamp) (sort-by :owner (vals frames)))]
                  (when (every? some? support)
                    (let [result (install-support linked typed support issues)
                          actual (:target (installed-context ctx (:source ctx) result))
                          ordered? (fn [id]
                                     (let [check (if (= id tool) compile/compile-stored compile/analyze-stored)
                                           analysis (stored-analysis check actual trusted id)]
                                       (and (= :checked (:status analysis))
                                            (= (mapv :ext-name (surface/public-free-entries id graph))
                                               (mapv :name (get-in analysis [:public-input :root :fields]))))))]
                      (when (and actual (every? ordered? (sort (keys frames)))) result)))))))))
      plan)))


(defn- replay-execution-list
  [{:keys [target] :as ctx} plan trusted]
  (let [owner execution-list/owner
        issues (filter #(= owner (get-in target [:by-id (:id %) :fn-id])) (:exceptions plan))]
    (or
      (when (and (= 4 (count issues)) (every? #(= [:cross-reference-input :binding] ((juxt :code :entity) %)) issues))
        (when-let [frame (candidate ctx owner)]
          (when-let [closure (isolated-form-closure ctx owner)]
            (when-let [{:keys [forwarded writers route stamp]} (execution-list/proposal ctx closure frame)]
              (when (= writers (set (map :id issues)))
                (install-record-inputs ctx plan trusted issues frame [route] stamp {:parsed forwarded}))))))
      plan)))


(defn- replay-parsed-record
  [{:keys [target installed original graph list-paths] :as ctx} plan trusted]
  (let [owner (ids/fn-id "app.execution" :_list-executions-by-fn)
        [issue & others] (filter #(= owner (get-in target [:by-id (:id %) :fn-id])) (:exceptions plan))
        writer (some #(when (= (:id issue) (:id %)) %) (nth (installed owner) 3 nil))
        slot (:slot-id writer)]
    (or
      (when (and writer (empty? others) (= [:cross-reference-input :binding] ((juxt :code :entity) issue))
                 (= "parsed" (get-in target [:fields slot :name])) (uuid? (:ref-fn-id writer)))
        (when-let [{:keys [members] :as frame} (candidate ctx owner)]
          (when-let [closure (isolated-form-closure ctx owner)]
            (when (and (= [slot] (map :slot-id members))
                       (every? #(or (nil? (installed %)) (migration/same-edn? (installed %) (original %))) closure))
              (let [writers {:parsed writer}
                    reads (public/observed-reads graph owner writers)
                    analysis (checked-analysis (add-frame target frame) trusted owner)
                    sites (get-in reads [:references :parsed])]
                (when-let [rows (public/record-projections analysis @list-paths owner slot :parsed sites)]
                  (when-let [stamp (public/reader-stamp ctx closure owner writers reads)]
                    (install-record-inputs ctx plan trusted [issue] frame rows stamp nil))))))))
      plan)))


(defn- replay-dependency-inputs
  [{:keys [target stock graph] :as ctx} plan trusted]
  (let [pairs (keep (fn [{:keys [code entity id] :as issue}]
                      (when (and (= :rename-projection-required code) (= :fn entity))
                        (when-let [step (dependencies/installed-annotation ctx id)]
                          (let [writer (:input-binding-id step)
                                proof (assoc-in ctx [:annotation-steps writer] step)
                                frame (candidate proof id)]
                            (when (and frame (= step (get-in frame [:steps writer]))
                                       (every? #(= writer (first (:scope-path %))) (:routes frame)))
                              (let [trial (add-frame target frame)]
                                (when (and (migration/same-edn? (contract stock id) (contract trial id))
                                           (= :ordered (checked-inputs ctx graph trial trusted id)))
                                  [frame issue])))))))
                    (:exceptions plan))]
    (install-support target plan (map first pairs) (map second pairs))))


(defn- namespace-child
  [{:keys [stock target histories projected root origins] :as ctx} {:keys [id]}]
  (let [row (get-in target [:by-id id])
        owner (:fn-id row)
        input (get-in target [:fns owner :input-type-fn-id])
        source (revisions/single-root-event root (get-in histories [:binding id]))
        event (revisions/single-root-event root (projected id))
        prior (set (map :id (get-in target [:members input])))
        added (filterv #(not (prior (:id %))) (get-in stock [:members input]))
        [reader & more] (remove (comp (:by-id target) :id) (get-in stock [:bindings owner]))]
    (when (and reader (empty? more) (every? member? added)
               source event (= "ref" (:expression-kind row)) (uuid? (:ref-fn-id row))
               (= [] (:scope-path row)) (= id (origins [[owner []] (:target-path row)]))
               (same-writer-event? ctx source event row)
               (migration/same-edn? (dissoc (payload row) :scope-path)
                                    (dissoc (payload (get-in stock [:by-id id])) :scope-path))
               (matching-ports? ctx source [reader]))
      (when-let [frame (namespace-path/installed-child ctx owner row reader added)]
        (assoc frame :events [source])))))


(defn- namespace-stamps
  [{:keys [root projected target origins]} {:keys [routes] :as frame}]
  (let [steps (into {} (map (fn [id] [id (revisions/single-root-event root (projected id))]))
                    (mapcat :scope-path routes))]
    (when (and (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) (vals steps))
               (not-any? #(or (get-in target [:by-id (:id %)]) (projected (:id %))
                              (origins [[(:fn-id %) (:scope-path %)] (:target-path %)])) routes))
      (assoc frame :steps steps))))


(defn- namespace-support
  [{:keys [target stock] :as ctx} trusted issues]
  (when-let [{:keys [owner] :as defaults} (namespace-path/installed-defaults ctx trusted)]
    (let [walk (add-frame target defaults)
          args (namespace-path/installed-argument ctx (checked-analysis walk trusted owner))
          callers (mapv (partial namespace-child ctx) issues)]
      (when (and args (every? some? callers)
                 (migration/same-edn? (contract stock owner) (contract walk owner)))
        (let [support (conj callers (update defaults :routes into args))
              frames (mapv (partial namespace-stamps ctx) support)]
          (when (every? some? frames) frames))))))


(defn- replay-namespace-path
  [{:keys [target graph installed original stock] :as ctx} plan trusted]
  (let [owner (ids/fn-id "app.lookups" :fn-ns-path)
        children (set (get-in graph [:children-by-fn owner]))
        caller #(get-in target [:by-id (:id %) :fn-id])
        issues (filterv #(and (= :cross-reference-input (:code %)) (children (caller %))) (:exceptions plan))]
    (or
      (when (and (seq issues) (= (count issues) (count children)) (= children (set (map caller issues))))
        (let [closures (mapv (partial isolated-form-closure ctx) children)
              exact? (fn [id] (migration/same-edn? (installed id) (original id)))]
          (when (and (every? seq closures) (every? exact? (into #{} cat closures)))
            (when-let [frames (namespace-support ctx trusted issues)]
              (let [trial (reduce add-frame target frames)]
                (when (every? #(and (same-nested-call? stock trial (:owner %))
                                    (= :ordered (checked-inputs ctx graph trial trusted (:owner %)))) frames)
                  (install-support target plan frames issues)))))))
      plan)))


(defn- service-writers
  [{:keys [target] :as ctx} owner issues]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        ports (mapv (partial installed-reference-port ctx owner input) issues)]
    (when (and (seq ports) (every? some? ports))
      (let [events (mapv :event ports)
            routes (ordered (mapcat :readers ports))
            steps (route-steps ctx routes events true true)]
        (when (and (every? some? (vals steps)) (= (count events) (count (set (map :slot-id events)))))
          {:owner owner :input input :events events :steps steps :routes routes
           :members (ordered (map :member ports))})))))


(defn- ring-router-frames
  [{:keys [target stock] :as ctx} trusted]
  (let [router http-inputs/router
        response http-inputs/ring-response]
    (when-let [retired (native-port-retirement ctx trusted router)]
      (when-let [direct (candidate (update ctx :target add-frame retired) router)]
        (let [inner (assoc direct :retirement (:retirement retired))
              trial (add-frame target inner)]
          (when-let [outer (candidate (assoc ctx :target trial) response)]
            (when (and (not (:retirement direct))
                       (migration/same-edn? (contract stock router) (contract trial router))
                       (migration/same-edn? (contract stock response) (contract (add-frame trial outer) response)))
              (when-let [forwarded (http-inputs/forward-default ctx inner outer)]
                [inner forwarded]))))))))


(defn- replay-router-inputs
  [{:keys [target source graph] :as ctx} plan trusted]
  (let [roots #{http-inputs/router http-inputs/ring-response}
        issues (filterv #(and (= :rename-projection-required (:code %)) (roots (:id %))) (:exceptions plan))]
    (or
      (when (and (= roots (set (map :id issues))) (every? #(isolated-form-closure ctx %) roots))
        (when-let [base (http-inputs/query-return ctx plan contract)]
          (when-let [support (ring-router-frames ctx trusted)]
            (let [result (install-support target base support issues)]
              (when-let [actual (installed-context ctx source result)]
                (when (every? #(= :ordered (checked-inputs actual graph (:target actual) trusted %)) roots)
                  result))))))
      plan)))


(defn- replay-registry-callers
  [parent {:keys [target graph source] :as ctx} plan trusted]
  (let [owner #(get-in target [:by-id (:id %) :fn-id])
        child? #(= [parent] (get-in target [:fns (owner %) :parent-ids]))
        issues (filterv #(and (= :cross-reference-input (:code %)) (child? %)) (:exceptions plan))
        groups (group-by owner issues)
        analyze (fn [t i] (checked-analysis t trusted i))]
    (or
      (when-let [frames (if (= parent forks/fork)
                          (forks/installed ctx groups analyze add-frame (partial isolated-form-closure ctx))
                          (when (= 2 (count groups))
                            (let [proof (with-reader-history ctx)]
                              (mapv #(publication/installed proof % (groups %) (isolated-form-closure ctx %) analyze add-frame)
                                    (sort (keys groups))))))]
        (when (every? some? frames)
          (let [result (install-support target plan frames issues)]
            (when-let [actual (installed-context ctx source result)]
              (when (every? #(= :ordered (checked-inputs actual graph (:target actual) trusted %)) (keys groups))
                result)))))
      plan)))


(defn- replay-registry-comparisons
  [{:keys [target graph source] :as ctx} plan trusted]
  (let [owners (set publish/comparisons)
        owner #(get-in target [:by-id (:id %) :fn-id])
        issues (filterv #(and (= :cross-reference-input (:code %)) (owners (owner %))) (:exceptions plan))]
    (or
      (when (= 4 (count issues))
        (when-let [{:keys [frames owners]} (publish/installed-comparisons ctx (group-by owner issues)
                                                                          candidate (partial isolated-form-closure ctx))]
          (let [result (install-support target plan frames issues)]
            (when-let [actual (installed-context ctx source result)]
              (when (every? #(= :ordered (checked-inputs actual graph (:target actual) trusted %)) owners)
                result)))))
      plan)))


(defn- replay-registry-export
  [{:keys [target graph source] :as ctx} plan trusted]
  (let [issues (filterv #(and (= :cross-reference-input (:code %))
                              (= hub/push (get-in target [:by-id (:id %) :fn-id]))) (:exceptions plan))]
    (or
      (when (and (= 3 (count issues)) (= #{hub/push} (set (get-in graph [:children-by-fn hub/push-bundle]))))
        (when-let [closure (isolated-form-closure ctx hub/push)]
          (when-let [frames (hub/installed-export ctx closure issues)]
            (let [result (install-support target plan frames issues)]
              (when-let [actual (installed-context ctx source result)]
                (when (every? #(= :ordered (checked-inputs actual graph (:target actual) trusted %)) [hub/push-bundle hub/push])
                  result))))))
      plan)))


(defn- replay-registry-input
  [owner {:keys [target graph source] :as ctx} plan trusted]
  (let [issues (filterv #(and (= :cross-reference-input (:code %))
                              (= owner (get-in target [:by-id (:id %) :fn-id]))) (:exceptions plan))]
    (or
      (when (= 3 (count issues))
        (when-let [closure (isolated-form-closure ctx owner)]
          (when-let [frame (registry-pull/installed ctx owner closure issues)]
            (let [result (install-support target plan [frame] issues)]
              (when-let [actual (installed-context ctx source result)]
                (when (= :ordered (checked-inputs actual graph (:target actual) trusted owner))
                  result))))))
      plan)))


(defn- replay-service-route
  [ctx plan trusted]
  (let [ctx (with-reader-history ctx)]
    (service-popover/installed-route ctx plan (assoc (package-operations trusted ctx) :matched matched-closure))))


(defn- replay-service-body
  [ctx plan trusted]
  (let [ctx (with-reader-history ctx)]
    (service-popover/installed-body ctx plan (assoc (package-operations trusted ctx)
                                                    :matched matched-closure :version projected-item-version))))


(defn- replay-service-indexes
  [{:keys [target graph histories] :as ctx} plan trusted]
  (let [owners service-indexes/consumers
        issues (filterv #(and (= :cross-reference-input (:code %))
                              (some #{(get-in target [:by-id (:id %) :fn-id])} owners)) (:exceptions plan))
        groups (group-by #(get-in target [:by-id (:id %) :fn-id]) issues)]
    (or
      (when (= [3 2] (mapv #(count (groups %)) owners))
        (let [closures (mapv (partial isolated-form-closure ctx) owners)
              switched (into {} (keep (partial switched-operand ctx)) (:item histories))
              proof (assoc ctx ::unary-reader (ordinary/unary-capture-reader)
                           :list-paths (delay (merge @(:list-paths ctx) switched))
                           :annotation-steps (update-vals switched :reader-event))
              frames (mapv #(service-writers proof % (groups %)) owners)]
          (when (and (every? seq closures) (every? some? frames))
            (let [prepared (install-support target plan frames issues)]
              (when-let [result (service-indexes/installed-indexes proof prepared (into #{} cat closures) precision)]
                (when-let [actual (installed-context ctx (:source ctx) result)]
                  (when (every? #(= :ordered (checked-inputs actual graph (:target actual) trusted %)) owners)
                    result)))))))
      plan)))


(defn- install-list-writers
  "An installed list can become callable only after its operands have
   been restored. Recover its writers' element types before checking
   the receipt readers, using each original writer revision."
  [{:keys [installed target] :as ctx} trusted closure issues]
  (let [pending (into #{} (keep (fn [{:keys [id entity]}]
                                  (case entity
                                    :fn id
                                    :binding (get-in target [:by-id id :fn-id])
                                    nil))) issues)]
    (into []
          (keep (fn [id]
                  (when-let [frame (candidate ctx id)]
                    (shared-list-writer ctx trusted frame))))
          (sort (remove pending (filter installed closure))))))


(defn- replay-install-receipts
  [{:keys [target stock installed original origins] :as ctx} plan trusted]
  (let [owner registry-update/install-step]
    (or (when (and (installed owner) (migration/same-edn? (installed owner) (original owner)))
          (when-let [closure (isolated-form-closure ctx owner)]
            (when-let [{:keys [routes] :as frame} (registry-update/installed-receipts ctx closure)]
              (let [writers (install-list-writers ctx trusted (disj closure owner) (:exceptions plan))
                    trial (reduce add-frame (add-frame target frame) writers)]
                (when (and (not-any? #(origins [[owner (:scope-path %)] (:target-path %)]) routes)
                           (same-nested-call? stock trial owner)
                           (checked-analysis trial trusted owner))
                  (let [named (install-public-frame ctx trial trusted closure frame)]
                    (install-support target plan (conj writers (or named frame)) [])))))))
        plan)))


(defn- closed-inherited-default
  "A local child may bind the only renamed input of an installed parent.
   Reissue the parent's domain against the child's own membership identity."
  [{:keys [graph stock target root timeline projected origins histories input-events] :as ctx} trusted owner]
  (let [[parent & other-parents] (get-in target [:fns owner :parent-ids])
        input (get-in target [:fns owner :input-type-fn-id])
        inherited (get-in target [:fns parent :input-type-fn-id])
        constraint (get-in target [:fns inherited :constraint])
        [edge & other-edges] (get-in target [:bindings owner])
        source (revisions/single-root-event root (get-in histories [:binding (:id edge)]))]
    (when (and parent input (empty? other-parents) source (empty? other-edges)
               (not (get-in stock [:fns owner])) (nil? (get-in target [:fns input :constraint]))
               (revisions/single-root-event root (input-events input))
               (= receipt/tag (first constraint)) (= 2 (count constraint)) (= 1 (count (second constraint)))
               (= constraint (get-in stock [:fns inherited :constraint]))
               (= "ref" (:expression-kind edge)) (= [] (:scope-path edge))
               (= (:id edge) (origins [[owner []] (:target-path edge)]))
               (same-writer-event? ctx source (revisions/single-root-event root (projected (:id edge))) edge)
               (every? (:reader-isolated? @timeline) [owner parent])
               (empty? (surface/public-free-entries owner graph)))
      (let [field (first (:target-path edge))
            [member & more] (filter #(= field (:slot-id %)) (get-in target [:members input]))
            revised (assoc-in constraint [1 0 2] (str (:id member)))
            default (when (and member (empty? more) (get-in target [:fields field :source-slot-id]))
                      (inherited-default ctx owner {:constraint revised} member (assoc member :input-default {:value nil})))]
        (when default
          (let [frame {:owner owner :input input :constraint revised :defaults (into {} [default])}
                a (checked-analysis (add-frame target frame) trusted owner)]
            (when (and (= :checked (:status a)) (empty? (get-in a [:public-input :root :fields])))
              frame)))))))


(defn- replay-closed-defaults
  [{:keys [target] :as ctx} plan trusted]
  (let [pairs (keep (fn [{:keys [id code] :as issue}]
                      (when (= :rename-projection-required code)
                        (when-let [frame (closed-inherited-default ctx trusted id)] [frame issue])))
                    (:exceptions plan))]
    (if (seq pairs) (install-support target plan (map first pairs) (map second pairs)) plan)))


(defn- align-installed-readers
  "Check historical callers against the same list operand dates that will
   be published. Later stages may add readers, so final alignment still runs."
  [{:keys [source]} plan _trusted]
  (revisions/align-list-projections source plan))


(defn- replay-inherited-annotation
  "Check the inherited package name only after the registry readers have
   their final addresses. This pass validates history without editing rows."
  [{:keys [target stock graph root histories projected origins] :as ctx} plan trusted]
  (let [owner (ids/fn-id "app.registry" :_pub-prev-version)
        [issue & more] (filter #(= owner (get-in target [:by-id (:id %) :fn-id])) (:exceptions plan))
        id (:id issue)
        row (get-in target [:by-id id])
        path (:target-path row)
        source (revisions/single-root-event root (get-in histories [:binding id]))
        event (revisions/single-root-event root (projected id))]
    (if (and (= :cross-reference-input (:code issue)) (empty? more)
             source event (= [(:slot-id source)] path) (= [] (:scope-path row))
             (= id (:binding-id source) (origins [[owner []] path]))
             (= owner (:fn-id source)) (false? (:value-present row)) (nil? (:expression-kind row))
             (same-writer-event? ctx source event row)
             (migration/same-edn? (contract stock owner) (contract target owner))
             (= :ordered (checked-inputs ctx graph target trusted owner))
             (when-let [closure (isolated-form-closure ctx owner)]
               (selector-replay/verified-previous? ctx plan trusted owner closure (:created-at event))))
      (update plan :exceptions #(filterv (complement #{issue}) %))
      plan)))


(defn- replay-declarations
  [{:keys [target] :as ctx} plan trusted]
  (let [owner #(case (:entity %) :fn (:id %) :binding (get-in target [:by-id (:id %) :fn-id]) nil)
        groups (group-by owner (:exceptions plan))
        pairs (keep (fn [[id issues]] (declaration-frame ctx trusted id issues)) (sort-by (comp str key) groups))]
    (if (seq pairs)
      (let [result (install-support target plan (map first pairs) (map second pairs))
            after (:target (installed-context ctx (:source ctx) result))]
        (if (and after (every? (fn [[{:keys [owner]}]]
                                 (migration/same-edn? (contract (:stock ctx) owner) (contract after owner))) pairs))
          result plan))
      plan)))


(defn- replay-completed-parents
  "A child can inherit the final input record only after the parent has
   its projections. Require a fully matched closure without speculative
   sibling frames, and verify both public surfaces in the installed graph."
  [{:keys [target stock graph] :as ctx} plan trusted]
  (let [proposal (fn [{:keys [entity code id] :as issue}]
                   (when (and (= [:fn :rename-projection-required] [entity code])
                              (nil? (get-in target [:fns id :lambda-params])))
                     (let [[parent & extra] (get-in target [:fns id :parent-ids])]
                       (when (and parent (empty? extra) (not (trusted parent)))
                         (when-let [frame (missing-projections ctx id)]
                           (let [trial (add-frame target frame)]
                             (when (and (seq (:members frame))
                                        (migration/same-edn? (contract stock id) (contract trial id))
                                        (matched-closure trial (partial same-nested-call? stock trial) id)
                                        (= :ordered (checked-inputs ctx graph trial trusted id)
                                           (checked-inputs ctx graph trial trusted parent)))
                               [frame issue])))))))
        pairs (keep proposal (:exceptions plan))]
    (install-support target plan (map first pairs) (map second pairs))))


(defn- replay-record-update
  [id recover expected {:keys [target graph timeline installed original source] :as ctx} plan trusted]
  (let [issues (filter #(and (= :cross-reference-input (:code %))
                             (= id (get-in target [:by-id (:id %) :fn-id]))) (:exceptions plan))]
    (or (when (and (= expected (count issues)) (installed id) (migration/same-edn? (installed id) (original id)))
          (when-let [closure (matched-closure target #(or (not (get-in graph [:fn-map %]))
                                                          ((:reader-isolated? @timeline) %)) id)]
            (let [ops (assoc (package-operations trusted ctx)
                             :steps #(route-steps ctx % [] false false)
                             :emit projected-item-version :stamp route-stamp :cuts (revisions/closure-cuts ctx closure))]
              (when-let [frame (recover ctx ops)]
                (when (and (every? member? (:members frame))
                           (= (set (map :id issues)) (set (map :input-binding-id (or (vals (:births frame)) (:events frame))))))
                  (let [result (install-support target plan [frame] issues)
                        actual (installed-context ctx source result)]
                    (when (and actual (= :ordered (checked-inputs actual graph (:target actual) trusted id)))
                      result)))))))
        plan)))


(defn- replay-record-route
  [{:keys [target graph timeline] :as ctx} plan trusted]
  (let [ctx (with-reader-history ctx)
        isolated? #(or (not (get-in graph [:fn-map %])) ((:reader-isolated? @timeline) %))]
    (record-updates/installed-route ctx plan
                                    (assoc (package-operations trusted ctx) :emit projected-item-version
                                           :closure (partial matched-closure target isolated?)))))


(defn- fallback-reader?
  "The original named writer can occupy get/default while the only
   physical reader is coalesce/default. Prove the reader at each cut."
  [graph owner writer slot]
  (let [row (get-in graph [:binding-by-fn-slot [owner (:slot-id writer)]])
        trace (if (:value-present row)
                (routes/literal-reader-index graph owner row)
                (routes/reference-reader-index graph owner row {}))
        [[origin sites] & others] (seq (:readers-by-origin trace))
        [site & extra] sites]
    (and (= (:id row) (:binding-id writer) (:binding-id origin))
         (= [(ids/fn-id "core.logic" :coalesce)] (get-in graph [:fn-map owner :parent-ids]))
         (:complete? trace) site (empty? others) (empty? extra)
         (= [owner slot :default [] [] nil] (mapv site [:fn-id :slot-id :name :uses :callbacks :item-id])))))


(defn- fallback-frame
  [{:keys [histories root projected graph origins target list-paths timeline] :as ctx} trusted owner id closure]
  (let [source (ids/slot-id (ids/fn-id "core.collections" :get) :default)
        slot (ids/slot-id (ids/fn-id "core.logic" :coalesce) :default)
        versions (sort-by :created-at (get-in histories [:binding id]))
        birth (first versions)
        events (sort-by :created-at (projected id))
        row (get-in target [:by-id id])
        cuts (when birth (subseq (revisions/closure-cuts ctx closure) >= (:created-at birth)))]
    (when (and (seq cuts) (= (mapv :created-at versions) (vec (distinct (map :created-at versions))))
               (every? (set cuts) (map :created-at versions))
               (= [owner [] [source] "ref"] (mapv row [:fn-id :scope-path :target-path :expression-kind]))
               (= id (origins [[owner []] [source]])) (not (origins [[owner []] [slot]]))
               (every? #(and (= [owner id source] (mapv % [:fn-id :binding-id :slot-id]))
                             (revisions/single-root-event root [%])) versions)
               (migration/same-edn? (map #(migration/path-binding {} % true) versions) events)
               (every? #(fallback-reader? ((:graph @timeline) %) owner birth slot)
                       cuts))
      (let [frame {:owner owner :input (get-in target [:fns owner :input-type-fn-id])
                   :edits {id {:target-path [slot]}}}
            trial (add-frame target frame)
            labels (public/installed-readers trial graph owner trusted @list-paths)
            support (assoc frame :routes labels)
            steps (route-steps ctx labels [(last events)] false false)]
        (when (and (shared-label-frame? graph owner {:owner owner :routes labels})
                   (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) (vals steps))
                   (not-any? #(or (projected (:id %)) (origins [[owner (:scope-path %)] (:target-path %)])) labels))
          (let [activation (last (sort-by (juxt :created-at :id) (conj (vals steps) (last events))))
                active (drop-while #(neg? (compare % (:created-at activation))) cuts)]
            (when (and (= (:created-at activation) (first active))
                       (every? #(= (set labels)
                                   (set (public/installed-readers trial ((:graph @timeline) %) owner trusted @list-paths)))
                               active))
              (assoc support :events [activation] :steps steps))))))))


(defn- replay-fallbacks
  [{:keys [installed original target graph timeline source] :as ctx} plan trusted]
  (let [isolated? #(or (not (get-in graph [:fn-map %])) ((:reader-isolated? @timeline) %))
        candidates (for [{:keys [id code] :as issue} (:exceptions plan)
                         :let [owner (get-in target [:by-id id :fn-id])]
                         :when (and (= :cross-reference-input code)
                                    (= [(ids/fn-id "core.logic" :coalesce)] (get-in target [:fns owner :parent-ids]))
                                    (installed owner) (migration/same-edn? (installed owner) (original owner)))
                         :let [closure (matched-closure target isolated? owner)
                               frame (when closure (fallback-frame ctx trusted owner id closure))]
                         :when frame]
                     [issue frame])]
    (or (when (seq candidates)
          (let [result (install-support target plan (mapv second candidates) (mapv first candidates))]
            (when-let [actual (installed-context ctx source result)]
              (when (every? #(= :ordered (checked-inputs actual graph (:target actual) trusted (:owner (second %)))) candidates)
                result))))
        plan)))


(defn- replay-with-reader-history
  [replay ctx plan trusted]
  (replay-package-row replay (with-reader-history ctx) plan trusted))


(defn- replay-http-execution
  [{:keys [target histories] :as ctx} plan trusted]
  (let [current (with-reader-history ctx)]
    (validation-inputs/installed-http current plan
                                      (assoc (package-operations trusted current)
                                             :family (partial matched-closure target (constantly true))
                                             :switched (into {} (keep (partial switched-operand current)) (:item histories))))))


(defn- replay-execution-route
  [{:keys [target] :as ctx} plan trusted]
  (let [current (with-reader-history ctx)]
    (validation-inputs/installed-execution-route current plan
                                                 (assoc (package-operations trusted current) :family (partial matched-closure target (constantly true))))))


(defn- verify-branch-command
  [{:keys [source graph stock] :as ctx} trusted trial
   {{caller :fn-id owner :ref-fn-id writer :id} :source :keys [scope activation] :as proposal}]
  (when-let [{:keys [target projected origins] :as current} (installed-context ctx source trial)]
    (let [[issue & others] (filter #(and (= :cross-reference-input (:code %))
                                         (= caller (get-in target [:by-id (:id %) :fn-id]))) (:exceptions trial))
          [row & extra] (remove (comp (:by-id target) :id) (get-in stock [:bindings caller]))
          {:keys [id target-path]} row
          path (conj scope writer)
          address [[caller path] target-path]]
      (when (and issue (empty? others) row (empty? extra)
                 (= [caller path "value" true nil] (mapv row [:fn-id :scope-path :expression-kind :value-present :value]))
                 (= ["request"] (mapv #(get-in target [:fields % :name]) target-path))
                 (not (origins address)) (not (projected id))
                 (= {:names [] :accepted #{}} (surface/surface-names caller graph)))
        (when-let [literal (method-readers/literal-frame current caller (:id issue) proposal)]
          (let [positioned (add-frame target literal)
                analysis (checked-analysis positioned trusted caller)
                fields (filter #(= :input-field (:kind %)) (vals (get-in analysis [:public-input :routes])))
                default {:owner caller :routes [row] :adapter-stamps {id activation}}]
            (when (= [[:request :any false true address]]
                     (mapv #(mapv % [:name :type :required-now? :whole-bindable? :address]) fields))
              (let [result (install-support target trial [literal default] [issue])]
                (when-let [final (installed-context ctx source result)]
                  (when (every? #(= :ordered (checked-inputs final graph (:target final) trusted %)) [owner caller])
                    result))))))))))


(defn- replay-branch-command
  [{:keys [target] :as ctx} plan trusted]
  (let [current (with-reader-history ctx)]
    (or (callback-maps/install-branch-command current plan trusted (partial matched-closure target (constantly true))
                                              (partial verify-branch-command current trusted))
        plan)))


(defn- mounted-execution-query
  [{:keys [graph source] :as ctx} trusted trial
   {{caller :fn-id owner :ref-fn-id writer :id} :source :keys [scope activation direct-relays]}]
  (when-let [{:keys [target projected origins]} (installed-context ctx source trial)]
    (let [prefix (conj scope writer)
          frame (validation-inputs/request-defaults caller prefix direct-relays activation)
          address (juxt (juxt :fn-id :scope-path) :target-path)
          analysis (checked-analysis target trusted caller)
          ports (filter #(= :input-field (:kind %)) (vals (get-in analysis [:public-input :routes])))]
      (when (and (seq ports) (= (count ports) (count (:routes frame)))
                 (= (set (map :address ports)) (set (map address (:routes frame))))
                 (every? #(and (= [:request false true] (mapv % [:name :required-now? :whole-bindable?]))
                               (types/subtype? :null (:type %))) ports)
                 (not-any? #(or (projected (:id %)) (origins (address %))) (:routes frame)))
        (let [after (add-frame target frame)]
          (when (every? #(= :ordered (checked-inputs ctx graph after trusted %)) [caller owner])
            (install-support target trial [frame] [])))))))


(defn- replay-execution-query
  [{:keys [graph target installed original] :as ctx} plan trusted]
  (let [caller (ids/fn-id "app.routes" :api-executions-list)
        owner (ids/fn-id "app.execution" :list-executions-handler)
        [writer & extra] (filter #(= owner (:ref-fn-id %)) (get-in graph [:bindings-by-fn caller]))]
    (or
      (when (and writer (empty? extra)
                 (some #(= [:cross-reference-input (:id writer)] ((juxt :code :id) %)) (:exceptions plan))
                 (= {:names [] :accepted #{}} (surface/surface-names caller graph))
                 (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) [caller owner]))
        (let [current (with-reader-history ctx)
              entries (surface/public-free-entries owner graph)
              labels (public/supplied-labels owner entries (checked-analysis target trusted owner) graph @(:list-paths current))
              nodes (matched-closure target (constantly true) caller)]
          (when (seq labels)
            (when-let [[trial proposal] (callback-maps/install-execution-query current plan trusted writer nodes labels)]
              (mounted-execution-query current trusted trial proposal)))))
      plan)))


(defn- replay-method-inputs
  [ctx plan trusted]
  (reduce (fn [current [replay panel]]
            (let [base (if (identical? current plan) ctx (installed-context ctx (:source ctx) current))
                  c (with-reader-history base)
                  ops (assoc (package-operations trusted c)
                             :family (partial matched-closure (:target c) (constantly true)))]
              (replay c current ops panel)))
          plan (concat (map #(vector editor-queries/replay %) editor-queries/panels)
                       [[method-captures/replay-form-action [:entity-create :create-entity-handler]]
                        [method-captures/replay-form-action [:entity-update :update-entity-handler]]
                        [method-captures/replay-delete-action [:entity-delete :delete-entity-handler]]])))


(defn- replay-secret-commands
  [{:keys [graph target] :as ctx} plan trusted]
  (let [current (with-reader-history ctx)
        ops (assoc (package-operations trusted current)
                   :family (partial matched-closure target (constantly true))
                   :checked? #(= :captured (checked-inputs %1 graph (:target %1) trusted %2)))
        result (secret-commands/installed current plan ops)
        after (if (identical? plan result) current ((:resolve-plan ops) result))]
    (reduce (fn [plan operation]
              (let [current (if (identical? plan result) after ((:resolve-plan ops) plan))
                    operations (assoc ops :family (partial matched-closure (:target current) (constantly true)))]
                (callback-maps/replay-secret-route current plan operations operation)))
            result [:rotate :delete])))


(defn- replay-inspector
  [{:keys [target graph timeline] :as ctx} plan trusted]
  (let [ctx (with-reader-history ctx)
        isolated? #(or (not (get-in graph [:fn-map %])) ((:reader-isolated? @timeline) %))]
    (inspector/replay ctx plan (assoc (package-operations trusted ctx)
                                      :closure (partial matched-closure target isolated?)
                                      :member? member? :copied (partial copied-port-event ctx)))))


(defn- reader-activation
  "Install the shared input atomically when its final path exists.
   A later change to the closure needs separate historical evidence."
  [birth steps routes events]
  (let [stamps (map (partial route-stamp [birth] steps {}) routes)
        last-path (last (sort-by (juxt :created-at :id) stamps))
        latest (last (sort-by (juxt :created-at :id) (conj events last-path)))
        revision (juxt :branch-id :change-id :change-revision)]
    (when (and (every? #(= (revision last-path) (revision %)) stamps)
               (or (= (:created-at latest) (:created-at last-path))
                   (and (uuid? (:change-id latest)) (= (revision latest) (revision last-path)))))
      latest)))


(defn- installed-reader-frame
  [{:keys [graph target histories root projected origins list-paths] :as ctx} trusted isolated? id]
  (when-let [birth (revisions/single-root-event root (get-in histories [:fn id]))]
    (when-let [closure (matched-closure target isolated? id)]
      (let [routes (public/installed-readers target graph id trusted @list-paths)
            frame {:owner id :input (get-in target [:fns id :input-type-fn-id]) :routes routes}]
        (when (and (shared-label-frame? graph id frame)
                   (not-any? #(or (projected (:id %)) (origins [[id (:scope-path %)] (:target-path %)])) routes))
          (let [steps (route-steps ctx routes [birth] false false)]
            (when (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) (vals steps))
              (when-let [stamp (reader-activation birth steps routes (revisions/closure-events ctx closure))]
                (assoc frame :events [stamp] :steps steps)))))))))


(defn- reader-contract?
  [graph id analysis]
  (let [entries (surface/public-free-entries id graph)
        fields (get-in analysis [:public-input :root :fields])]
    (and (= (mapv :ext-name entries) (mapv :name fields))
         (every? (fn [[entry field]] (or (not (:optional? entry)) (false? (:required-now? field))))
                 (map vector entries fields)))))


(defn- inherited-error-fields
  [{:keys [installed original target stock root member-events input-events] :as ctx} owner]
  (let [[parent & extra] (get-in target [:fns owner :parent-ids])
        input (get-in target [:fns owner :input-type-fn-id])
        base (get-in target [:fns parent :input-type-fn-id])
        fields (filter :source-slot-id (nth (installed parent) 2 nil))
        members (get-in target [:members input])
        constraint (precision ctx (get-in target [:fns owner]) (get-in target [:fns input]) (get-in stock [:fns input]))
        defaults (into {} (keep (fn [{:keys [id]}]
                                  (let [lookup #(first (filter (fn [m] (= id (:slot-id m))) %))
                                        prior (lookup (get-in target [:members base]))
                                        child (lookup members)
                                        source (revisions/single-root-event root (member-events (:id prior)))
                                        event (revisions/single-root-event root (member-events (:id child)))]
                                    (when (and child source event (nil? (:input-default child)) (nil? (:input-default event))
                                               (= (:position prior) (:position child))
                                               (= {:value nil} (:input-default prior) (:input-default source)))
                                      [(:id child) {:input-default (:input-default prior)}])))) fields)]
    (when (and parent (empty? extra) (installed-alias-parent? ctx parent)
               (installed owner) (migration/same-edn? (installed owner) (original owner))
               (original-events ctx (installed owner) nil)
               (revisions/single-root-event root (input-events input))
               (= 2 (count fields) (count defaults)) constraint
               (= #{0 1 2} (set (map :position members)))
               (every? #(alias-read? (get-in target [:bindings parent]) %) fields))
      {:owner owner :input input :defaults defaults :constraint constraint})))


(defn- replay-preview-errors
  [{:keys [graph timeline target] :as ctx} plan trusted]
  (let [isolated? #(or (not (get-in graph [:fn-map %])) ((:reader-isolated? @timeline) %))]
    (preview-errors/replay ctx plan (assoc (package-operations trusted ctx)
                                           :closure (partial matched-closure target isolated?)
                                           :inherited inherited-error-fields))))


(defn- declared-readers
  [{:keys [target stock input-events histories root member-events] :as ctx} owner rows]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        birth (revisions/single-root-event root (get-in histories [:fn owner]))
        steps (route-steps ctx rows [birth] false false)
        constraint (precision ctx (get-in target [:fns owner]) (get-in target [:fns input]) (get-in stock [:fns input]))
        members (group-by :slot-id (get-in target [:members input]))]
    (when (and birth (revisions/single-root-event root (input-events input))
               (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) (vals steps)))
      (let [stamp (reader-activation birth steps rows [])
            available? (fn [port]
                         (let [[member & more] (members port)
                               event (revisions/single-root-event root (member-events (:id member)))]
                           (and member (empty? more) event
                                (not (pos? (compare (:created-at event) (:created-at stamp)))))))]
        (when (and stamp (every? available? (distinct (map (comp first :projection-path) rows))))
          {:owner owner :input input :routes rows :events [stamp] :steps steps :constraint constraint})))))


(defn- replay-declared-readers
  [ctx plan trusted]
  (action-frames/declared ctx plan (package-operations trusted ctx) (partial declared-readers ctx)))


(defn- replay-recent-failures
  [ctx plan trusted]
  (recent-failures/installed ctx plan (assoc (package-operations trusted ctx) :operations (partial package-operations trusted))))


(defn- replay-component-defaults
  [{:keys [graph target timeline] :as ctx} plan trusted]
  (let [isolated? (fn [id] (or (not (get-in graph [:fn-map id])) ((:reader-isolated? @timeline) id)))]
    (component-update/component-defaults ctx plan (assoc (package-operations trusted ctx)
                                                         :closure (partial matched-closure target isolated?)))))


(defn- replay-installed-readers
  [{:keys [stock target graph installed original timeline] :as ctx} plan trusted]
  (let [pending (into #{} (map #(if (= :fn (:entity %)) (:id %) (get-in target [:by-id (:id %) :fn-id])))
                      (:exceptions plan))
        isolated? (fn [id] (or (not (get-in graph [:fn-map id])) ((:reader-isolated? @timeline) id)))
        ;; The package suggests candidates only. Resolve addresses, types
        ;; and the public signature independently from the local graph.
        candidates (for [[id bindings] (:bindings stock)
                         :when (and (some #(and (:public-root %) (= "projection" (:expression-kind %))) bindings)
                                    (not (pending id)) (installed id) (migration/same-edn? (installed id) (original id))
                                    (nil? (get-in target [:fns id :lambda-params]))
                                    (not-any? #(or (:public-root %) (seq (:scope-path %))) (get-in target [:bindings id])))]
                     id)
        support (keep (partial installed-reader-frame ctx trusted isolated?) (sort candidates))
        trial (reduce add-frame target support)
        verified (filter (fn [{:keys [owner]}]
                           (= :ordered (checked-inputs (assoc ctx :accept-analysis? (partial reader-contract? graph owner))
                                                       graph trial trusted owner))) support)]
    (install-support target plan verified [])))


(defn- replay-form-records
  [ctx live plan trusted]
  (let [records (form-records/replay-installed ctx live plan trusted form-captures/unary-reference-claims
                                               (partial installed-record-inputs ctx trusted))
        resolve-records (fn [current previous native]
                          (form-resolver/replay-installed current previous native apply-writer-edits
                                                          (partial resolver-contracts? (:stock ctx))))
        stages (cond->> [replay-selectors replay-branch replay-renderers replay-union replay-nullable-types replay-inherited-writers replay-reordered replay-forwarded replay-headers replay-writers replay-filters replay-inherited-conditions replay-refinements replay-operand-readers replay-inherited-literals replay-journals replay-validations (partial replay-mounted-callbacks false) replay-forwarded-members replay-secret-handlers replay-exports replay-query-parser replay-native-references replay-condition-labels (partial replay-request-readers false) (partial replay-request-readers true) replay-shared-requests replay-representations replay-rendered-literals paired-lists/installed-csv (partial replay-package-row paired-lists/installed-table) replay-usage usage-rollups/installed-failures replay-version-inputs replay-provenance replay-normalizer replay-html-page replay-html-routes replay-tag-inputs replay-method-readers (partial replay-reference-group :indexes) (partial replay-reference-group :filters) (partial replay-reference-group :getters) replay-closed-aliases replay-reference-ports replay-search replay-index-rows replay-equality-captures replay-filtered-collections replay-collection-history replay-declared-aliases replay-constant-readers replay-inherited-targets replay-usage-rows (partial replay-usage-lookup usage-rows/lookup) (partial replay-usage-lookup usage-rows/deletion) replay-resolver-requests replay-inherited-requests replay-form-parser replay-form-dispatch replay-form-validations replay-update-writers replay-update-result (partial replay-write-family "create") (partial replay-write-family "update") replay-entity-processes replay-action-handlers replay-inheritance-parsers replay-inheritance-command replay-command-requests replay-inheritance-presentation replay-inheritance-operations replay-inheritance-intent replay-cdn-script (partial replay-package-row registry-versions/replay-installed) (partial replay-package-row registry-versions/replay-fork) replay-record-renderer replay-form-builder replay-declarations (partial replay-package-row conditional-requests/replay) replay-requests (partial replay-mounted-callbacks true) (partial replay-package-row branch-overrides/replay) (partial replay-package-row marketplace-readers/replay) (partial replay-package-row marketplace-items/replay) replay-view-inputs replay-menu (partial replay-package-row conditional-requests/replay-storage) replay-dependency-inputs replay-install-receipts replay-namespace-path replay-router-inputs replay-branch-popover replay-execution-results replay-registry-comparisons (partial replay-registry-callers publication/parent) (partial replay-registry-callers forks/fork) replay-registry-export (partial replay-registry-input registry-pull/pull) (partial replay-registry-input registry-pull/upload) replay-service-indexes (partial replay-package-row service-popover/installed-instances) (partial replay-package-row service-popover/installed-labels) replay-service-body replay-service-route (partial replay-package-row nested-aliases/callbacks) replay-execution-list replay-validation replay-execute-tool replay-parsed-record replay-completed-parents replay-unary-methods (partial replay-package-row method-captures/replay) (partial replay-record-update record-updates/validation record-updates/installed 1) (partial replay-record-update record-updates/process record-updates/installed-process 2) replay-record-route replay-fallbacks replay-inspector (partial replay-package-row inspector-lint/installed) (partial replay-with-reader-history inspector-actions/replay) (partial replay-with-reader-history inspector-actions/replay-status) (partial replay-package-row bound-predicates/replay) (partial replay-with-reader-history feedback-inputs/replay) (partial replay-with-reader-history delete-guards/installed) replay-declared-readers replay-preview-errors (partial replay-with-reader-history contact/installed) (partial replay-with-reader-history component-update/replay) replay-component-defaults replay-recent-failures (partial replay-package-row registry-versions/replay-materialization) (partial replay-package-row registry-versions/replay-installed-pin) (partial replay-with-reader-history registry-update-inputs/replay) (partial replay-with-reader-history registry-update-inputs/replay-json-handler) (partial replay-with-reader-history registry-update-inputs/replay-expansion) (partial replay-with-reader-history registry-remote/installed) (partial replay-with-reader-history registry-remote/installed-mirror) (partial replay-with-reader-history install-worklist/installed) (partial replay-with-reader-history install-worklist/installed-json) replay-mounted-literals (partial replay-with-reader-history method-queries/installed) (partial replay-with-reader-history inline-secret/installed-shape) (partial replay-with-reader-history method-captures/mount-requests) (partial replay-with-reader-history transport/installed-wrapper) (partial replay-with-reader-history transport/installed-cache) (partial replay-with-reader-history server-handlers/installed-chain) (partial replay-with-reader-history http-inputs/installed-application) (partial replay-with-reader-history http-inputs/installed-optional) (partial replay-with-reader-history attempts/installed-annotations) (partial replay-with-reader-history layout-pipeline/installed-stages) (partial replay-with-reader-history ambient-methods/installed-method) (partial replay-with-reader-history ambient-methods/installed-preview) (partial replay-with-reader-history method-readers/installed-renderers) (partial replay-with-reader-history preview-cards/installed-card) (partial replay-with-reader-history preview-pages/installed) (partial replay-with-reader-history mismatch/installed) (partial replay-with-reader-history mismatch/installed-handler) (partial replay-with-reader-history inspector-lint/installed-detail) (partial replay-with-reader-history inherited-writers/installed-labels) (partial replay-with-reader-history inherited-writers/installed-responses) (partial replay-with-reader-history mcp-upsert/installed) (partial replay-with-reader-history inspector-lint/installed-lint-request) (partial replay-with-reader-history cards/installed-literals) (partial replay-with-reader-history inherited-writers/installed-aliases) (partial replay-with-reader-history value-form/installed) (partial replay-with-reader-history collections/installed-version-readers) (partial replay-with-reader-history delete-guards/installed-process) replay-installed-readers replay-closed-defaults align-installed-readers replay-inherited-annotation (partial replay-with-reader-history native-readers/installed) (partial replay-with-reader-history components/installed-envelope) (partial replay-with-reader-history inherited-writers/installed-optionals) (partial replay-with-reader-history ambient-methods/installed-captured-default) (partial replay-with-reader-history retry/installed) (partial replay-with-reader-history public/installed-wrappers) (partial replay-with-reader-history public/installed-item-readers) (partial replay-with-reader-history execution-history/installed) (partial replay-with-reader-history theme-create/installed-create) (partial replay-with-reader-history type-picker/installed) (partial replay-with-reader-history type-picker/installed-explanation) (partial replay-with-reader-history service-indexes/installed-resolver) (partial replay-with-reader-history forks/installed-handler) (partial replay-with-reader-history panels/installed) (partial replay-with-reader-history inspector-lint/installed-usages) (partial replay-with-reader-history inspector-lint/installed-test-reader) (partial replay-with-reader-history view-save/installed) (partial replay-with-reader-history view-members/installed-explorer) (partial replay-with-reader-history editor-page/installed) (partial replay-with-reader-history value-form/installed-builder) (partial replay-with-reader-history inline-secret/installed-list) (partial replay-with-reader-history inherited-writers/installed-examples) (partial replay-with-reader-history public/installed-filter-request) (partial replay-with-reader-history public/installed-local-install) replay-http-execution replay-execution-route replay-branch-command replay-execution-query replay-method-inputs replay-secret-commands (partial replay-with-reader-history mcp-diff/installed) (partial replay-with-reader-history mcp-route/installed) (partial replay-with-reader-history stylesheet/installed) (partial replay-with-reader-history server-handlers/installed-requests) (partial replay-with-reader-history child-writers/installed)
                         ;; Check the mounted preview against the final set of
                         ;; inherited defaults and callback readers.
                         (partial replay-with-reader-history preview-route/installed)]
                 (not (identical? plan records)) (cons resolve-records))]
    (loop [current (installed-context ctx (:source ctx) records)
           previous records
           [stage & remaining] stages]
      (if (and current stage)
        (let [result (stage current previous trusted)]
          (recur (if (or (empty? remaining) (identical? result previous))
                   current
                   (installed-context ctx (:source ctx) result))
                 result remaining))
        previous))))


(defn replay
  "Reconcile routes, memberships and generated input type receipts. Never import a package value, executable
   reference, version stamp, ownership record or replacement definition."
  [source plan trusted & [concat-operand]]
  (if-let [live (when (and *reference* (next (:branch source))) (revisions/live-root source))]
    (let [root (:id (first (remove :base-branch-id (:branch source))))
          {:keys [before image]} *reference*
          graph (assoc (lookups/build-lookups {:fns (:fn live) :slots (:slot live) :fn-slots (:fn-slot live)
                                               :bindings (:binding live) :list-items (:binding-list-item live)})
                       :namespace-paths (path/path-map (:ns source)))
          fixed (delay (revisions/fixed-reader-family source root))
          stock (ordinary/index-target image {})
          checked (selection/installed-index source plan trusted root fixed stock)
          prepared (:plan checked plan)]
      (if-let [resolved (revisions/structured-root source prepared root)]
        (let [target (ordinary/index-target resolved {})
              lists (delay (let [ids (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))]
                             (merge (scoped/list-uses source (:by-id target) ids root)
                                    (scoped/historical-list-uses source (:by-id target) ids root))))
              ctx {:source source :graph graph :concat-operand concat-operand :timeline (delay (revisions/root-reader-timeline source root))
                   :fixed fixed :checked-annotation (:annotation checked) :list-paths lists
                   :versioned (set (map :fn-id (concat (:fn-version source) (:binding-version source) (:fn-slot-version source))))
                   :target target :stock stock
                   :original (local-frames before (:ns before)) :installed (local-frames live (:ns source))
                   :memberships (get-in prepared [:mapping :memberships])
                   :origins (get-in prepared [:mapping :binding-origins])
                   :member-events (group-by :fn-slot-id (get-in prepared [:additions :fn-slot-version]))
                   :input-events (group-by :fn-id (get-in prepared [:additions :fn-version]))
                   :root root :projected (group-by :input-binding-id (get-in prepared [:additions :input-binding-version]))
                   :histories {:fn (group-by :fn-id (:fn-version source))
                               :fn-slot (group-by :fn-slot-id (:fn-slot-version source))
                               :binding (group-by :binding-id (:binding-version source))
                               :item (group-by :item-id (:binding-list-item-version source))}}
              verify (fn [id row]
                       (let [trial (-> target
                                       (assoc-in [:fns (:id row)] row)
                                       (assoc-in [:fns id :return-type-fn-id] (:id row)))]
                         (and (migration/same-edn? (payload row) (payload (get-in ctx [:stock :fns (:id row)])))
                              (migration/same-edn? (contract (:stock ctx) id) (contract trial id))
                              (= :ordered (input-match graph trial trusted id nil)))))
              restored (native-returns/replay source ctx prepared trusted verify)
              ctx (if (identical? prepared restored)
                    ctx
                    (assoc ctx :target (ordinary/index-target (revisions/structured-root source restored root) {})))
              [aligned restored] (release-aliases (comparison-context ctx source) restored trusted)
              patched (replay-frames aligned
                                     (cond-> restored
                                       (not (identical? plan restored)) (assoc-in [:mapping :package-reference] (:pins *reference*)))
                                     graph trusted)]
          ;; Only committed parent repairs may supply defaults to their copies.
          (if-let [after (revisions/structured-root source patched root)]
            (let [current (assoc ctx :target (ordinary/index-target after {})
                                 :member-events (group-by :fn-slot-id (get-in patched [:additions :fn-slot-version]))
                                 :input-events (group-by :fn-id (get-in patched [:additions :fn-version])))
                  inherited (restore-inherited-defaults current patched)]
              (replay-form-records aligned live
                                   (replay-receivers (assoc aligned :target (:target current)) source inherited trusted)
                                   trusted))
            patched))
        plan))
    plan))
