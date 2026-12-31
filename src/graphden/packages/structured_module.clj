(ns graphden.packages.structured-module
  "Load checksum-pinned V2 declarations against an independently authorized
   installed graph. No package implementation is evaluated here."
  (:require
    [graphden.input.core :as input]
    [graphden.input.declared-members :as declared]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.format :as format]
    [graphden.input.inheritance :as inheritance]
    [graphden.input.list-builder :as builder]
    [graphden.input.list-records :as lists]
    [graphden.input.migration :as migration]
    [graphden.input.module :as module]
    [graphden.input.native-context :as native-context]
    [graphden.input.native-declaration :as native]
    [graphden.input.persisted-type :as persisted]
    [graphden.input.precise-storage :as precise]
    [graphden.input.read-view :as view]
    [graphden.input.rows :as rows]
    [graphden.input.scoped-source :as scoped]
    [graphden.input.source-rich-types :as rich]
    [graphden.input.staged-module :as staged]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as records]
    [graphden.packages.records.types :as types]
    [graphden.packages.structured-capture :as capture]
    [graphden.packages.structured-graph-codec :as codec]
    [graphden.packages.structured-shared :as shared]
    [graphden.types.core.shapes :as shapes]
    [graphden.types.field-receipt :as receipt]))


(defn- reject!
  [code]
  (throw (ex-info "Cannot load installed input module" {:type :input/installed-module :code code})))


(defn- checked-composition
  [read-body module-ns id {:keys [name parent parents] :as source}]
  (let [{expected :definition records :records} (read-body id source)
        expected-parents (or (:parents expected) [(:parent expected)])
        actual (if (contains? source :parent) [parent] parents)
        matches? (fn [base label]
                   (and (keyword? base) (or (= label base) (= label (keyword (clojure.core/name base))))))]
    (when-not (and (= [module-ns name] ((juxt :namespace :name) expected))
                   (not (and (contains? source :parent) (contains? source :parents)))
                   (vector? actual) (= (count actual) (count expected-parents))
                   (every? true? (map matches? expected-parents actual)))
      (reject! :installed-body-mismatch))
    [name {:id id :definition expected :records records}]))


