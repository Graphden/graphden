(ns graphden.packages.registry-module
  "Closed V2 compositions in a versioned registry namespace. Source contains
   no storage identities. The module reader derives declarations, input
   descriptors, local references and list constructors as one unit."
  (:require
    [clojure.string :as str]
    [graphden.crud.structured-run :as run]
    [graphden.input.access :as access]
    [graphden.input.authoring-principal :as principal]
    [graphden.input.authority :as authority]
    [graphden.input.migration :as migration]
    [graphden.input.read-view :as view]
    [graphden.input.rows :as rows]
    [graphden.input.stock-source :as stock]
    [graphden.input.storage :as inputs]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.wire :as wire]
    [graphden.packages.structured-graph-codec :as codec]
    [graphden.packages.structured-module :as module]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tenancy]
    [graphden.util.ns-path :as ns-path]
    [graphden.versioning.storage.core :as vs]))


(defn- reject!
  [code]
  (throw (ex-info "Cannot materialize registry module" {:type :package-error/structured-bundle :code code})))


(defn- relocate-form
  "Relocate reference expressions only. A keyword inside a literal is data."
  [original destination names form]
  (when-not (and (vector? form) (= 2 (count form))) (reject! :unsupported-binding))
  (let [[tag operand] form]
    (case tag
      :value form
      :project form
      :ref (do
             (when-not (and (qualified-keyword? operand) (= original (namespace operand))
                            (names (keyword (name operand))))
               (reject! :unknown-reference))
             [:ref (keyword destination (name operand))])
      :list-builder
      (do
        (when-not (and (map? operand) (vector? (:items operand))) (reject! :unsupported-binding))
        [tag (update operand :items #(mapv (partial relocate-form original destination names) %))])
      (reject! :unsupported-binding))))


(defn- declaration
  [original destination names {:keys [name parent input bind input-format] :as entry}]
  ;; PostgreSQL JSONB cannot represent vector keys. The wire is an ordered
  ;; sequence of pairs. Detect duplicates before turning it into EDN.
  (when-not (and (= 2 input-format) (= original (:namespace entry)) (simple-keyword? name)
                 (qualified-keyword? parent) (map? input) (vector? bind)
                 (every? #(and (vector? %) (= 2 (count %))) bind)
                 (= (count bind) (count (set (map first bind))))
                 (every? #{:namespace :name :input-format :description :parent :input :bind :alias-sources :alias-order :shared-order :lambda-params} (keys entry)))
    (reject! :unsupported-declaration))
  (assoc (dissoc entry :namespace :input-format)
         :bind (into {} (map (fn [[path form]] [path (relocate-form original destination names form)])) bind)))


(defrecord RegistryModule
  [entries])


(defn registry-source
  [entries relocate]
  (let [original (:namespace (first entries))
        destination (if (and (string? original) relocate) (relocate original) original)
        names (set (map :name entries))]
    (when-not (and (vector? entries) (seq entries) (= (count names) (count entries))
                   (string? original) (string? destination)
                   (or (nil? relocate) (not= original destination))
                   (every? (complement str/blank?) (str/split original #"\." -1))
                   (every? (complement str/blank?) (str/split destination #"\." -1)))
      (reject! :mixed-registry-bundle))
    (map->RegistryModule {:namespace destination :entries (mapv (partial declaration original destination names) entries)})))


(defn module?
  [source]
  (instance? RegistryModule source))


(defn- read-module
  [ctx storage {path :namespace :keys [entries]} ns-id]
  (let [aliases (mapcat (comp vals :alias-sources) entries)
        references (concat (map :parent entries) (filter qualified-keyword? (map :type aliases)))
        dependencies (into {} (map (fn [ref] [ref (ids/fn-id (namespace ref) ref)])) references)
        catalog (or (:stock-source ctx) (:stock-application-source ctx))
        base (update (view/collect-roots storage (vals dependencies) (tenancy/browser-source-policy storage)) :bindings #(update-vals % rows/normalize))
        _ (stock/verify-authorized! catalog base)
        _ (doseq [id (vals dependencies)]
            (when-not (owned/owned-fn-id? id) (reject! :unknown-parent))
            (when-let [guard (:execute-guard ctx)] (guard ctx id)))
        data {:namespace path :input-format 2 :fns entries}
        text (pr-str (wire/encode-unreadable-kws data))
        pin {:namespace path :namespace-id ns-id :sha256 (ids/digest-hex "SHA-256" text)}
        parsed (module/parse-derived base dependencies (String/.getBytes text java.nio.charset.StandardCharsets/UTF_8) pin)
        groups (group-by :kind (:records parsed))
        functions (mapv :id (:fn groups))]
    (when-not (and (every? #{:fn :fn-slot :slot :input-binding} (keys groups))
                   (every? #(contains? (:fns base) %) (:external-ids parsed))
                   (not-any? owned/owned-fn-id? functions)
                   (every? (fn [[_ rows]] (= (count rows) (count (set (map :id rows))))) groups))
      (reject! :unsupported-module))
    groups))


(defn- check-compiled!
  [ctx frozen roots]
  (let [graph (update frozen :bindings #(group-by :fn-id (vals %)))]
    (doseq [root roots]
      (when-not (= :checked (:status (run/compiled-analysis ctx (view/collect-frozen root graph) root)))
        (reject! :invalid-module)))))


(defn- row-data
  [row]
  (dissoc row :kind :org-id))


(defn- semantic-row
  [kind row]
  (let [data (dissoc (row-data row) :author-id :author-label)]
    (into {} (remove (comp nil? val))
          (if (= kind :input-binding) (rows/normalize data) data))))


(defn- matches?
  [ctx storage groups]
  (let [roots (mapv :id (filter :name (:fn groups)))
        frozen (view/collect-roots storage roots (tenancy/browser-source-policy storage))
        owners (set (map :id (:fn groups)))
        members (mapcat #(get-in frozen [:members %]) owners)
        bindings (filter #(owners (:fn-id %)) (vals (:bindings frozen)))
        actual {:fn (:fns frozen) :slot (:fields frozen)
                :fn-slot (into {} (map (juxt :id identity)) members)
                :input-binding (:bindings frozen)}]
    (check-compiled! ctx frozen roots)
    (and (= (count members) (count (:fn-slot groups)))
         (= (count bindings) (count (:input-binding groups)))
         (every? (fn [[kind expected]]
                   (every? (fn [item]
                             (let [row (row-data item)
                                   current (get-in actual [kind (:id row)])]
                               (and current (migration/same-edn? (semantic-row kind row)
                                                                 (semantic-row kind current)))))
                           expected))
                 groups))))


(defn facts
  [ctx storage {path :namespace :keys [entries] :as source}]
  (let [ids (mapv #(ids/fn-id path (:name %)) entries)
        owners (sp/read-entities storage :fn ids)
        ns-id (:namespace-id (get owners (first ids)))]
    {:expected (count ids) :present (count owners) :body-required true
     :body-present (boolean (and (= (count ids) (count owners))
                                 (= path (get (ns-path/path-map (sp/query-entities storage :ns {})) ns-id))
                                 (matches? ctx storage (read-module ctx storage source ns-id))))}))


(defn- create!
  [storage kind data]
  (when (seq data)
    (let [created (sp/create-entities storage kind data)]
      (when-not (= (mapv :id data) (mapv :id created)) (reject! :creation-refused)))))


(def ^:dynamic ^:private *module-rows* nil)


(defn verified-batch?
  "Only the current parser-produced batch may enter the tenant writer.
   Authority also checks the originating store, principal and thread."
  [storage rows]
  (let [scope (authority/current storage)]
    (and (seq rows) (identical? rows *module-rows*)
         (= :registry-bindings (:operation scope)) (identical? rows (:rows scope)))))


(defn- create-functions!
  [storage branch functions decorated?]
  (if decorated?
    (doseq [row functions]
      (inputs/authorized-call storage {:operation :extend :phase :write :child row}
                              (fn []
                                (writer/assert-creation-authorized! storage row branch)
                                (when-not (= (:id row) (:id (sp/create-entity storage :fn row)))
                                  (reject! :creation-refused)))))
    (do
      (doseq [row functions] (writer/assert-creation-authorized! storage row branch))
      (create! storage :fn functions))))


(defn- write!
  [storage groups decorated?]
  (let [branch (vs/current-branch-id storage)
        functions (mapv row-data (sort-by (comp boolean :input-type-fn-id) (:fn groups)))
        types (into {} (keep (fn [{:keys [id input-type-fn-id]}] (when input-type-fn-id [id input-type-fn-id]))) functions)
        bindings (mapv #(cond-> (row-data %) decorated? (assoc :org-id (tenancy/current-org))) (:input-binding groups))]
    (doseq [[kind records] groups :when (not (and decorated? (= kind :input-binding)))]
      (when (seq (sp/read-entities (vs/unwrap storage) kind (mapv :id records))) (reject! :owner-conflict)))
    (binding [access/*package-input-types* types]
      (create-functions! storage branch functions decorated?)
      (doseq [kind [:slot :fn-slot]]
        (let [rows (mapv row-data (groups kind))]
          (doseq [row rows] (writer/assert-write-authorized! storage kind row nil))
          (create! storage kind rows))))
    (when (seq bindings)
      (let [insert-bindings! #(access/with-binding-creates branch bindings (fn [] (create! storage :input-binding bindings)))]
        (if decorated?
          (binding [*module-rows* bindings]
            (inputs/authorized-call storage {:operation :registry-bindings :phase :write :rows bindings} insert-bindings!))
          (do
            (doseq [{:keys [fn-id id] :as row} bindings]
              (inputs/binding-call storage :check fn-id id (inputs/binding-proof storage :bind row nil)
                                   #(writer/assert-write-authorized! storage :input-binding row nil)))
            (insert-bindings!)))))))


(defn install!
  "Inside the caller's authenticated transaction. A whole module needs
   atomic creation of its descriptors and all nested projection edges."
  [ctx storage source ns-id]
  (when-not (:authenticated? (principal/current))
    (throw (ex-info "Authentication required" {:type :authz/forbidden})))
  (when-not (and (vs/versioned-storage? storage) (vs/current-branch-id storage))
    (reject! :unsupported-storage))
  (let [ops (authority/operations (vs/unwrap storage))
        _ (when-not (if ops
                      (and (:registry-bindings? ops) (tenancy/tenancy-addon-active?) (not (tenancy/current-platform-tier?)))
                      (and (tenancy/current-platform-tier?) (not (tenancy/tenancy-addon-active?))))
            (reject! :unsupported-storage))
        groups (read-module ctx storage source ns-id)
        ids (mapv :id (:fn groups))]
    (when (empty? (sp/read-entities storage :fn ids)) (write! storage groups (some? ops)))
    (when-not (matches? ctx storage groups) (reject! :body-mismatch))
    ids))


(defn derived-owner?
  [{:keys [id name parent-ids input-type-fn-id] :as row}]
  (and name (seq parent-ids) (not (owned/owned-fn-id? id))
       (= input-type-fn-id (:id (migration/input-type-record row)))))


(defn- with-alias-origins
  "The codec reads alias order from the original memberships. Reconstruct
   those origins from declared slots only, then verify every generated row
   against the actual installation. No membership is written."
  [frozen {:keys [id input-type-fn-id]}]
  (let [origins (for [{:keys [slot-id position]} (get-in frozen [:members input-type-fn-id])
                      :let [label (get-in frozen [:fields slot-id :name])]
                      :when (and label (= slot-id (ids/slot-id id label)))]
                  {:id (ids/fn-slot-id id slot-id) :slot-id slot-id :fn-id id :position position})]
    (if (seq origins) (assoc-in frozen [:members id] (vec origins)) frozen)))


(defn export-group
  [ctx storage paths [ns-id owners]]
  (let [roots (mapv :id owners)
        frozen (view/collect-roots storage roots (tenancy/browser-source-policy storage))
        frozen (reduce with-alias-origins (update frozen :bindings #(update-vals % rows/normalize)) owners)
        read-body (codec/checked-body-reader frozen paths)
        entries (mapv (fn [id]
                        (-> (read-body id)
                            (assoc :input-format 2)
                            (update :bind #(mapv vec (sort-by (comp pr-str key) %)))))
                      roots)
        source (registry-source entries nil)]
    (when-not (and (= (:namespace source) (paths ns-id))
                   (:body-present (facts ctx storage source)))
      (reject! :body-mismatch))
    entries))
