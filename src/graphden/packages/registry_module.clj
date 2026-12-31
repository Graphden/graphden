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
    [graphden.types.nominal :as nominal]
    [graphden.util.ns-path :as ns-path]
    [graphden.versioning.storage.core :as vs]))


(defn- reject!
  [code]
  (throw (ex-info "Cannot materialize registry module" {:type :package-error/structured-bundle :code code})))


(defn- reference-id
  [entry-label]
  (ids/fn-id (namespace entry-label) entry-label))


(defn- relocate-form
  "Only references participate in relocation. Literals are opaque."
  [targets form]
  (when-not (and (vector? form) (= 2 (count form))) (reject! :unsupported-binding))
  (let [[tag operand] form]
    (case tag
      :value form
      :project form
      :ref (if-let [target (targets operand)]
             [:ref target]
             (if (and (qualified-keyword? operand) (owned/owned-fn-id? (reference-id operand)))
               form
               (reject! :unknown-reference)))
      :list-builder
      (do
        (when-not (and (map? operand) (vector? (:items operand))) (reject! :unsupported-binding))
        [tag (update operand :items #(mapv (partial relocate-form targets) %))])
      (reject! :unsupported-binding))))


(defn- path-map
  "Vector paths travel as pairs because JSONB keys are strings."
  [pairs]
  (when-not (and (vector? pairs) (every? #(and (vector? %) (= 2 (count %))) pairs)
                 (= (count pairs) (count (set (map first pairs)))))
    (reject! :unsupported-declaration))
  (into {} pairs))


(defn- transform-types
  "Only type positions carry variables. Preserve literals, including default values."
  [entry transform]
  (let [spec #(if (and (map? %) (contains? % :type)) (update % :type transform) %)]
    (cond-> entry
      (:input entry) (update :input update-vals spec)
      (:configure entry) (update :configure update-vals spec)
      (:alias-sources entry) (update :alias-sources update-vals spec)
      (:return-type entry) (update :return-type transform))))


(defn- callable
  [targets paths {:keys [parent input input-format] :as entry}]
  (when-not (and (= 2 input-format) (qualified-keyword? parent) (map? input)
                 (every? #{:namespace :name :input-format :description :parent :input :bind :alias-sources
                           :alias-order :shared-order :lambda-params :return-type :configure :public-names} (keys entry)))
    (reject! :unsupported-declaration))
  (cond-> (-> entry
              (dissoc :input-format)
              (update :namespace paths)
              (update :parent #(get targets % %))
              (update :bind #(update-vals (path-map %) (partial relocate-form targets))))
    (contains? entry :configure) (update :configure path-map)))


(defn- declaration
  [targets paths {element :list :keys [type] :as entry}]
  (let [relocate #(get targets % %)
        spec (fn [value] (if (map? value) (update value :type relocate) (relocate value)))]
    (cond
      (or type element)
      (do
        (when-not (and (not (and type element)) (or (map? type) (keyword? element))
                       (every? #{:namespace :name :type :list :description :branch-local?} (keys entry))
                       (nil? (:branch-local? entry)))
          (reject! :unsupported-declaration))
        (cond-> (update (dissoc entry :branch-local?) :namespace paths)
          type (update :type update-vals spec)
          element (update :list relocate)))

      :else
      (transform-types (callable targets paths entry)
                       #(nominal/walk-type (nominal/decode-variables %) relocate (constantly nil) 0)))))


(defrecord RegistryModule
  [entries])


(defn- valid-path?
  [path]
  (and (string? path) (every? (complement str/blank?) (str/split path #"\." -1))))


(defn- entry-label
  [{path :namespace n :name}]
  (keyword path (name n)))


(defn registry-source
  [entries relocate]
  (when-not (and (vector? entries) (seq entries)
                 (every? #(and (valid-path? (:namespace %)) (simple-keyword? (:name %))) entries))
    (reject! :mixed-registry-bundle))
  (let [paths (into {} (map (fn [p] [p ((or relocate identity) p)])) (set (map :namespace entries)))
        targets (into {} (map (fn [e] [(entry-label e) (entry-label (update e :namespace paths))])) entries)]
    (when-not (and (= (count targets) (count entries))
                   (= (count paths) (count (set (vals paths))))
                   (every? valid-path? (vals paths))
                   (or (nil? relocate) (not-any? (fn [[a b]] (= a b)) paths)))
      (reject! :mixed-registry-bundle))
    (map->RegistryModule {:namespace (paths (:namespace (first entries)))
                          :entries (mapv (partial declaration targets paths) entries)})))


(defn relocate-declarations
  "Copy a single EDN module to a destination namespace using the same
   reference and type checks as a registry import. A name in a literal
   never participates in relocation."
  [definitions]
  (let [source (:source-namespace (first definitions))
        destination (:namespace (first definitions))
        names (set (map :name definitions))
        qualify #(if (contains? names %) (keyword source (name %)) %)
        pairs #(mapv vec (sort-by (comp pr-str key) %))
        wire (fn [entry]
               (cond-> (-> entry (dissoc :source-namespace) (assoc :namespace source))
                 (:input entry)
                 (-> (assoc :input-format 2)
                     (transform-types #(nominal/encode-variables
                                         (nominal/walk-type % qualify (constantly nil) 0)))
                     (update :bind pairs))
                 (:configure entry) (update :configure pairs)))]
    (when-not (and (valid-path? source) (valid-path? destination)
                   (every? #(and (= source (:source-namespace %)) (= destination (:namespace %))
                                 (not (contains? % :input-format))
                                 (or (not (contains? % :bind)) (map? (:bind %)))
                                 (or (not (contains? % :configure)) (map? (:configure %)))) definitions))
      (reject! :mixed-registry-bundle))
    (registry-source (mapv wire definitions) (constantly destination))))


(defn module?
  [source]
  (instance? RegistryModule source))


(defn- references
  [[tag operand]]
  (case tag
    :ref [operand]
    :list-builder (mapcat references (:items operand))
    nil))


(defn- parse-group
  [base names namespaces [path entries]]
  (let [data {:namespace path :input-format 2 :fns (mapv #(dissoc % :namespace) entries)}
        text (pr-str (wire/encode-unreadable-kws data))
        pin {:namespace path :namespace-id (namespaces path) :sha256 (ids/digest-hex "SHA-256" text)}]
    (update (module/parse-derived base (apply dissoc names (map entry-label entries))
                                  (String/.getBytes text java.nio.charset.StandardCharsets/UTF_8) pin)
            :records (fn [records]
                       (mapv #(if (and (= :fn (:kind %)) (nil? (:namespace-id %)))
                                (assoc % :namespace-id (namespaces path)) %) records)))))


(defn- type-dependencies
  "Collect nominal leaves, including nested fields and callable signatures.
   Record keys, default values and refinement operands are not references."
  [entries]
  (let [found (volatile! #{})
        visit (fn [leaf] (when (keyword? leaf) (vswap! found conj leaf)) leaf)
        walk #(nominal/walk-type % visit (constantly nil) 0)]
    (doseq [entry entries]
      (transform-types entry walk)
      (when-let [element (:list entry)] (walk element))
      (doseq [field (vals (:type entry))]
        (walk (if (map? field) (:type field) field))))
    @found))


(defn- row-data
  [row]
  (dissoc row :kind :org-id))


(defn- semantic-row
  [kind row]
  (let [data (dissoc (row-data row) :author-id :author-label)]
    (into {} (remove (comp nil? val))
          (if (= kind :input-binding) (rows/normalize data) data))))


(defn- shared-types
  "A content-addressed assertion can already belong to the installation.
   Authorize its current row and verify its shape before excluding it from writes."
  [storage catalog records]
  (let [shared (filterv #(and (= :fn (:kind %)) (:anonymous-hash %) (owned/owned-fn-id? (:id %))) records)
        ids (set (map :id shared))]
    (when (seq ids)
      (let [snapshot (view/collect-roots storage ids (tenancy/browser-source-policy storage))]
        (stock/verify-authorized! catalog snapshot)
        (doseq [row shared]
          (when-not (migration/same-edn? (semantic-row :fn (dissoc row :namespace-id))
                                         (semantic-row :fn (get-in snapshot [:fns (:id row)])))
            (reject! :body-mismatch)))))
    ids))


(defn- read-module
  [ctx storage {:keys [entries]} namespaces]
  (let [local (set (map entry-label entries))
        labels (type-dependencies entries)
        primitives (keep (ids/primitive-fn-ids) labels)
        refs (concat (keep :parent entries) (filter qualified-keyword? labels)
                     (mapcat references (mapcat (comp vals :bind) entries)))
        dependencies (into {} (map (juxt identity reference-id)) (remove local refs))
        names (into dependencies (map (juxt identity reference-id)) local)
        catalog (or (:stock-source ctx) (:stock-application-source ctx))
        _ (doseq [id (vals dependencies)]
            (when-not (owned/owned-fn-id? id) (reject! :unknown-parent))
            (when-let [guard (:execute-guard ctx)] (guard ctx id)))
        base (update (view/collect-roots storage (distinct (concat primitives (vals dependencies))) (tenancy/browser-source-policy storage)) :bindings #(update-vals % rows/normalize))
        _ (stock/verify-authorized! catalog base)
        parsed (mapv (partial parse-group base names namespaces) (group-by :namespace entries))
        records (mapcat :records parsed)
        shared (shared-types storage catalog records)
        groups (group-by :kind (remove #(and (= :fn (:kind %)) (shared (:id %))) records))
        functions (mapv :id (:fn groups))
        available (into (into shared functions) (keys (:fns base)))]
    (when-not (and (every? #{:fn :fn-slot :slot :input-binding} (keys groups))
                   (every? available (mapcat :external-ids parsed))
                   (not-any? owned/owned-fn-id? functions)
                   (every? (fn [[_ rows]] (= (count rows) (count (set (map :id rows))))) groups))
      (reject! :unsupported-module))
    groups))


(defn- check-compiled!
  [ctx frozen roots]
  (let [graph (update frozen :bindings #(group-by :fn-id (vals %)))]
    (doseq [root roots]
      (when-not (= :checked (:status (run/editor-analysis ctx (view/collect-frozen root graph) root)))
        (reject! :invalid-module)))))


(defn- matches?
  [ctx storage groups]
  (let [roots (mapv :id (filter #(and (:name %) (seq (:parent-ids %))) (:fn groups)))
        ;; A nested callable is persisted separately even when its enclosing
        ;; collection embeds the signature without an FK to the callable.
        ;; Verify these declarations under the same visibility policy.
        declarations (into roots (keep #(when (:anonymous-hash %) (:id %))) (:fn groups))
        frozen (view/collect-roots storage declarations (tenancy/browser-source-policy storage))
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


(defn installed-ids
  "Return the verified installation including generated constructors and
   input descriptors. Unpin must count only references from outside it."
  [ctx storage source]
  (let [paths (ns-path/path-map (sp/query-entities storage :ns {}))
        namespaces (into {} (map (fn [[id path]] [path id])) paths)
        groups (read-module (assoc ctx :storage storage) storage source namespaces)]
    (when (matches? (assoc ctx :storage storage) storage groups)
      (into #{} (map :id) (:fn groups)))))


(defn facts
  [ctx storage {:keys [entries] :as source}]
  (let [ids (mapv (comp reference-id entry-label) entries)
        owners (sp/read-entities storage :fn ids)
        paths (ns-path/path-map (sp/query-entities storage :ns {}))
        namespaces (into {} (map (fn [[id path]] [path id])) paths)]
    {:expected (count ids) :present (count owners) :body-required true
     :body-present (boolean (and (= (count ids) (count owners))
                                 (every? #(= (:namespace %) (paths (:namespace-id (owners (reference-id (entry-label %)))))) entries)
                                 (matches? ctx storage (read-module ctx storage source namespaces))))}))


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
  [ctx storage source namespaces]
  (when-not (:authenticated? (principal/current))
    (throw (ex-info "Authentication required" {:type :authz/forbidden})))
  (when-not (and (vs/versioned-storage? storage) (vs/current-branch-id storage))
    (reject! :unsupported-storage))
  (let [ops (authority/operations (vs/unwrap storage))
        _ (when-not (if ops
                      (and (:registry-bindings? ops) (tenancy/tenancy-addon-active?) (not (tenancy/current-platform-tier?)))
                      (and (tenancy/current-platform-tier?) (not (tenancy/tenancy-addon-active?))))
            (reject! :unsupported-storage))
        groups (read-module ctx storage source namespaces)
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


(defn- nominal-name
  [{:keys [fns]} paths id fallback]
  (let [{:keys [name namespace-id]} (fns id)
        path (paths namespace-id)]
    (if (and path name (= id (ids/fn-id path (keyword name))))
      (keyword path name)
      fallback)))


(defn- export-type
  [frozen paths definition]
  (let [id (reference-id (entry-label definition))
        qualify (partial nominal-name frozen paths)
        field (fn [label t]
                (let [slot (ids/slot-id id label)
                      fk (get-in frozen [:fields slot :type-fn-id])]
                  (if (map? t) (update t :type #(qualify fk %)) (qualify fk t))))]
    (cond-> definition
      (:list definition) (update :list #(qualify (get-in frozen [:fns id :element-fn-id]) %))
      (:type definition) (update :type #(into {} (map (fn [[k v]] [k (field k v)])) %)))))


(defn export-group
  [ctx storage paths owners types]
  (let [roots (mapv :id owners)
        frozen (view/collect-roots storage (into roots (map (comp reference-id entry-label)) types)
                                   (tenancy/browser-source-policy storage))
        frozen (reduce with-alias-origins (update frozen :bindings #(update-vals % rows/normalize)) owners)
        read-body (codec/checked-body-reader frozen paths)
        pairs #(mapv vec (sort-by (comp pr-str key) %))
        entries (into (mapv (partial export-type frozen paths) types)
                      (map (fn [id]
                             (let [body (transform-types (read-body id) nominal/encode-variables)]
                               (cond-> (assoc body :input-format 2 :bind (pairs (:bind body)))
                                 (:return-type body) (update :return-type #(nominal-name frozen paths (get-in frozen [:fns id :return-type-fn-id]) %))
                                 (:configure body) (update :configure pairs)))))
                      roots)
        source (registry-source entries nil)]
    (when-not (:body-present (facts ctx storage source))
      (reject! :body-mismatch))
    entries))