(defn- load-declaration
  [read-body module-ns {:keys [name] :as source}]
  (when-not (and (simple-keyword? name) (not (contains? source :args)))
    (reject! :invalid-installed-declaration))
  (cond
    (or (:parent source) (:parents source))
    (checked-composition read-body module-ns (ids/fn-id module-ns name) source)
    (some #(contains? source %) [:type :refine :list :union :map :tuple :variant :marker :fn-type])
    (do
      (when (some #(contains? source %) [:input :bind :configure]) (reject! :invalid-installed-declaration))
      [name {:type-declaration source}])
    (native/module? {:input-format 2 :namespace module-ns :fns [source]})
    [name {:native-declaration source}]
    :else (reject! :invalid-installed-declaration)))


(defn- private-owners
  [{module-ns :namespace :keys [private-fns fns] :as module}]
  (when (contains? module :private-fns)
    (when-not (and (vector? private-fns) (seq private-fns)
                   (every? #(and (simple-keyword? (:name %)) (not (contains? % :namespace))
                                 (or (:parent %) (:parents %))) private-fns)
                   (= (+ (count fns) (count private-fns)) (count (set (map :name (concat fns private-fns))))))
      (reject! :invalid-generated-declaration)))
  (mapv #(ids/fn-id module-ns (:name %)) private-fns))


(defn reader
  "Build a reader local to an authorized frozen snapshot. Both the byte
   checksum and generated owner IDs come from the trusted installation.
   Named bodies must reproduce the installed unbound and occupied inputs.
   A generated declaration remains private to its module."
  [frozen paths]
  (let [read-body (codec/installed-body-reader frozen paths)]
    (fn [payload {:keys [sha256 generated-ids]}]
      (let [{module-ns :namespace :keys [fns] :as module} (staged/read-pinned-package payload sha256)]
        (format/require-v2! module)
        (when-not (and (string? module-ns) (seq module-ns) (vector? fns) (seq fns)
                       (= (count fns) (count (set (map :name fns))))
                       (vector? generated-ids) (every? uuid? generated-ids)
                       (= (count generated-ids) (count (set generated-ids))))
          (reject! :invalid-installed-module))
        (let [declarations (into {} (map (partial load-declaration read-body module-ns)) fns)
              private-ids (mapv (fn [id form]
                                  (get (::codec/generated-owners frozen) [module-ns (:name form)] id))
                                (private-owners module) (:private-fns module))
              private-bodies (into {} (map (fn [id form]
                                             (let [[_ body] (checked-composition read-body module-ns id form)]
                                               (when-not (migration/same-edn? (assoc form :namespace module-ns) (:definition body))
                                                 (reject! :invalid-generated-declaration))
                                               [id body])) private-ids (:private-fns module)))
              generated (update-vals private-bodies :definition)
              records (mapcat :records (concat (vals declarations) (vals private-bodies)))]
          (when-not (= (set private-ids) (set generated-ids))
            (reject! :invalid-generated-declaration))
          {:namespace module-ns :declarations (update-vals declarations #(dissoc % :records)) :generated generated
           :bindings (into {} (map (fn [{:keys [id] :as record}]
                                     [id (merge (select-keys (get-in frozen [:bindings id]) [:org-id :author-id :author-label])
                                                (dissoc record :kind))])) records)})))))


(defn- constructor-input
  "The sequence primitive stores no element restriction. Its positional
   constructor needs a concrete list schema for the generated receipt."
  [source field]
  (let [label (:name field)
        schema (get-in source [:input label :type])]
    (if (and (= :sequence (:type field)) (= (ids/primitive-fn-id :sequence) (:type-id field))
             (= :list-builder (get-in source [:bind label 0]))
             (vector? schema) (= :list (first schema)) (format/projection-input-type? schema))
      (assoc field :type schema)
      field)))


(defn- list-projection?
  [projection [kind options]]
  (and (= :list-builder kind) (vector? (:items options))
       (some #(and (vector? %) (= projection (if (= 3 (count %)) (pop %) %))) (:items options))))


(defn- projected-records
  "An expanded public record can name a single local type. Never choose
   between two declarations with the same structural schema."
  [graph id {:keys [input bind]} contract]
  (let [base (set (map :name (:fields contract)))]
    (vec
      (for [label (sort (remove base (keys input)))
            :let [{:keys [type required description]} (input label)]
            :when (and (map? type)
                       (some (fn [[path form]] (and (vector? path) (= [:project [label]] form))) bind)
                       (not-any? (fn [[path form]] (and (keyword? path) (= [:project [label]] form))) bind))
            :let [[match & more] (filter #(migration/same-edn? type (:type (descriptor/resolve-descriptor graph %)))
                                         (get (::local-records graph) (set (keys type))))
                  slot (ids/slot-id id label)]]
        (do
          (when-not (and match (empty? more) (not (get-in graph [:fields slot])))
            (reject! :derived-input-mismatch))
          (cond-> {:kind :slot :name (name label) :id slot :type-fn-id match :required required}
            (contains? (input label) :description) (assoc :description description)))))))


(defn- default-alias-order
  "The package parser numbers positional aliases by their unique
   [label type source] triples. Item annotations belong to the occurrence."
  [labels input bind]
  (if (and (next labels)
           (every? (fn [label]
                     (some #(and (vector? %) (list-projection? [:project [label]] %)) (vals bind))) labels))
    (map first (into #{} (map (fn [label]
                                (let [type (get-in input [label :type])]
                                  [label (when (not= :any type) type) nil]))) labels))
    (sort labels)))


(defn- alias-order
  "Preserve the order of local aliases independently of map iteration
   and erased source types. Every introduced label must occur exactly once."
  [labels source]
  (if (contains? source :alias-order)
    (let [order (:alias-order source)]
      (when-not (and (vector? order) (next order) (= (count labels) (count order))
                     (= (set labels) (set order)))
        (reject! :invalid-alias-order))
      order)
    (default-alias-order labels (:input source) (:bind source))))


(defn- forwarded-fields
  [graph contract {:keys [alias-sources input bind] :as source} routes]
  (when (contains? source :alias-sources)
    (when-not (and (map? alias-sources) (seq alias-sources)) (reject! :invalid-alias-source))
    (doseq [[label {:keys [path type] :as spec}] alias-sources]
      (when-not (and (contains? input label) (map? spec)
                     (vector? path) (= label (peek path)) (get routes path)
                     (= [:project [label]] (get bind path))
                     (or (= spec {:path path :shared true})
                         (and (= #{:path :type} (set (keys (dissoc spec :via))))
                              (or (not (contains? spec :via)) (= :membership (:via spec))
                                  (and (= :direct (:via spec)) (= 2 (count path))))
                              (or (keyword? type) (rich/closed-callable-shape? type)))))
        (reject! :invalid-alias-source)))
    (let [result (shared/resolve-fields graph contract (select-keys routes (map :path (vals alias-sources))))]
      (when-not (= (set (keys result)) (set (keys alias-sources))) (reject! :invalid-alias-source))
      result)))


(defn- alias-fields
  "Direct projections preserve their parent slot. List operands introduce
   an independent field whose type comes from the declared input."
  [dependencies names id {:keys [input bind configure] :as source} contract]
  (let [base (into {} (map (juxt :name identity)) (:fields contract))]
    (mapv (fn [label]
            (let [projection [:project [label]]
                  [field & more] (keep (fn [[k v]] (when (= projection v) (base k))) bind)
                  forwarded (get (::forwarded source) label)
                  slot (ids/slot-id id label)
                  override (get-in configure [[(:name field)] :type])
                  independent? (and (nil? field) (some #(and (vector? %) (list-projection? projection %)) (vals bind)))
                  type (cond
                         forwarded (get-in source [:alias-sources label :type])
                         independent? (get-in input [label :type])
                         override override
                         ;; A direct alias can expose an unconstrained value
                         ;; while its reader instantiates a generic domain.
                         ;; The projection still checks the reader's domain.
                         (and field (= :any (get-in input [label :type]))
                              (not (shapes/type-any? shapes/fn-type? (:type field)))
                              (shapes/type-any? shapes/type-var? (:type field))
                              (not (shapes/contains-secret? (:type field)))) :any
                         :else nil)]
              (when-not (and (or field independent? forwarded) (not (and forwarded (or field independent?))) (empty? more) (not (get-in dependencies [:fields slot]))
                             (or (and field (nil? type)) (keyword? type) (and (or field independent?) (vector? type) (format/configuration-type? type))
                                 (and (or forwarded field) (rich/closed-callable-shape? type))))
                (reject! :derived-input-mismatch))
              (cond-> {:kind :slot :name (name label) :id slot
                       :type-fn-id (if type (types/resolve-type-ref type names) (:type-id field))
                       :required false :description nil}
                field (assoc :source-slot-id (:id field))
                forwarded (merge (select-keys (input label) [:description :required]) {:source-slot-id forwarded}))))
          (alias-order (remove base (keys input)) source))))


(defn- narrowed-fields
  "A free mandatory :any field may be redeclared under the same name.
   Keep the inherited slot as its source and give the narrower declaration
   its own identity. Do not reinterpret a bound field or a default."
  [owner {:keys [input bind configure]} contract]
  (into []
        (keep (fn [{:keys [name id type required] :as inherited}]
                (let [spec (input name)
                      target (:type spec)]
                  (when (and (= :any type) required (not (contains? inherited :default))
                             (some #{target} ids/primitive-names) (not= :any target)
                             (= spec {:type target :required true :description nil})
                             (not (contains? bind name)) (not (contains? configure [name])))
                    {:kind :slot :name (clojure.core/name name) :id (ids/slot-id owner name)
                     :type-fn-id (ids/primitive-fn-id target) :source-slot-id id
                     :required true :description nil}))))
        (:fields contract)))


(defn- inherited-input
  "Rebind the checked parent field types to the new membership identities.
   Binding-specific assertions remain local to the parent."
  [owner constraint members]
  (let [record (assoc (migration/input-type-record owner) :namespace-id (:namespace-id owner))
        fields (receipt/entries constraint)
        slots (into {} (map (juxt :slot-id identity)) members)]
    (if (seq fields)
      (assoc record :constraint
             [receipt/tag
              (mapv (fn [{:keys [field-id type-id type position]}]
                      (let [member (slots field-id)]
                        (when-not (= position (:position member)) (reject! :derived-input-mismatch))
                        [(str field-id) (str type-id) (str (:id member)) position type])) fields)])
      record)))


(defn- alias-domains
  "Keep a closed alias schema only when its erasure agrees with the slot.
   The descriptor reader checks the local membership and type again."
  [record members aliases {:keys [input configure bind]} names module-ns]
  (let [overrides (into {} (keep (fn [[label form]]
                                   (let [schema (get-in configure [[label] :type])]
                                     (when (and (vector? schema) (vector? form) (= :project (first form)))
                                       [(first (second form)) schema])))) bind)
        slots (into {} (map (juxt :slot-id identity)) members)
        entries (for [{:keys [id name type-fn-id]} aliases
                      :let [schema (or (overrides (keyword name)) (get-in input [(keyword name) :type]))
                            member (slots id)]
                      :when (and (vector? schema) (precise/erased-primitive? schema type-fn-id)
                                 (= type-fn-id (types/resolve-type-ref schema names)))]
                  [(str id) (str type-fn-id) (str (:id member)) (:position member)
                   (precise/schema schema names module-ns)])]
    (if (seq entries)
      (assoc record :constraint [receipt/tag (vec (sort-by first (into (second (:constraint record)) entries)))])
      record)))


(defn- parent-labels
  [{:keys [parent parents] :as source}]
  (cond
    (contains? source :parent)
    (if (and (keyword? parent) (not (contains? source :parents))) [parent] (reject! :invalid-derived-parent))

    (contains? source :parents)
    (if (and (vector? parents) (seq parents) (every? keyword? parents)) parents (reject! :invalid-derived-parent))

    :else []))


(defn- assertion-type-id
  [type names]
  (or (:id (types/nullable-assertion-row type))
      (types/resolve-type-ref type names)))


(defn- local-policies
  "Resolve field annotations against the declaration, including explicit
   empty policies. Metadata on a bound input belongs to its writer."
  [owner contract names {:keys [configure bind]}]
  (reduce-kv
    (fn [policies path {:keys [description type] :as spec}]
      (if (and (vector? path) (= 1 (count path)) (map? spec)
               (every? #{:type :description} (keys spec)))
        (let [target (:path (input/resolve-address contract [owner []] path))
              id (ids/binding-id owner (first target))]
          (if (contains? bind (first path))
            (cond-> policies
              (and (rich/closed-callable-shape? type) (= :ref (get-in bind [(first path) 0])))
              (assoc-in [:callable-reference-pins path]
                        {:type type :target-path target :type-override-fn-id (types/resolve-type-ref type names)
                         :ref-fn-id (get names (get-in bind [(first path) 1])) :binding-id id})
              description (assoc-in [:binding-descriptions path]
                                    {:target-path target :binding-id id :description description}))
            (let [row (cond-> {:kind :input-binding :id id :fn-id owner :scope-path [] :target-path target
                               :expression-kind nil :value-present false}
                        description (assoc :description description)
                        type (assoc :type-override-fn-id (assertion-type-id type names)))]
              (assoc-in policies [:field-annotations path]
                        (assoc spec :target-path target :row (rows/normalize row))))))
        policies))
    {} (or configure {})))


(defn- callable-assertions
  "Inline callable assertions declare actual anonymous types. Keep the
   authored shape on projected aliases for the module reader's FK check."
  [source names]
  (let [assertions (for [[path {:keys [type]}] (:configure source)
                         :when (and (vector? path) (= 1 (count path)) (vector? type) (= :fn (first type)))]
                     (do
                       (when-not (or (rich/callable-shape? type) (rich/closed-callable-shape? type))
                         (reject! :unsupported-derived-configuration))
                       [(get-in source [:bind (first path)]) type]))
        domains (map :type (vals (:configure source)))
        rows (concat (keep types/nullable-assertion-row domains)
                     (mapcat types/inline-fn-type-rows-from-form (filter format/callback-map? domains))
                     (mapcat (comp types/inline-fn-type-rows-from-form second) assertions)
                     (mapcat (comp types/inline-fn-type-rows-from-form :type) (vals (:alias-sources source))))]
    {:rows (persisted/encode-rows (distinct rows) names (:namespace source))
     :aliases (into {} (keep (fn [[form type]]
                               (when (and (vector? form) (= :project (first form)) (vector? (second form)))
                                 [(first (second form)) type]))) assertions)}))


(defn- parsing-field
  [source aliases field]
  (let [label (:name field)]
    (cond
      (contains? aliases label) (assoc field :type (aliases label))
      (and (= :sequence (:type field)) (= :list-builder (get-in source [:bind label 0]))) (assoc field :type [:list :any])
      :else field)))


(defn- member-defaults
  "Defaults belong to the new membership, never to the shared slot.
   Leave inherited envelopes intact. Contract resolution checks the value."
  [input fields shared members]
  (let [labels (into (into {} (map (fn [[label slot]] [slot label])) shared)
                     (map (fn [{:keys [id name]}] [id (keyword name)])) fields)]
    (mapv (fn [{:keys [slot-id] :as member}]
            (let [spec (get input (labels slot-id))]
              (if (and (map? spec) (contains? spec :default))
                (assoc member :input-default {:value (:default spec)})
                member)))
          members)))


(defn- validate-derived!
  [dependencies id parent-ids base-input {:keys [name input return-type expects-effects lambda-params description] :as source}]
  (when-not (and (every? #{:namespace :name :description :parent :parents :return-type :return-type-wide? :configure :input :bind :public-names :alias-order :alias-sources :shared-order :expects-effects :lambda-params :branch-local?} (keys source))
                 (simple-keyword? name) (every? uuid? parent-ids) (apply distinct? parent-ids) (uuid? base-input)
                 (or (not (contains? source :return-type)) (keyword? return-type)
                     (map? return-type) (vector? return-type))
                 (or (not (contains? source :return-type-wide?))
                     (and (some? return-type) (boolean? (:return-type-wide? source))))
                 (map? input) (every? simple-keyword? (keys input))
                 (or (not (contains? source :expects-effects)) (and (set? expects-effects) (every? simple-keyword? expects-effects)))
                 (or (not (contains? source :lambda-params)) (and (vector? lambda-params) (every? simple-keyword? lambda-params)))
                 (or (not (contains? source :branch-local?)) (boolean? (:branch-local? source)))
                 (or (nil? description) (string? description))
                 (not (get-in dependencies [:fns id])))
    (reject! :unsupported-derived-declaration)))


(defn- parent-input
  [dependencies base]
  (if-let [input (get-in dependencies [:fns base :input-type-fn-id])]
    [input (descriptor/resolve-contract dependencies base)]
    (when (get-in dependencies [:fns base])
      [base (inheritance/declaration dependencies base)])))


(defn- derived-context
  [dependencies namespace-id names {module-ns :namespace :keys [name input return-type] :as source}]
  (let [id (ids/fn-id module-ns name)
        parent-ids (mapv names (parent-labels source))
        base (first parent-ids)
        [base-input inherited] (parent-input dependencies base)]
    (validate-derived! dependencies id parent-ids base-input source)
    (let [capture (capture/prepare dependencies names id base source inherited)
          implicit (when capture (into [(:private capture)] (map #(keyword (get-in dependencies [:fields % :name]))) (:arguments capture)))
          carried (get-in dependencies [::shared base])
          private (when-not capture (capture/lexical-fields dependencies id base source (get-in dependencies [::lexical-routes id])))
          writers (into {} (map (fn [{:keys [writer slot]}] [[(:id slot)] writer])) (vals private))
          visible (update source :input #(apply dissoc % (concat implicit (keys private))))
          projected (projected-records dependencies id (update visible :input #(apply dissoc % (keys (:alias-sources source)))) inherited)
          reserved (into (set (concat (:alias-order source) (keys (:alias-sources source)))) (map (comp keyword :name)) projected)
          routes (shared/inherited-routes dependencies base inherited source (get-in dependencies [::candidates id]))
          candidates (remove (comp reserved peek key) routes)
          explicit (forwarded-fields dependencies inherited source routes)
          shared-labels (keep (fn [[label spec]] (when (:shared spec) label)) (:alias-sources source))
          forwarded (apply dissoc explicit shared-labels)
          borrowed (merge (select-keys explicit shared-labels)
                          (when-not capture (shared/resolve-fields dependencies inherited (into {} candidates))))
          shared-fields (merge (select-keys carried (keys input)) borrowed)
          public (assoc (update visible :input #(apply dissoc % (keys borrowed))) ::forwarded forwarded)
          narrowed (narrowed-fields id source inherited)
          replaced (into (set (cons (:field capture) (vals carried))) (map :source-slot-id narrowed))
          aliases (into narrowed (alias-fields dependencies names id (update public :input #(apply dissoc % (map (comp keyword :name) projected))) inherited))
          fields (cond-> (into aliases projected)
                   capture (conj (:slot capture))
                   (seq private) (into (map :slot (vals private))))
          assertions (callable-assertions source names)
          return-rows (records/inline-record-rows-for-return-type return-type names)
          owner (assoc (records/composed-declaration-record source parent-ids (when return-type (types/resolve-type-ref return-type names))) :namespace-id namespace-id)
          base-members (remove #(contains? replaced (:slot-id %)) (get-in dependencies [:members base-input]))
          inherited-members (into (declared/derived-members dependencies owner base base-members aliases) (:members capture))
          input-id (:id (migration/input-type-record owner))
          start (inc (reduce max -1 (map :position inherited-members)))
          shared-slots (shared/ordered-slots source projected shared-fields)
          members (into inherited-members (shared/members input-id start shared-slots))
          members (into members (capture/lexical-members input-id (+ start (count shared-slots)) private))
          members (member-defaults input (into aliases projected) shared-fields members)
          inherited-record (inherited-input owner (get-in dependencies [:fns base-input :constraint]) members)
          record (alias-domains inherited-record members aliases source names module-ns)
          callable (assoc owner :input-type-fn-id (:id record))
          graph (-> dependencies
                    (update :fns into (map (juxt :id identity) (:rows assertions)))
                    (assoc-in [:fns id] callable)
                    (assoc-in [:fns (:id record)] record)
                    (assoc-in [:members (:id record)] members)
                    (update :fields into (map (juxt :id identity) fields)))
          own (descriptor/resolve-contract graph id)
          contract (if capture (:contract (inheritance/declared-view graph id)) own)
          contract (update contract :fields #(mapv (partial constructor-input source) %))
          declared (into {} (map (fn [field] [(:name field) (select-keys field [:type :description :required :default])])) (:fields contract))]
      ;; A diamond must give the child the same membership origins and
      ;; field types through every path. Occupancy is checked separately.
      (doseq [other (rest parent-ids)]
        (let [[other-input] (parent-input dependencies other)
              rows (declared/derived-members dependencies owner other (get-in dependencies [:members other-input]) aliases)]
          (when-not (and (uuid? other-input) (= (set inherited-members) (set rows))
                         (migration/same-edn? inherited-record (inherited-input owner (get-in dependencies [:fns other-input :constraint]) rows)))
            (reject! :incompatible-derived-parents))))
      (when-not (and (migration/same-edn? declared input)
                     (= (count declared) (count (:fields contract)))
                     (= (count (:fields own)) (count members))
                     (not (get-in dependencies [:fns (:id record)])))
        (reject! :derived-input-mismatch))
      (merge (local-policies id contract names source)
             {::private private ::writers writers :shared-order (:shared-order source) :alias-sources (:alias-sources source) :alias-order (:alias-order source) ::capture capture ::shared shared-fields ::borrowed borrowed ::forwarded forwarded :fn-id id :scope [id []] :input-type-id (:id record)
              :contract (update contract :fields #(mapv (partial parsing-field source (:aliases assertions)) %))
              :named-projection-type-id names
              :name->id names :explicit-list-binding? true
              ;; Historical direct memberships prove the origin of the copied
              ;; input memberships. They do not enter the executable input graph.
              :origin-ledger {:alias-memberships
                              (mapv (fn [position field]
                                      {:kind :fn-slot :id (ids/fn-slot-id id (:id field))
                                       :slot-id (:id field) :fn-id id :position position})
                                    (range) aliases)}
              :resolve-config-type (fn [t]
                                     (when-not (format/configuration-type? t) (reject! :unsupported-derived-configuration))
                                     {:type t :type-override-fn-id (assertion-type-id t names)})
              :list-history (into {} (map (fn [{:keys [slot-id]}] [[slot-id] []])) members)
              :binding-id (fn [scope path]
                            (when-not (= scope [id []]) (reject! :unsupported-derived-scope))
                            (or (writers path) (get (:binding-ids capture) path) (reduce ids/binding-id id path)))
              :declaration-records (into [callable (assoc record :kind :fn)] (concat members fields return-rows (:rows assertions)))}))))


(defn- native-context
  [source names]
  (let [fields (native/abi-fields source)
        rows (into (records/base-declaration-records source fields names)
                   (types/inline-fn-type-rows-from-fn-def source))]
    (native-context/native source rows names)))


(defn- declaration-context
  "Build type and native rows without evaluating implementations. Only
   type declarations can enter the general record parser."
  [dependencies namespace-id names {module-ns :namespace :as source}]
  (let [id (ids/fn-id module-ns (:name source))
        definition (dissoc source :namespace)
        types (select-keys source [:type :refine :list :union :map :tuple :variant :marker :fn-type])
        resolve-owner (fn [rows]
                        (mapv #(if (= id (:id %)) (assoc % :namespace-id namespace-id) %) rows))]
    (when (get-in dependencies [:fns id]) (reject! :duplicate-derived-name))
    (cond
      (and (= 1 (count types)) (first (vals types))
           (every? (into #{:namespace :name :description} (keys types)) (keys source)))
      (let [rows (into (vec (records/parse-fn-def source names))
                       (types/inline-fn-type-rows-from-fn-def source))
            typed (if (map? (:type source))
                    (:declaration-records (precise/record-declaration source rows names))
                    (persisted/encode-rows rows names module-ns))]
        {:fn-id id :origin-ledger {} :name->id names :declaration-records (resolve-owner typed)})

      (native/module? {:namespace module-ns :input-format 2 :fns [definition]})
      (update (native-context source names) :declaration-records resolve-owner)

      :else (reject! :unsupported-derived-declaration))))


(defn- attach-input
  [dependencies {:keys [declaration-records input-type-id] :as ctx}]
  (let [groups (group-by :kind declaration-records)
        add (fn [by-id records] (into by-id (map (juxt :id identity)) records))]
    (-> dependencies
        (assoc-in [::capture/writers input-type-id]
                  (into {} (map (fn [{:keys [slot writer]}] [(:id slot) writer]))
                        (cond-> (vals (::private ctx)) (::capture ctx) (conj (::capture ctx)))))
        (update :fns add (:fn groups))
        (update :fields add (:slot groups))
        (update :members merge (view/input-members (:fn groups) (group-by :fn-id (:fn-slot groups)))))))


(defn- list-ancestry
  "Reuse the closest local contributor's checked fragments. A descendant
   can extend only the same physical field through a single lineage."
  [graph contexts definitions source ctx]
  (reduce
    (fn [result {:keys [id name]}]
      (if (= :list-builder (get-in source [:bind name 0]))
        (let [order (inheritance/declaration-order graph (:fn-id ctx))
              prior (some (fn [ancestor]
                            (let [form (get-in definitions [ancestor :bind name])
                                  inherited (contexts ancestor)
                                  node (some #(when (= id (:id %)) %) (get-in inherited [:contract :fields]))]
                              (when (and node (= :list-builder (get form 0)))
                                (:fragments (lists/parse-contribution inherited node form)))))
                          (rest (rseq order)))]
          (when (and prior (some #(next (get-in graph [:fns % :parent-ids])) order))
            (reject! :incompatible-derived-parents))
          (cond-> result prior (assoc-in [:list-history [id]] prior)))
        result))
    ctx (get-in ctx [:contract :fields])))


(defn- derived-contexts
  "Resolve same-module parents in dependency order, independent of file order.
   Only declarations are inherited here. Occupancy is checked after parsing."
  [dependencies namespace-id names module-ns definitions]
  (let [local (into {} (map (fn [{:keys [name]}] [name (ids/fn-id module-ns name)])) definitions)
        by-id (into {} (map (fn [d] [(local (:name d)) (assoc d :namespace module-ns)])) definitions)
        targets (merge names local)
        lexical (update-vals by-id (partial capture/lexical-routes by-id targets))
        candidates (update-vals by-id (partial shared/candidates by-id targets))
        parents (into {} (for [[id d] by-id]
                           [id (into #{} (filter by-id)
                                     (concat (vals (lexical id)) (vals (candidates id)) (map targets (concat (parent-labels d) (capture/references d)))))]))
        children (reduce-kv (fn [index id deps] (reduce #(update %1 %2 conj id) index deps)) {} parents)
        ;; The queue loads local type declarations before their consumers.
        local-records (group-by #(set (keys (:type (by-id %))))
                                (keep (fn [[id d]] (when (map? (:type d)) id)) by-id))
        roots (sort-by #(boolean (seq (parent-labels (by-id %)))) (filter #(empty? (parents %)) (keys by-id)))]
    (loop [pending (into clojure.lang.PersistentQueue/EMPTY roots) graph (assoc dependencies ::local-records local-records ::capture/definitions by-id ::candidates candidates ::lexical-routes lexical) contexts {}]
      (if-let [id (peek pending)]
        (let [source (by-id id)
              labels (parent-labels source)
              ctx (if (seq labels)
                    (derived-context graph namespace-id targets source)
                    (declaration-context graph namespace-id targets source))
              graph (assoc-in (attach-input graph ctx) [::shared id] (::shared ctx))
              ctx (list-ancestry graph contexts by-id source ctx)
              ready (assoc contexts id ctx)
              unlocked (filter #(every? ready (parents %)) (children id))]
          (recur (into (pop pending) unlocked) graph ready))
        (do
          (when-not (= (count contexts) (count definitions)) (reject! :cyclic-derived-parent))
          {:contexts contexts :graph graph})))))


(defn- check-occupancy!
  [graph parsed]
  (let [groups (group-by :fn-id (concat (vals (:bindings graph)) (filter #(= :input-binding (:kind %)) (:records parsed))))]
    (doseq [{:keys [fn-id]} (:definitions parsed)]
      (rows/state (map #(assoc % :fn-id fn-id) (mapcat groups (inheritance/declaration-order graph fn-id)))))))


(defn- same-inline-type?
  "Independent declarations can intern the same anonymous callable. Preserve
   the installed row and require identical content apart from provenance."
  [existing {:keys [kind id anonymous-hash constraint] :as incoming}]
  (let [content #(into {} (remove (comp nil? val)) (dissoc % :kind :author-id :author-label))]
    (and (= :fn kind) (string? anonymous-hash) (= id (ids/anonymous-fn-id anonymous-hash))
         (vector? constraint) (= :fn (first constraint))
         (migration/same-edn? (content existing) (content incoming)))))


(defn- extend-index
  [index records]
  (reduce (fn [by-id {:keys [id] :as row}]
            (if (contains? by-id id)
              (if (same-inline-type? (by-id id) row) by-id (reject! :derived-dependency-collision))
              (assoc by-id id (dissoc row :kind)))) index records))


(defn- record-graph
  [dependencies records]
  (let [groups (group-by :kind records)
        fns (extend-index (:fns dependencies) (:fn groups))
        by-owner #(view/input-members (vals fns) (group-by :fn-id (vals %)))]
    {:fns fns
     :fields (extend-index (:fields dependencies) (:slot groups))
     :members (by-owner (extend-index (into {} (map (juxt :id identity)) (mapcat val (:members dependencies)))
                                      (:fn-slot groups)))
     :bindings (extend-index (:bindings dependencies) (:input-binding groups))}))


(defn- scoped-address
  "Follow one unambiguous named call at each step. An inherited reference
   keeps the binding identity of the ancestor that supplied it."
  [graph owner path]
  (when-not (and (<= 2 (count path) 129) (every? simple-keyword? path))
    (reject! :invalid-derived-scope))
  (loop [caller owner prefix [] edges [] labels path]
    (let [label (first labels)
          scope [owner prefix]
          own ((::contract graph) caller)
          contract (if (some #(= label (:name %)) (:fields own))
                     own ((::inherited graph) caller))
          slot (:path (input/resolve-address contract scope [label]))
          writers (for [ancestor (inheritance/declaration-order graph caller)
                        row (get-in graph [::by-owner ancestor])
                        :when (and (empty? (:scope-path row)) (= slot (:target-path row)) (rows/occupied? row))]
                    row)]
      (if (next labels)
        (let [[{:keys [id fn-id ref-fn-id expression-kind]} & more] writers]
          (when-not (and (= "ref" expression-kind) (empty? more) (uuid? ref-fn-id)
                         (not-any? #{id} prefix))
            (reject! :unverified-scoped-input))
          (recur ref-fn-id (conj prefix id)
                 (conj edges (codec/reference-edge (assoc graph :by-owner (::by-owner graph)) (peek edges)
                                                   {:name label :from [scope slot] :binding-id id :target-fn-id ref-fn-id :origin-fn-id fn-id}))
                 (next labels)))
        (do
          (when (seq writers) (reject! :occupied-scoped-input))
          {:public-path path :address [scope slot] :edges edges :field-owner caller
           :owner-parents (get-in graph [:fns owner :parent-ids]) :snapshot-id (:snapshot-id graph)})))))


(defn- callback-projection
  "Only forward a free parameter of this same callback to a deeper
   invocation. The two routes are verified independently by the reader."
  [graph route {:keys [fn-id scope-path target-path] :as row} payload]
  (let [{[[owner prefix] source] :address :as donor} (scoped-address graph fn-id payload)
        [writer] prefix
        port (second (:from (first (:edges donor))))]
    (when-not (and (= owner fn-id) (= 1 (count prefix)) (< 1 (count scope-path))
                   (= writer (first scope-path)) (= writer (ids/binding-id owner (first port))))
      (reject! :unverified-callback-projection))
    (assoc route :installed-donor donor :source-names payload
           :row (rows/normalize
                  (assoc row :id (migration/derived-id :archived-unary-parameter writer scope-path target-path)
                         :expression-kind "projection" :projection-scope-path prefix :projection-path source)))))


(defn- lexical-source
  "A reference may supply multiple readers. A promoted field
   can retain the writer in the module's sole child of the declaration."
  [graph owner slot]
  (let [local (fn [id]
                (let [writer (ids/binding-id id slot)
                      row (get-in graph [:bindings writer])]
                  (when (and (= id (:fn-id row)) (= [] (:scope-path row)) (= [slot] (:target-path row))
                             (= "ref" (:expression-kind row)))
                    writer)))
        [child & more] (get-in graph [::children owner])]
    (or (local owner) (when (and child (empty? more)) (local child)))))


(defn- scoped-sequence
  "Build a list on an unoccupied sequence field of an inherited call.
   Keep the constructor declarations local and move only the outer edge."
  [graph ctx {[[owner prefix] [target]] :address :as route} form]
  (let [caller (:field-owner route)
        field (or (descriptor/find-node ((::contract graph) caller) [target])
                  (descriptor/node-at ((::inherited graph) caller) [target]))
        origin (builder/origin owner target)
        fragment (merge origin {:explicit-binding? true}
                        (builder/parse-fragment (:binding-id origin) form (:name->id ctx) owner))
        output {:type [:list :any] :type-id (ids/primitive-fn-id :sequence)}]
    (when-not (and (= (:type-id output) (:type-id field))
                   (#{:sequence [:list :any]} (:type field))
                   (every? #(= :ref (:kind %)) (:items fragment)))
      (reject! :unverified-scoped-input))
    (let [[edge :as records] (lists/materialize-chain [fragment] output {})]
      (assoc route :row (rows/normalize (assoc edge :scope-path prefix))
             :scoped-list {:field output :target-id target :active-target target :form form
                           :records records :type-names {}}))))


(defn- scoped-route
  [graph {:keys [fn-id contract scope] :as ctx} path form]
  (let [[tag payload] (when (vector? form) form)
        {[[owner prefix] target] :address :as route} (scoped-address graph fn-id path)]
    (when-not (and (vector? form) (= 2 (count form))) (reject! :invalid-derived-scope))
    (let [row {:kind :input-binding :id (reduce ids/binding-id owner (concat prefix target)) :fn-id owner :scope-path prefix :target-path target :value-present false}]
      (case tag
        :list-builder (scoped-sequence graph ctx route form)
        :project
        (if (and (vector? payload) (next payload))
          (callback-projection graph route row payload)
          (let [source (:path (input/resolve-address contract scope payload))
                writer (or (get (::writers ctx) source) (get (::origins graph) [owner (first source)]))
                alias-spec (get-in ctx [:alias-sources (first payload)])
                via (when (= path (:path alias-spec)) (:via alias-spec))
                member (ids/fn-slot-id owner (first source))
                id (cond
                     writer (migration/derived-id :lexical-read writer prefix target)
                     (= via :direct) (migration/derived-id :forwarded-input member (first prefix))
                     (= via :membership) (migration/derived-id :forwarded-input member [prefix target])
                     :else (if-let [origin (lexical-source graph owner (first source))]
                             (migration/derived-id :archived-ordinary-lexical-reader origin prefix target)
                             (migration/derived-id :inherited-reader owner prefix target)))]
            (assoc route :source-names payload
                   :row (rows/normalize
                          (assoc row :id id
                                 :expression-kind "projection" :projection-scope-path [] :projection-path source)))))
        :value (assoc route :row (rows/normalize (assoc row :expression-kind "value" :value-present true :value payload)))
        :ref (assoc route :row (rows/normalize (assoc row :expression-kind "ref" :ref-fn-id (get (:name->id ctx) payload))))
        (reject! :unverified-scoped-input)))))


(defn- scoped-policy
  "Resolve a nested assertion against the same chain as a value writer.
   An annotation alone leaves its field unoccupied."
  [graph {:keys [fn-id resolve-config-type]} routes path {:keys [type description] :as spec}]
  (let [bound (get routes path)
        {[[owner prefix] target] :address :as route} (or bound (scoped-address graph fn-id path))]
    (when-not (and (map? spec) (seq spec) (every? #{:type :description} (keys spec))
                   (or (not (contains? spec :description)) (string? description))
                   (or (not bound) (and (= "ref" (get-in bound [:row :expression-kind])) (= #{:type} (set (keys spec))))))
      (reject! :unsupported-derived-configuration))
    (let [base (or (:row bound)
                   {:kind :input-binding :id (reduce ids/binding-id owner (concat prefix target)) :fn-id owner :scope-path prefix
                    :target-path target :expression-kind nil :value-present false})
          row (cond-> base
                description (assoc :description description)
                (contains? spec :type) (assoc :type-override-fn-id (:type-override-fn-id (resolve-config-type type))))]
      (assoc routes path (assoc route :configuration spec :row (rows/normalize row))))))


(defn- add-scoped-context
  [graph {:keys [fn-id binding-id] :as ctx} entries policies]
  (let [bound (into {} (map (fn [[path form]]
                              [path (scoped-route graph ctx path form)])) entries)
        routes (reduce-kv (partial scoped-policy graph ctx) bound policies)
        inherited (into {} (keep (fn [{:keys [edges]}]
                                   (let [{:keys [origin-fn-id binding-id target-fn-id from]} (first edges)]
                                     (when (not= fn-id origin-fn-id)
                                       [binding-id {:fn-id origin-fn-id :ref-fn-id target-fn-id :slot-id (first (second from))}]))))
                        (vals routes))
        origins (into {} (map (juxt :address #(get-in % [:row :id]))) (vals routes))]
    (capture/verify-lexical! (::private ctx) routes)
    (doseq [[path {:keys [source-names row]}] routes
            :when (and (= [(peek path)] source-names) (get (::borrowed ctx) (peek path))
                       (not (get-in ctx [:alias-sources (peek path) :shared])))]
      (when-not (= (:projection-path row) (:target-path row)) (reject! :derived-input-mismatch)))
    (doseq [[label field] (merge (::forwarded ctx) (select-keys (::borrowed ctx) (keys (:alias-sources ctx))))]
      (let [route (get routes (get-in ctx [:alias-sources label :path]))]
        (when-not (and (= [label] (:source-names route)) (= [field] (get-in route [:row :target-path])))
          (reject! :derived-input-mismatch))))
    (assoc ctx :scoped-inputs routes :inherited-scoped-refs inherited
           ::scoped/snapshot-id (:snapshot-id graph)
           ::scoped/installed-contract (fn [snapshot caller target]
                                         (when-not (= snapshot (:snapshot-id graph)) (reject! :invalid-derived-scope))
                                         (let [own ((::contract graph) caller)]
                                           (if (descriptor/find-node own target) own
                                               ((::inherited graph) caller))))
           :binding-id (fn [scope path] (or (origins [scope path]) (binding-id scope path))))))


(defn- public-origins
  "Derive public rows from free fields reached through the newly linked
   module. An imported name cannot grant access to an installed body."
  [graph local owner labels]
  (when-not (and (map? labels) (seq labels)) (reject! :invalid-public-labels))
  (let [origins (into {}
                      (for [path (keys labels)]
                        (let [_ (when-not (vector? path) (reject! :invalid-public-labels))
                              {[[_ prefix] target] :address :keys [edges]} (scoped-address graph owner path)]
                          (when-not (every? (fn [{:keys [origin-fn-id target-fn-id]}]
                                              (and (local origin-fn-id) (local target-fn-id))) edges)
                            (reject! :invalid-public-labels))
                          [path {:id (reduce ids/binding-id owner (concat prefix target))
                                 :scope-path prefix :target-path target :public-root true}])))]
    (into {}
          (for [[path label] labels]
            [path (if (simple-keyword? label)
                    (assoc (origins path) :public-name (name label))
                    (let [source (when (vector? label) (second label))
                          donor (origins source)]
                      (when-not (and donor (simple-keyword? (labels source)))
                        (reject! :invalid-public-labels))
                      (assoc (origins path) :expression-kind "projection"
                             :projection-scope-path (:scope-path donor)
                             :projection-path (:target-path donor))))]))))


(defn- scoped-options
  [dependencies source {:keys [context-for] :as options}]
  (let [entries (fn [d] (when (map? (:bind d)) (filter (comp vector? key) (:bind d))))
        policies (fn [d]
                   (when (map? (:configure d))
                     (into {} (filter (fn [[path]] (and (vector? path) (next path)))) (:configure d))))
        scoped? (fn [d] (or (contains? d :public-names) (seq (entries d)) (seq (policies d))))]
    (if-not (some scoped? (:fns source))
      options
      (let [local (update source :fns #(mapv (fn [d]
                                               (cond-> (dissoc d :public-names)
                                                 (seq (entries d)) (update :bind scoped/local-form)
                                                 (seq (policies d)) (update :configure (fn [config] (apply dissoc config (keys (policies d))))))) %))
            parsed (module/parse-module-v2 local options)
            linked (inheritance/with-binding-index (record-graph dependencies (:records parsed)))
            graph (assoc linked ::by-owner (group-by :fn-id (vals (:bindings linked)))
                         :snapshot-id (:snapshot-id dependencies)
                         ::contract (memoize #(descriptor/resolve-contract linked %))
                         ::inherited (memoize #(:contract (inheritance/declared-view linked %))))
            definitions (into {} (map (juxt (comp :fn-id context-for) identity)) (:fns source))
            captures (keep (comp ::capture context-for) (:fns source))
            resolve-path (fn [owner path] (first (second (:address (scoped-address graph owner path)))))
            children (reduce-kv (fn [index id _]
                                  (let [[parent & other] (get-in graph [:fns id :parent-ids])]
                                    (if (and parent (empty? other)) (update index parent conj id) index)))
                                {} definitions)
            graph (assoc graph ::origins (capture/origins captures resolve-path definitions) ::children children)
            owners (into #{} (comp (filter #(= :fn (:kind %))) (map :id)) (:records parsed))
            contexts (into {} (for [d (:fns source) :when (scoped? d)
                                    :let [ctx (add-scoped-context graph (context-for d) (entries d) (policies d))]]
                                [(:name d) (cond-> ctx
                                             (contains? d :public-names)
                                             (assoc ::module/public-origins
                                                    (public-origins graph owners (:fn-id ctx) (:public-names d))))]))]
        {:context-for (fn [definition] (or (contexts (:name definition)) (context-for definition)))}))))


(defn parse-derived
  "Read types, native signatures and compositions with a shared input layout.
   The caller provides resolved parent and reference names. All local names
   are derived from the module, including forward references. No prior rows
   of this module are required. Only :definitions are public. Private
   declarations share the same record set but have a separate lookup.
   Type checking is a separate compile step."
  [dependencies names payload {:keys [sha256 namespace-id generated-ids] expected-ns :namespace :as pin}]
  (let [{module-ns :namespace :keys [fns] :as source} (staged/read-pinned-package payload sha256)]
    (format/require-v2! source)
    (when-not (and (string? module-ns) (seq module-ns) (= expected-ns module-ns) (uuid? namespace-id)
                   (every? #{:namespace :input-format :description :fns :private-fns} (keys source))
                   (vector? fns) (seq fns) (every? (comp simple-keyword? :name) fns))
      (reject! :invalid-derived-module))
    (let [private-ids (private-owners source)
          _ (when (and (contains? pin :generated-ids)
                       (not (and (vector? generated-ids)
                                 (= (count generated-ids) (count private-ids))
                                 (= (set generated-ids) (set private-ids)))))
              (reject! :generated-identity-mismatch))
          fns (into fns (:private-fns source))
          source (assoc (dissoc source :private-fns) :fns fns)
          resolved (reduce (fn [result {:keys [name]}]
                             (let [ref (keyword module-ns (clojure.core/name name))]
                               (when (contains? result ref) (reject! :duplicate-derived-name))
                               (assoc result ref (ids/fn-id module-ns name)))) names fns)
          {:keys [contexts graph]} (derived-contexts dependencies namespace-id resolved module-ns fns)
          options {:context-for (fn [definition]
                                  (or (contexts (ids/fn-id module-ns (:name definition)))
                                      (reject! :unknown-derived-declaration)))}
          options (scoped-options dependencies source options)
          parsed (module/parse-module-v2 source options)]
      (check-occupancy! graph parsed)
      (when-not (migration/same-edn? source (module/emit-module-v2 parsed options))
        (reject! :derived-source-drift))
      (let [[public private] (split-at (- (count fns) (count private-ids)) (:definitions parsed))]
        (assoc parsed :definitions (vec public)
               :external-ids (view/external-ids (:records parsed))
               :private-definitions (into {} (map (juxt :fn-id identity)) private))))))


(defn- link-derived
  [dependencies {:keys [records definitions]}]
  (let [graph (update (record-graph dependencies records) :bindings #(group-by :fn-id (vals %)))
        public (into {} (map (juxt (comp :name :source) :fn-id)) definitions)]
    {:public public
     :resolve (fn [label]
                (let [id (or (public label) (reject! :unknown-public-declaration))]
                  {:fn-id id :context (view/collect-frozen id graph)}))}))


(defn- same-dependency
  [existing supplied]
  (when-not (migration/same-edn? existing supplied)
    (reject! :derived-dependency-collision))
  existing)


(defn load-derived
  "Resolve public names into executable closures for compile-boot-stored.
   The optional lookup supplies authorized dependency contexts by UUID
   after parsing. It cannot replace a declared row or a known dependency.
   No prior installation, registry changes or native code loading."
  ([dependencies names payload pin]
   (link-derived dependencies (parse-derived dependencies names payload pin)))
  ([dependencies names payload pin lookup]
   (let [parsed (parse-derived dependencies names payload pin)
         graph (reduce (fn [graph id]
                         (if (contains? (:fns graph) id)
                           graph
                           (let [extra (lookup id)]
                             (when-not (= id (get-in extra [:fns id :id]))
                               (reject! :missing-derived-dependency))
                             (merge-with (partial merge-with same-dependency) graph
                                         (select-keys extra [:fns :fields :members :bindings])))))
                       (select-keys dependencies [:fns :fields :members :bindings])
                       (sort-by str (:external-ids parsed)))]
     (link-derived graph parsed))))
