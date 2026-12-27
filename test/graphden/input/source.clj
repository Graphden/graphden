(ns graphden.input.source
  "Read-only source transition planning over a caller-prepared legacy module.
   Source forms and raw ledgers are private artifacts, not log messages. A
   supported rewrite is not proof of runtime or whole-corpus equivalence."
  (:require
    [clojure.edn :as edn]
    [graphden.input.core :as input]
    [graphden.input.format :as format]
    [graphden.input.list-positions :as positions]
    [graphden.input.migration :as migration]
    [graphden.input.module :as module]
    [graphden.input.public-cell-form :as cell-form]
    [graphden.input.source-annotations :as annotations]
    [graphden.input.source-context :as source-context]
    [graphden.input.source-format :as original]
    [graphden.input.source-forward :as forward]
    [graphden.input.source-list :as source-list]
    [graphden.input.source-mapping :as mapping]
    [graphden.input.source-positional-type :as positional-type]
    [graphden.input.source-public-cells :as public-cells]
    [graphden.input.source-receipts :as precise]
    [graphden.input.source-rename :as rename]
    [graphden.input.source-restored-input :as restored]
    [graphden.input.source-rich-types :as rich]
    [graphden.input.source-surface :as surface]
    [graphden.packages.rebase :as rebase]
    [graphden.packages.records.field-history :as history]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.slot-resolution :as slots]
    [graphden.packages.records.types :as types]
    [graphden.packages.records.wire :as wire]))


(def ^:private type-keys
  [:type :refine :list :union :map :tuple :variant :marker :fn-type])


(defn- definition-key
  [definition]
  [(or (:namespace definition) "") (:name definition)])


(defn- definition-kind
  [definition]
  (cond
    (or (:parent definition) (:parents definition)) :composed
    (some #(contains? definition %) type-keys) :type
    :else :base))


(defn- blocker
  [source code path]
  (cond-> {:code code :definition (definition-key source) :source-path path}
    (:source-file source) (assoc :file (:source-file source))
    (:source-line source) (assoc :line (:source-line source))))


(defn- normalize-source
  [source context]
  (rebase/rewrite-references
    source #(parse/normalize-ref % (:name->id context) (:namespace source))))


(defn- prepared-inline-ref
  [value]
  (if (map? value) (:ref value) value))


(defn- expected-inline-argument
  [source field form body]
  (let [name (:name (parse/inline-declaration body [(:name source) field] (:namespace source)))]
    (if (contains? form :type) {:ref name :type (:type form)} name)))


(defn- alignment-blockers
  "Preparation adds an empty args map and fn-id, and may extract anonymous
   computations. Only that extraction is a recognized semantic difference."
  [source prepared normalized]
  (let [args (or (:args normalized) {})
        prepared-args (:args prepared)
        fields (distinct (concat (keys args) (keys prepared-args)))
        composed? (= :composed (definition-kind source))
        expanded (delay (:args (first (parse/expand-inline-anons-in-module [normalized]))))
        blockers (keep (fn [field]
                         (let [form (get args field)
                               body (when composed? (original/inline-binding-body form))
                               expected (cond
                                          body (expected-inline-argument source field form body)
                                          (and composed? (source-list/has-inline-items? form)) (get @expanded field)
                                          :else form)]
                           (when-not (and (contains? args field) (contains? prepared-args field)
                                          (= expected (get prepared-args field)))
                             (blocker source :inline-identity-or-source-mapping-required [:args field]))))
                       fields)]
    (cond-> (vec blockers)
      (not= (ids/fn-id (:namespace source) (:name source)) (:fn-id prepared))
      (conj (blocker source :prepared-identity-mismatch []))
      (not= (dissoc normalized :args) (dissoc prepared :args :fn-id))
      (conj (blocker source :prepared-source-mismatch [])))))


(defn- parse-one
  [context definition]
  (parse/parse-prepared-module (assoc context :fn-defs [definition])))


(defn- ref-index
  [context]
  (into {} (keep (fn [[ref id]] (when (qualified-keyword? ref) [id ref])))
        (:name->id context)))


(defn with-reference-index
  "Keep the reverse reference index for repeated plans of the same package."
  [context]
  (vary-meta context assoc ::reference-index
             {:names (:name->id context) :refs (ref-index context)}))


(defn- reference-index
  [context]
  (let [{:keys [names refs]} (::reference-index (meta context))]
    (if (and refs (identical? names (:name->id context)))
      refs
      (ref-index context))))


(defn with-local-reference
  "Use an EDN-readable name for one generated declaration in its checked module."
  [context id local]
  (let [names (:name->id context)]
    (when-not (and (uuid? id) (simple-keyword? local)
                   (= id (get names local) (get names (keyword "" (name local)))))
      (throw (ex-info "Generated local reference does not resolve to its original UUID"
                      {:type :input/source-verification :code :unproved-local-reference :fn-id id})))
    (vary-meta context assoc ::reference-index
               {:names names :refs (assoc (reference-index context) id local)})))


(defn- binding-expression
  [binding names]
  (cond
    (:ref-fn-id binding) [:ref (get names (:ref-fn-id binding))]
    (:value-present binding) [:value (:value binding)]
    :else nil))


(def ^:private binding-bookkeeping
  #{:kind :id :fn-id :slot-id :org-id :value :value-present :ref-fn-id})


(def ^:private binding-policy-columns
  #{:type-override-fn-id :required :terminal :description :resolver-fn-id
    :list-append :list-closed :override-kind})


(defn- binding-policy
  "Retain every non-bookkeeping column. Known absent policies are omitted;
   unknown columns survive even when nil so new semantics cannot go unnoticed."
  [binding]
  (into {}
        (remove (fn [[column value]]
                  (or (contains? binding-bookkeeping column)
                      (and (contains? binding-policy-columns column) (nil? value)))))
        binding))


(declare ^:private inline-list-item)


(defn- argument-ledger
  "Resolve through the legacy slot walker, including rename and ref scopes.
   Keep the resulting address even when lowering that address is unsupported."
  [context source definition rows]
  (let [{:keys [name->id defs-by-name]} context
        own-ref (slots/own-ref definition defs-by-name)
        by-slot (into {} (map (juxt :slot-id identity))
                      (filter #(= :binding (:kind %)) rows))
        own-sources (into {} (keep #(when (and (= :slot (:kind %)) (:source-slot-id %))
                                      [(:id %) (:source-slot-id %)])) rows)
        grouped (group-by :kind rows)
        native-links (source-context/native-field-links context definition grouped)
        own (some #(when (= (:fn-id definition) (:id %)) %) (:fn grouped))
        names (::ref-index context)]
    (mapv (fn [[arg value]]
            (if (types/own-slot-declaration? value)
              (let [source-slot-id (get own-sources (ids/slot-id (:fn-id definition) arg))]
                (cond-> {:source-path [:args arg] :kind :declaration :spec (get-in source [:args arg])}
                  source-slot-id (assoc :source-slot-id source-slot-id)
                  (and source-slot-id (contains? native-links (ids/slot-id (:fn-id definition) arg))) (assoc :native-reader? true)))
              (let [[owner field] (slots/resolve-slot-owner own-ref arg defs-by-name value)
                    owner-id (get name->id owner)
                    slot-id (ids/slot-id owner-id field)
                    binding (get by-slot slot-id)
                    body (get-in source [:args arg])
                    target-type (or (slots/slot-type-of owner field defs-by-name)
                                    (slots/rename-source-type owner field defs-by-name))
                    declaring (get defs-by-name owner)
                    positional-origin (when (and (nil? target-type) declaring)
                                        (positional-type/origin context (or ((::original-of context) declaring) declaring)
                                                                declaring ((::records-of context) declaring) field))
                    builder (when (or (:list-append binding) (:list-closed binding))
                              (source-list/trace (assoc context :inline-list-item inline-list-item)
                                                 (::records-of context) (::original-of context)
                                                 definition arg slot-id (:id binding)))
                    rename (rename/origin context definition own grouped arg body)
                    ;; Separate a primitive inherited field from an erased rich
                    ;; declaration or another same-named field in the ref tree.
                    rename (when (and rename (= arg field) (= slot-id (:field-id rename))
                                      (= (:id binding) (ids/binding-id (:id own) slot-id))
                                      (= (cond-> {} (:pin-id rename) (assoc :type-override-fn-id (:pin-id rename))
                                                 (contains? rename :description) (assoc :description (:description rename)))
                                         (binding-policy binding)))
                             rename)
                    pin (when (and (= arg field) (= #{:type-override-fn-id} (set (keys (binding-policy binding)))))
                          (rich/self-pin definition arg rows binding target-type))
                    annotation (annotations/annotation context source rows arg)
                    scoped-annotation (when-not annotation (annotations/reference-annotation context source rows arg))
                    inline-body (original/inline-binding-body body)
                    inline-ref (prepared-inline-ref value)
                    inline-id (when (and inline-body (keyword? inline-ref))
                                (ids/fn-id (:namespace source) inline-ref))]
                (cond-> {:source-path [:args arg]
                         :kind :binding
                         :origin {:fn-id (:fn-id definition)
                                  :slot-id slot-id :binding-id (:id binding)}
                         :target {:owner owner :field field
                                  :type target-type}
                         :expression (if (and inline-id (= inline-id (:ref-fn-id binding)))
                                       [:ref inline-body]
                                       (binding-expression binding names))
                         :policy (binding-policy binding)}
                  (some :source-id (:items (peek (:fragments builder))))
                  (assoc :list-inputs (positions/authored-inputs (:id own) grouped name->id body))
                  builder (merge {:list-builder (dissoc builder :inline-items)}
                                 (source-list/contribution-expression builder body (:namespace source) name->id))
                  positional-origin (assoc :target-type-origin positional-origin)
                  pin (assoc :self-pin pin)
                  annotation (assoc :annotation annotation)
                  scoped-annotation (assoc :scoped-annotation scoped-annotation)
                  rename (assoc :rename rename :expression [:project [(:alias rename)]])
                  (:lexical-certificate rename) (assoc :scope-certificate (:lexical-certificate rename))
                  (:public-copies rename) (assoc :scoped-copies (:public-copies rename))))))
          (:args definition))))


(defn- typed-binding?
  [value]
  (and (map? value) (format/configuration-type? (:type value))
       (or (contains? #{#{:type :ref} #{:type :value}} (set (keys value)))
           (original/inline-binding-body value))))


(defn- field-assertions
  [definition arguments]
  (into {} (keep (fn [{:keys [rename self-pin annotation scoped-annotation source-path]}]
                   (let [spec (get-in definition source-path)
                         annotation (or annotation scoped-annotation)]
                     (when (or self-pin annotation (:pin-id rename) (contains? rename :description) (typed-binding? spec))
                       [[(second source-path)] (if annotation (annotations/configuration annotation)
                                                   (select-keys spec (if rename [:type :description] [:type])))])))) arguments))


(defn- authored-own-field?
  [value]
  (and (types/own-slot-declaration? value) (not (original/inline-binding-body value))))


(defn- source-argument-blockers
  [source renames]
  (into []
        (mapcat (fn [[arg value]]
                  (when (map? value)
                    (cond-> []
                      (contains? value :secret-path)
                      (conj (blocker source :secret-path-binding-required [:args arg]))
                      (and (contains? value :as) (not (contains? renames arg)))
                      (conj (blocker source :rename-projection-required [:args arg]))
                      (and (authored-own-field? value) (not (source-context/own-field-declaration? value)))
                      (conj (blocker source :own-field-declaration-required [:args arg]))
                      (and (not (typed-binding? value)) (not (original/legacy-literal-marker? value))
                           (some #(contains? value %) [:value :ref])
                           (seq (dissoc value :value :ref)))
                      (conj (blocker source :binding-annotations-required [:args arg]))))))
        (:args source)))


(defn- ancestor-definitions
  [definition context]
  (let [defs (:defs-by-name context)]
    (keep #(get defs %) (rest (slots/chain-of (slots/own-ref definition defs) defs)))))


(defn- argument-blockers
  [source entry ancestor-ids]
  (let [{:keys [source-path origin expression policy target annotation scoped-annotation]} entry
        problem #(blocker source % source-path)
        raw (get-in source source-path)
        typed? (or (:self-pin entry) (contains? annotation :type) (contains? scoped-annotation :type)
                   (get-in entry [:rename :pin-id]) (typed-binding? raw))
        inline-body (original/inline-binding-body raw)
        unknown-columns (vec (sort (remove binding-policy-columns (keys policy))))]
    ;; The owner identity is checked separately from the binding's own fn-id:
    ;; binding rows can address free inputs in an arbitrary referenced graph.
    (cond-> (vec (get-in entry [:list-builder :inline-blockers]))
      (and (source-list/has-inline-items? raw) (not (:list-builder entry)))
      (conj (problem :inline-list-item-origin-required))
      (and inline-body (not= [:ref inline-body] expression))
      (conj (problem :inline-reference-mismatch))
      (and (:source-slot-id entry) (not (:native-reader? entry)))
      (conj (problem :field-projection-required))
      (and (= :binding (:kind entry)) (nil? (:binding-id origin)))
      (conj (problem :missing-binding-origin))
      (and (= :binding (:kind entry)) (not (get-in entry [:rename :lexical-certificate])) (not (contains? ancestor-ids (:owner target))))
      (conj (problem :ref-scope-required))
      (and (or (:list-append policy) (:list-closed policy)) (not= :list-builder (first expression)))
      (conj (problem :list-builder-required))
      (get-in entry [:list-builder :record-blocker])
      (conj (problem (get-in entry [:list-builder :record-blocker])))
      (and (get-in entry [:list-builder :blocker]) (not (seq (get-in entry [:list-builder :inline-blockers]))))
      (conj (problem (get-in entry [:list-builder :blocker])))
      (:resolver-fn-id policy)
      (conj (problem :resolver-binding-required))
      (contains? policy :override-kind)
      (conj (problem :legacy-override-kind-required))
      (seq unknown-columns)
      (conj (assoc (problem :unsupported-binding-columns) :columns unknown-columns))
      (and typed? (not (uuid? (:type-override-fn-id policy))))
      (conj (problem :unresolved-binding-type))
      (or (and (contains? policy :type-override-fn-id) (not typed?))
          (and (not annotation) (not scoped-annotation) (not (:rename entry))
               (some #(contains? policy %) [:required :terminal :description])))
      (conj (problem :binding-metadata-required))
      (and (= :binding (:kind entry)) (nil? (:self-pin entry)) (nil? annotation) (nil? scoped-annotation) (nil? expression)
           (not (or (:list-append policy) (:list-closed policy))))
      (conj (problem :non-value-binding-required))
      (and (= :ref (first expression)) (nil? (second expression)))
      (conj (problem :missing-reference-identity)))))


(defn- local-arguments
  [source definition context rows]
  (let [arguments (argument-ledger context source definition rows)
        defs (:defs-by-name context)
        chain (set (slots/chain-of (slots/own-ref definition defs) defs))
        aliases (keep :rename arguments)
        names (into [] (keep (fn [[arg spec]]
                               (let [exposed (:as spec)]
                                 (when (and (simple-keyword? exposed) (not= arg exposed)) exposed))))
                    (:args source))
        collision? (when (seq names)
                     (or (not= (count names) (count (set names)))
                         (some (fn [ancestor] (some #(contains? (:args ancestor) %) names))
                               (cons definition (ancestor-definitions definition context)))))
        ;; The legacy parser emits own fields before renames. Source replay
        ;; compares both memberships and separately verifies any forwarded field.
        rename-fields (when-not collision?
                        (into #{} (keep #(when (:rename %) (second (:source-path %)))) arguments))
        explained-fields (into (set rename-fields)
                               (keep #(when (or (:self-pin %) (:annotation %) (:scoped-annotation %))
                                        (peek (:source-path %))))
                               arguments)
        blockers (concat (when collision? [(blocker source :rename-field-collision [:args])])
                         (source-argument-blockers source explained-fields)
                         (mapcat #(argument-blockers source % chain) arguments))]
    {:arguments arguments :aliases aliases :blockers blockers}))


(defn- inherited-links-proved?
  [owner links aliases certified blockers]
  (let [local (into #{} (map (juxt :alias-id :field-id)) aliases)]
    (or (= links certified)
        ;; Local renames and certified forwarded declarations can coexist.
        ;; Each stored FK must match exactly, including overlapping pairs.
        (and (= (set links) (into local certified))
             (every? (fn [{:keys [code source-path]}]
                       (and (= :field-projection-required code) (= 2 (count source-path))
                            (= :args (first source-path))
                            (contains? certified (ids/slot-id owner (peek source-path)))))
                     blockers)))))


(defn- inherited-fields
  "A scalar projection occupies its destination and exposes its own stable
   alias slot. Prove each stored link against the declaring definition's
   local source lowering before a descendant can use the alias."
  [context ancestor]
  (let [witness (source-context/occupied-reference-alias context ancestor)
        original (or ((::original-of context) ancestor) ancestor)
        ancestor (source-context/compact-reference ancestor witness)
        rows ((::records-of context) ancestor)
        owner-id (ids/fn-id (:namespace ancestor) (:name ancestor))
        owner (some #(when (and (= :fn (:kind %)) (= owner-id (:id %))) %) rows)
        bindings (filter #(= :binding (:kind %)) rows)
        empty-annotations (into #{}
                                (keep (fn [[field spec]]
                                        (when (= {:as field} spec)
                                          (get-in (annotations/annotation context original rows field) [:row :id]))))
                                (:args original))
        links (into {} (keep #(when (and (= :slot (:kind %)) (:source-slot-id %))
                                [(:id %) (:source-slot-id %)])) rows)
        occupied (into (set (vals links))
                       (comp (filter #(or (:value-present %) (:ref-fn-id %) (:terminal %))) (map :slot-id)) bindings)]
    (cond-> {:owner (:id owner) :parents (:parent-ids owner) :occupied occupied :addresses (into [] (comp (remove #(empty-annotations (:id %))) (map :slot-id)) bindings)}
      (seq links)
      (assoc :proven? (let [original (source-context/compact-reference original witness)
                            {:keys [aliases blockers]} (local-arguments original ancestor context rows)
                            certified (merge (get-in context [::source-context/forwarded-parent-links (:id owner)])
                                             (source-context/native-field-links context ancestor (group-by :kind rows)))]
                        (inherited-links-proved? (:id owner) links aliases certified blockers)))
      (contains? (get context ::source-context/transparent-forwarding) owner-id)
      (assoc :transparent-links links))))


(defn- prepare-inherited-fields
  [context]
  (let [states (volatile! {})]
    (letfn [(check
              [ancestor]
              (if-let [entry (find @states ancestor)]
                (let [state (val entry)]
                  (when (= ::checking state)
                    (throw (ex-info "Cyclic inherited field proof"
                                    {:type :input/inherited-field-proof-cycle})))
                  state)
                (do
                  (vswap! states assoc ancestor ::checking)
                  (try
                    (let [state (inherited-fields (assoc context ::inherited-fields check) ancestor)]
                      (vswap! states assoc ancestor state)
                      state)
                    (finally
                      (when (= ::checking (get @states ancestor))
                        (vswap! states dissoc ancestor)))))))]
      (assoc context ::inherited-fields check))))


(defn- shared-implementation?
  [lineage parent-ids]
  (let [owners (set (map :owner lineage))
        roots (filter #(empty? (:parents %)) lineage)
        addresses (mapcat :addresses lineage)]
    (and (= 1 (count roots)) (every? uuid? owners)
         (every? owners parent-ids) (every? owners (mapcat :parents lineage))
         (= (count addresses) (count (set addresses))))))


(defn- inherited-blockers
  [source definition context arguments rows]
  (let [parents (some #(when (= (:id %) (:fn-id definition)) (:parent-ids %)) rows)
        lineage (ancestor-definitions definition context)
        states (mapv (::inherited-fields context) lineage)
        occupied (into #{} (mapcat :occupied) states)
        transformed (filter #(contains? % :proven?) states)
        unproven? (and (seq transformed)
                       (or (some (fn [{:keys [owner proven? transparent-links]}]
                                   (and (not proven?)
                                        (not (and (seq transparent-links)
                                                  (= transparent-links
                                                     (source-context/transparent-parent-links context definition owner))))))
                                 transformed)
                           (not (shared-implementation? states parents))))]
    (cond-> (into []
                  (keep (fn [{:keys [origin source-path]}]
                          (when (contains? occupied (:slot-id origin))
                            (blocker source :inherited-occupancy-required source-path))))
                  arguments)
      unproven? (conj (blocker source :inherited-projection-required [:args])))))


(defn- composed-source
  [source arguments aliases]
  (let [declarations (into (array-map) (filter (comp authored-own-field? val)) (:args source))
        declarations (into (into declarations (map (juxt :alias :declaration)) aliases) (positions/declarations arguments))
        binds (filter #(and (= :binding (:kind %)) (not (:self-pin %)) (not (:annotation %))) arguments)
        lexical (into {} (keep (fn [{:keys [source-path scope-certificate]}]
                                 (when (:lexical-rename scope-certificate) [(second source-path) (:public-path scope-certificate)]))) arguments)
        configuration (into {} (map (fn [[path v]] [(get lexical (first path) path) v])) (field-assertions source arguments))
        bindings (into (array-map)
                       (map (fn [{:keys [source-path expression]}]
                              [(get lexical (second source-path) (second source-path)) expression])) binds)
        bindings (into bindings (for [argument arguments copy (get-in argument [:rename :public-copies])]
                                  [(:public-path copy) [:project (:source-names copy)]]))]
    (cond-> (dissoc source :args)
      (seq declarations) (assoc :input declarations)
      (or (seq bindings) (and (contains? source :args) (empty? declarations) (empty? configuration)))
      (assoc :bind bindings)
      (seq configuration) (assoc :configure configuration))))


(defn- composed-plan
  [source definition context rows]
  (let [{:keys [arguments aliases blockers]} (local-arguments source definition context rows)
        blockers (vec (distinct (concat blockers (inherited-blockers source definition context arguments rows))))]
    {:arguments arguments :blockers blockers
     :proposed (when (empty? blockers) (composed-source source arguments aliases))}))


(declare ^:private lower-inlines)


(defn with-certified-inline
  "Use a verified child proposal when its exact enclosing body is replanned."
  [context {child-id :identity :keys [verification] :as child}]
  (when-not (and (uuid? child-id) (= :authored-source-equivalent verification))
    (throw (ex-info "Unverified inline source certificate"
                    {:type :input/source-verification :code :unverified-inline-certificate :fn-id child-id})))
  (assoc-in context [::certified-inlines child-id] child))


(defn- certified-inline-plan
  [source child context]
  (when-let [{:keys [proposed legacy legacy-leaf] :as certificate} (get-in context [::certified-inlines (:fn-id child)])]
    (let [original (assoc source :description (or (:description source) (:description child)))
          arguments (:arguments legacy)
          names (into {} (keep (fn [{:keys [source-path scope-certificate]}]
                                 (when scope-certificate [(:public-path scope-certificate) (second source-path)]))) arguments)
          shared (into {} (mapcat (fn [{:keys [scope-certificate scoped-copies]}]
                                    (for [copy scoped-copies] [(:public-path copy) (:public-path scope-certificate)]))) arguments)
          owner-readers (when (get-in certificate [:captured-inputs :owner-value?]) (get-in certificate [:captured-inputs :readers]))
          copies (into shared (map (juxt :public-path :source-names)) owner-readers)]
      (when (and (or (seq names) legacy-leaf)
                 (migration/same-edn? (normalize-source original context)
                                      (normalize-source (:source certificate) context)))
        (cond-> {:proposed (cond-> proposed
                             (seq names) (assoc :legacy-scope-names names)
                             (seq copies) (assoc :legacy-scope-copies copies))
                 :arguments arguments :blockers []}
          legacy-leaf (assoc :legacy-leaf legacy-leaf))))))


(defn- inline-child-plan
  [body child context]
  (let [source (assoc body :name (:name child) :namespace (:namespace child))
        original-for (::original-of context)
        context (assoc context ::original-of (fn [definition]
                                               (if (= (:fn-id child) (:fn-id definition))
                                                 source
                                                 (original-for definition))))
        certified (certified-inline-plan source child context)]
    (or certified
        (lower-inlines source child context
                       (composed-plan source child context ((::records-of context) child))))))


(defn- prepared-inline-child
  [context ns-id name]
  (let [[child & duplicates] (or (get (::prepared context) [(or ns-id "") name])
                                 (when (keyword? name)
                                   (when-let [visible (get (:defs-by-name context)
                                                           (keyword (or ns-id "") (clojure.core/name name)))]
                                     [visible])))]
    (when-not (seq duplicates) child)))


(defn- inline-list-item
  [context source [field position] raw prepared-item]
  (let [body (original/legacy-inline? raw)
        ref (prepared-inline-ref prepared-item)
        ns-id (:namespace source)
        path (cond-> [:args field] (map? (get-in source [:args field])) (conj :append) true (conj position))
        err (fn [code problems]
              (throw (ex-info "Unverified inline list item"
                              {:type :input/list-builder :code code
                               :inline-blockers (or problems [(blocker source code path)])})))]
    (when-not (and body (keyword? ref)) (err :inline-list-item-origin-required nil))
    (let [normalized (dissoc (normalize-source (assoc raw :namespace ns-id) context) :namespace)
          expected (parse/inline-declaration normalized [(:name source) field position] ns-id)
          child (prepared-inline-child context ns-id ref)]
      (when-not (and (= (:name expected) ref) child) (err :inline-list-item-origin-mismatch nil))
      (let [{:keys [proposed arguments blockers legacy-leaf]} (when (contains? raw :args) (inline-child-plan raw child context))
            v2 (if (contains? raw :args) (when proposed (original/migrate-inline raw proposed)) raw)]
        (when (seq blockers)
          (err :inline-list-item-declaration-required
               (mapv #(merge % (blocker source (:code %) (into path (:source-path %)))) blockers)))
        (when-not (and v2 (migration/same-edn? raw (original/inline-origin v2))) (err :inline-binding-origin-required nil))
        (cond-> {:ref ref :fn-id (:fn-id child) :inline-body v2 :body raw :arguments arguments}
          legacy-leaf (assoc :legacy-leaf legacy-leaf))))))


(defn- lower-inline-argument
  [source prepared context {:keys [source-path expression] :as argument}]
  (let [body (original/inline-binding-body (get-in source source-path))]
    (if-not (and body (contains? body :args) (= [:ref body] expression))
      argument
      (let [name (prepared-inline-ref (get-in prepared source-path))
            ns-id (:namespace source)
            child (prepared-inline-child context ns-id name)
            problem #(assoc argument :blockers [(blocker source % source-path)])]
        (if (nil? child)
          (problem :missing-inline-declaration)
          (let [{:keys [proposed arguments blockers legacy-leaf]} (inline-child-plan body child context)
                v2 (when proposed (original/migrate-inline body proposed))]
            (cond
              (seq blockers)
              (assoc argument :blockers
                     (mapv #(merge % (blocker source (:code %) (into source-path (:source-path %)))) blockers))
              (not (and v2 (migration/same-edn? body (original/inline-origin v2))))
              (problem :inline-binding-origin-required)
              :else (cond-> (assoc argument :expression [:ref v2] :inline-arguments arguments :inline-fn-id (:fn-id child))
                      legacy-leaf (assoc :inline-legacy-leaf legacy-leaf)))))))))


(defn- lower-inlines
  [source definition context plan]
  (if-not (some #(contains? (original/inline-binding-body %) :args) (vals (:args source)))
    plan
    (let [args (mapv #(lower-inline-argument source definition context %) (:arguments plan))
          blockers (into (:blockers plan) (mapcat :blockers) args)]
      (assoc plan :arguments args :blockers blockers
             :proposed (when (empty? blockers)
                         (reduce (fn [proposal {:keys [source-path expression]}]
                                   (if expression (assoc-in proposal [:bind (second source-path)] expression) proposal))
                                 (:proposed plan) args))))))


(defn- classify
  [source definition context rows]
  (case (definition-kind source)
    :base {:blockers []
           :proposed (cond-> (dissoc source :args)
                       (contains? source :args) (assoc :input (:args source)))}
    :type {:blockers [] :proposed source}
    :composed (lower-inlines source definition context (composed-plan source definition context rows))))


(defn- record-origins
  [rows]
  (mapv #(select-keys % [:kind :id :fn-id :slot-id :source-slot-id :binding-id :position]) rows))


(defn- plan-definition
  [source prepared context]
  (try
    (let [normalized (normalize-source source context)
          alignment (alignment-blockers source prepared normalized)
          rows ((::records-of context) prepared)
          witness (when (empty? alignment) (source-context/occupied-reference-alias context prepared))
          compact (source-context/compact-reference prepared witness)
          classified (when (empty? alignment)
                       (classify (source-context/compact-reference source witness) compact context
                                 (if witness ((::records-of context) compact) rows)))
          blockers (into alignment (:blockers classified))]
      (cond-> {:source source :identity (:fn-id prepared)
               :kind (definition-kind source)
               :status (if (seq blockers) :blocked :supported)
               :blockers blockers
               :legacy {:records rows :rich-input (:args source)
                        :arguments (:arguments classified)}
               :origins (record-origins rows)}
        witness (assoc-in [:legacy :occupied-reference-alias] witness)
        (empty? blockers) (assoc :proposed (:proposed classified))))
    (catch Exception e
      {:source source :status :blocked
       :blockers [(assoc (blocker source :legacy-analysis-failed [])
                         :cause-type (:type (ex-data e)))]})))


(defn plan-module
  "Plan source-only rewrites from ORIGINAL forms and parse/prepare-module's
   complete context (:fn-defs, :name->id, :defs-by-name). The caller performs
   preparation: it registers marker types and is not a pure operation.

   Every original namespace/name must match exactly one prepared definition.
   Unsupported definitions have blockers and no :proposed form. :legacy and
   :source deliberately retain literal data and rich declarations for offline
   verification; log only top-level :blockers/:counts, never the whole result.

   This checks legacy interpretation, not new-loader/runtime equivalence.
   No files, storage, registries or runtime graph are changed. Preparation
   failures before this call remain the caller's responsibility."
  [sources context]
  (let [originals (group-by definition-key sources)
        prepared (group-by definition-key (:fn-defs context))
        planning-context (assoc (rename/prepare-context context)
                                ::records-of (memoize (partial parse-one context))
                                ::original-of (fn [definition]
                                                (let [[original & more] (or (get originals (definition-key definition))
                                                                            (get (::originals-by-id context) (:fn-id definition)))]
                                                  (when-not more original)))
                                ::ref-index (reference-index context)
                                ::prepared prepared)
        planning-context (prepare-inherited-fields planning-context)
        definitions
        (mapv (fn [source]
                (let [key (definition-key source)
                      matches (get prepared key)
                      code (cond
                             (not (keyword? (:name source))) :invalid-definition-identity
                             (some #(contains? source %) [:input :bind :configure]) :already-structured-source
                             (> (count (get originals key)) 1) :duplicate-source-definition
                             (empty? matches) :missing-prepared-definition
                             (> (count matches) 1) :duplicate-prepared-definition)]
                  (if code
                    {:source source :status :blocked :blockers [(blocker source code [])]}
                    (plan-definition source (first matches) planning-context)))) sources)]
    {:format :graphden/structured-input-source-plan-v1
     :definitions definitions
     :blockers (vec (mapcat :blockers definitions))
     :counts (merge {:supported 0 :blocked 0} (frequencies (map :status definitions)))}))


(defn- binding-meaning
  [record]
  (cond-> (select-keys record [:id :fn-id :slot-id :value-present])
    (:type-override-fn-id record) (assoc :type-override-fn-id (:type-override-fn-id record))
    (some? (:description record)) (assoc :description (:description record))
    (:value-present record) (assoc :value (:value record))
    (:ref-fn-id record) (assoc :ref-fn-id (:ref-fn-id record))))


(defn- authored-meaning
  [declaration context bindings]
  {:declaration (dissoc declaration :args :fn-id :namespace)
   :base-args (when (= :base (definition-kind declaration)) (or (:args declaration) {}))
   :context (select-keys context [:fn-id :contract :declaration-records :origin-ledger])
   :bindings (mapv binding-meaning (sort-by :id bindings))})


(defn- ordinary-bindings
  [bindings traces]
  (let [list-ids (set (map (comp :binding-id peek :fragments) (vals traces)))]
    (remove #(contains? list-ids (:id %)) bindings)))


(defn- legacy-authored-meaning
  [definition context bindings arguments]
  (let [traces (source-list/verified-traces arguments)]
    (assoc (authored-meaning definition context (ordinary-bindings bindings traces))
           :list-builders traces
           :asserted-types (update-vals (field-assertions definition arguments) :type))))


(defn- v2-authored-meaning
  [definition parsed {:keys [other-initializers public-cells] :as proof}]
  (let [originals (into {} (keep (fn [{:keys [row] :as origin}] (when row [(:id row) origin]))) (cons proof other-initializers))
        generated (set (map :writer-row public-cells))
        traces (or (:list-builders parsed) {})
        configurations (remove (comp :default val) (:configurations parsed))
        defaults (into #{} (comp (filter (comp :default val)) (map (comp :row val))) (:configurations parsed))
        certified (into (set (map :row (vals (:scoped-inputs parsed))))
                        (comp (map val) (filter :address) (map :row)) configurations)
        lexical-renames (into #{} (comp (map val) (filter :lexical-rename) (map :row)) (:scoped-inputs parsed))
        derived (into defaults (comp (filter #(or (:source-names %) (:copy-of %) (:list-terminal %))) (map :row)) (vals (:scoped-inputs parsed)))
        bindings (mapv (fn [binding]
                         (cond
                           (contains? originals (:id binding))
                           (let [{:keys [row slot-id]} (originals (:id binding))]
                             (when-not (migration/same-edn? row binding)
                               (throw (ex-info "Legacy initializer differs from replay" {:code :legacy-leaf-binding-mismatch})))
                             (assoc (mapping/legacy-binding binding) :slot-id slot-id))
                           (lexical-renames binding)
                           (rename/legacy-binding (:declaration-records parsed) (assoc binding :scope-path []))
                           (contains? certified binding)
                           (mapping/legacy-binding (assoc binding :scope-path []))
                           :else (rename/legacy-binding (:declaration-records parsed) binding)))
                       (remove (into derived generated) (ordinary-bindings (:bindings parsed) traces)))]
    (assoc (authored-meaning definition parsed bindings)
           :list-builders traces
           :asserted-types (into {} (map (fn [[path assertion]] [(get assertion :legacy-path path) (:type assertion)]))
                                 configurations))))


(defn- read-emitted
  [form]
  (edn/read-string {:readers wire/wire-readers}
                   (migration/stable-edn (wire/encode-unreadable-kws form))))


(declare ^:private legacy-inline-meanings)


(defn- legacy-inline-meaning
  [environment ns-id id body arguments]
  (let [child (get-in environment [:definition-by-id id])]
    (when-not child
      (throw (ex-info "Missing legacy inline declaration"
                      {:code :missing-inline-declaration})))
    (let [records ((:records-of environment) child)
          bindings (filterv #(= :binding (:kind %)) records)
          ctx (source-context/declaration-context environment child records bindings)]
      {:origin body
       :meaning (legacy-authored-meaning child ctx bindings arguments)
       :children (legacy-inline-meanings environment (assoc body :namespace ns-id) child arguments)})))


(defn- legacy-inline-argument
  [environment source prepared {:keys [source-path origin inline-arguments list-inline-items]}]
  (let [ns-id (:namespace source)
        slot-id (:slot-id origin)]
    (if-let [body (original/inline-binding-body (get-in source source-path))]
      (let [id (ids/fn-id ns-id (prepared-inline-ref (get-in prepared source-path)))]
        [[[slot-id] (legacy-inline-meaning environment ns-id id body inline-arguments)]])
      (map (fn [[position {:keys [fn-id body arguments]}]]
             [[slot-id position] (legacy-inline-meaning environment ns-id fn-id body arguments)])
           list-inline-items))))


(defn- legacy-inline-meanings
  [environment source prepared arguments]
  (into {} (mapcat (partial legacy-inline-argument environment source prepared)) arguments))


(defn- lexical-inline-origin
  [proof [path child :as entry]]
  (if-let [{:keys [slot-id]} (some (fn [{:keys [row] :as origin}]
                                     (when (and row (= path (:target-path row)) (= (:fn-id child) (:ref-fn-id row))) origin))
                                   (cons proof (:other-initializers proof)))]
    [[slot-id] child]
    entry))


(declare ^:private v2-inline-meanings)


(declare original-owner-context)


(defn- remove-owner-field
  "Remove exactly the independently proven private writer membership when
   comparing an inline's original authored interface and row identities."
  [{:keys [fn-id input-type-id] :as parsed} {:keys [field type row field-type-rows public-inputs public-receipt ignored-formal generated-input? other-initializers required] :or {required true} :as proof}]
  (let [slot (ids/slot-id fn-id field)
        local (ids/fn-slot-id fn-id slot)
        member (migration/derived-id :membership fn-id local)
        records (:declaration-records parsed)
        [declaration] (filter #(= slot (:id %)) records)
        [raw-field] (filter #(= slot (:id %)) (get-in parsed [:contract :fields]))
        required? (if public-receipt (:required proof) required)
        required (cond-> {:type type :required required?} (contains? proof :default) (assoc :default (:default proof)))
        new-ids (into #{slot local member} (map :id) field-type-rows)]
    (when-not (and (every? (set records) field-type-rows)
                   (or public-receipt
                       (and (= :any type) (false? required?)
                            (= 1 (:version ignored-formal)) (= fn-id (:owner ignored-formal))
                            (= field (:field ignored-formal)) (= #{} (:named-readers ignored-formal)))
                       (and generated-input? (= (:id row) (get-in parsed [:origin-ledger :mapping :binding-origins [[fn-id []] [slot]]]))) (and (= [slot] (:target-path row)) (= [] (:scope-path row)) (= fn-id (:fn-id row))))
                   (= [slot (name field) required? nil] ((juxt :id :name :required :source-slot-id) declaration))
                   (= [field type required] ((juxt :name :type :declaration) raw-field))
                   (= #{[:fn-slot member input-type-id slot] [:fn-slot local fn-id slot]}
                      (set (map (juxt :kind :id :fn-id :slot-id) (filter #(contains? #{local member} (:id %)) records))))
                   (= {:fn-id fn-id :id local} (get-in parsed [:origin-ledger :mapping :memberships member])))
      (throw (ex-info "Initializer field membership changed" {:code :owner-value-origin-mismatch})))
    (reduce original-owner-context
            (-> parsed
                (update :declaration-records #(filterv (comp (complement new-ids) :id) %))
                (update-in [:contract :fields] #(filterv (comp (partial not= slot) :id) %))
                (update-in [:contract :type] dissoc field)
                (update-in [:origin-ledger :mapping :memberships] dissoc member)
                (cond-> generated-input? (update-in [:origin-ledger :mapping :binding-origins] dissoc [[fn-id []] [slot]])))
            (concat other-initializers public-inputs))))


(defn- original-owner-context
  [parsed {:keys [caller] :as proof}]
  (cond-> (remove-owner-field parsed proof)
    (seq caller) (remove-owner-field (assoc caller :row {:fn-id (:fn-id parsed) :scope-path []
                                                         :target-path [(ids/slot-id (:fn-id parsed) (:field caller))]}))))


(defn- v2-inline-meaning
  [proofs [path child]]
  (let [proof (get-in proofs [(:fn-id child) :legacy-leaf])
        original (cond-> child (:owner-value? proof) (original-owner-context proof))]
    [path {:origin (original/inline-origin (:inline-body child))
           :meaning (v2-authored-meaning (dissoc (:source child) :bind :input :configure) original proof)
           :children (v2-inline-meanings proofs (:fn-id child) (:inline-definitions child))}]))


(defn- v2-inline-meanings
  [proofs owner inlines]
  (let [proof (get-in proofs [owner :legacy-leaf])
        inlines (remove (fn [[_ child]] (some #(= (:helper-id %) (:fn-id child)) (:public-cells proof))) inlines)
        actual (into {} (comp (map (partial lexical-inline-origin proof)) (map (partial v2-inline-meaning proofs))) inlines)]
    (when-not (= (count inlines) (count actual))
      (throw (ex-info "Inline source sites overlap" {:code :inline-declaration-mismatch})))
    actual))


(defn- verify-inline-children!
  [environment {:keys [source legacy]} prepared v2 proofs]
  (let [expected (legacy-inline-meanings environment source prepared (:arguments legacy))
        actual (v2-inline-meanings proofs (:fn-id v2) (:inline-definitions v2))]
    (doseq [child (rest (tree-seq (comp seq :inline-definitions) (comp vals :inline-definitions) v2))
            :let [id (:fn-id child)
                  proof (get-in proofs [id :legacy-leaf])]
            :when (seq (:public-inputs proof))]
      (let [original (get-in environment [:context ::certified-inlines id])]
        (when-not (and (= :authored-source-equivalent (:verification original)) (= id (:identity original))
                       (= proof (:legacy-leaf original))
                       (migration/same-edn? (sort-by :id (:bindings child)) (sort-by :id (get-in original [:v2 :bindings]))))
          (throw (ex-info "Inline public input readers changed" {:code :inline-public-reader-mismatch})))))
    (when-not (migration/same-edn? expected actual)
      (throw (ex-info "Inline source identities or declarations changed"
                      {:type :input/source-verification :code :inline-declaration-mismatch})))))


(defn- inline-binding-origins
  [environment definition]
  (let [id (ids/fn-id (:namespace definition) (:name definition))]
    (when-let [child (get-in environment [:definition-by-id id])]
      (filterv #(= :binding (:kind %)) ((:records-of environment) child)))))


(defn- child-arguments
  [[_ arguments]]
  (mapcat (fn [{:keys [inline-fn-id inline-arguments inline-legacy-leaf list-inline-items]}]
            (cond-> (mapv (juxt :fn-id :arguments :legacy-leaf) (vals list-inline-items))
              inline-fn-id (conj [inline-fn-id inline-arguments inline-legacy-leaf])))
          arguments))


(defn- inline-proof-index
  [owner arguments legacy-leaf]
  (into {} (map (fn [[id args proof]] [id {:arguments args :legacy-leaf proof}]))
        (tree-seq (comp seq second) child-arguments [owner arguments legacy-leaf])))


(defn- legacy-leaf-context
  [{:keys [binding-id scope fn-id] :as context} {:keys [row slot-id other-initializers caller]} original-bindings]
  (let [result (if (and row (= fn-id (:fn-id row)))
                 (let [[original & more] (filter #(= (:id row) (:id %)) original-bindings)
                       target (:target-path row)]
                   (when-not (and original (empty? more) (= slot-id (:slot-id original))
                                  (= (:id row) (ids/binding-id fn-id slot-id))
                                  (migration/same-edn? (binding-meaning original)
                                                       (binding-meaning (assoc (mapping/legacy-binding row) :slot-id slot-id))))
                     (throw (ex-info "Legacy initializer origin changed" {:code :legacy-leaf-origin-mismatch})))
                   (assoc (cond-> context caller (assoc :verified-initializer {:address [scope target] :slot-id slot-id :row row})) :binding-id (fn [requested-scope path]
                                                                                                                                                  (if (= [scope target] [requested-scope path])
                                                                                                                                                    (:id row)
                                                                                                                                                    (binding-id requested-scope path)))))
                 context)]
    (reduce #(legacy-leaf-context %1 %2 original-bindings) result other-initializers)))


(defn- with-local-reader-ids
  [context readers]
  (if (seq readers)
    (let [ids (into {} (map (juxt :address (comp :id :row))) readers)
          original (:binding-id context)]
      (assoc context :binding-id (fn [scope path] (or (get ids [scope path]) (original scope path)))))
    context))


(defn- new-public-fields
  "Only independently replayed public declarations can introduce new field UUIDs."
  [environment owner proof]
  (when (seq (:public-inputs proof))
    (let [original (get-in environment [:definition-by-id owner])
          existing (set (map :id ((:records-of environment) original)))]
      (into #{} (keep (fn [{:keys [field public-receipt]}]
                        (let [id (ids/slot-id owner field)]
                          (when (and public-receipt (= field (:field public-receipt))
                                     (not (contains? (:args original) field))
                                     (not (existing id))
                                     (not (existing (ids/fn-slot-id owner id))))
                            id)))) (:public-inputs proof)))))


(defn- verification-context
  [environment owner-id proofs bindings]
  (let [type-names (get-in environment [:context :name->id])]
    (fn [v2]
      (let [id (ids/fn-id (:namespace v2) (:name v2))
            {args :arguments legacy-leaf :legacy-leaf generated-cell :generated-cell} (get proofs id)
            [lowered rows] (if generated-cell
                             (let [definition (assoc (:helper-source generated-cell) :fn-id id)]
                               [definition (parse/parse-prepared-module (assoc (:context environment) :fn-defs [definition]))])
                             (source-context/lower-declarations environment v2))
            origins (if generated-cell
                      (conj (filterv #(= :binding (:kind %)) rows)
                            {:kind :binding :id (ids/binding-id id (ids/slot-id (ids/fn-id "core.collections" :get) :default))
                             :fn-id id :slot-id (ids/slot-id (ids/fn-id "core.collections" :get) :default)})
                      (into (if (= owner-id id) bindings (inline-binding-origins environment lowered))
                            (map #(mapping/legacy-binding (:writer-row %))) (:public-cells legacy-leaf)))
            anchors (into {} (mapcat (fn [proof]
                                       (cond-> [[(get-in proof [:row :target-path]) (:slot-id proof)]]
                                         (get-in proof [:caller :public-identity])
                                         (conj [[(ids/slot-id id (:source-field proof))] (:slot-id proof)]))))
                          (cons legacy-leaf (:other-initializers legacy-leaf)))
            public-fields (new-public-fields environment id legacy-leaf)
            virtual-fields (delay (into {} (comp (filter #(and (= :slot (:kind %)) (contains? public-fields (:id %))))
                                                 (map (juxt :id identity)))
                                        (parse/parse-prepared-module (assoc (:context environment) :fn-defs [lowered]))))
            rows (if (:owner-value? legacy-leaf)
                   (mapv (fn [{:keys [kind source-slot-id] :as record}]
                           (cond
                             (and (= :slot kind) (contains? public-fields (:id record)) source-slot-id)
                             (do (when-not (= record (get @virtual-fields (:id record)))
                                   (throw (ex-info "Public field origin changed" {:code :owner-value-origin-mismatch})))
                                 (assoc record :source-slot-id nil))
                             (and (= :slot kind) (contains? anchors [(:id record)]) source-slot-id)
                             (do (when-not (= (anchors [(:id record)]) source-slot-id)
                                   (throw (ex-info "Initializer field origin changed" {:code :owner-value-origin-mismatch})))
                                 (assoc record :source-slot-id nil))
                             :else record)) rows)
                   rows)
            rows (if (get-in legacy-leaf [:caller :public-identity])
                   (let [original (get-in environment [:definition-by-id id])
                         members (into {} (comp (filter #(and (= :fn-slot (:kind %)) (= id (:fn-id %))))
                                                (map (juxt :id :position))) ((:records-of environment) original))
                         fresh (filter #(and (= :fn-slot (:kind %)) (= id (:fn-id %)) (not (contains? members (:id %)))) rows)
                         positions (merge (zipmap (map :id fresh) (range (inc (reduce max -1 (vals members))) (+ (inc (reduce max -1 (vals members))) (count fresh)))) members)]
                     (mapv #(if (and (= :fn-slot (:kind %)) (= id (:fn-id %))) (assoc % :position (get positions (:id %))) %) rows)) rows)]
        (-> (source-list/replay-context (source-context/declaration-context environment lowered rows origins)
                                        (source-list/verified-traces args) args type-names)
            (merge (source-context/scoped-reference-context (assoc environment :inline-proofs proofs) lowered rows args))
            (legacy-leaf-context legacy-leaf origins)
            (with-local-reader-ids (get-in environment [::local-writer-readers id])))))))


(defn- public-cell-environment
  [environment owner anchors cells]
  (let [public-defaults (into {} (keep (fn [{:keys [field public-receipt] :as anchor}]
                                         (when (and public-receipt (contains? public-receipt :default))
                                           [field (select-keys anchor [:type :required :default])]))) anchors)]
    (reduce (fn [environment {:keys [helper-id helper-source]}]
              (when (contains? (:definition-by-id environment) helper-id)
                (throw (ex-info "Existing declaration at a new public cell" {:code :public-cell-declaration-conflict})))
              (let [definition (assoc helper-source :fn-id helper-id)
                    name (keyword (:namespace definition) (clojure.core/name (:name definition)))]
                (-> environment
                    (assoc-in [:definition-by-id helper-id] definition)
                    (assoc-in [:context :name->id name] helper-id)
                    (assoc-in [:context :defs-by-name name] definition))))
            (assoc-in environment [:context :graphden.input.source-context/proven-public-defaults owner] public-defaults)
            cells)))


(defn- reject-fixture!
  [code]
  (throw (ex-info "Invalid fixture" {:type :input/invalid-module :code code})))


(defn- normalize-inline-origin
  [body origin module-namespace normalize-ref]
  (let [resolve-ref #(normalize-ref module-namespace %)
        parents (or (:parents origin) [(:parent origin)])]
    (when-not (every? #(keyword? (resolve-ref %)) parents)
      (reject-fixture! :unresolved-inline-parent))
    (doseq [form (vals (:bind body))]
      (when (and (keyword? form) (resolve-ref form))
        (reject-fixture! :inline-binding-origin-mismatch))
      (when (and (vector? form) (= :ref (first form)) (keyword? (second form))
                 (not (keyword? (resolve-ref (second form)))))
        (reject-fixture! :unresolved-inline-reference)))
    (rebase/rewrite-references origin #(or (resolve-ref %) %))))


(defn- inline-site
  [{:keys [contract scope scoped-inputs]} field position]
  (if (vector? field)
    (let [{:keys [source-path row]} (get scoped-inputs field)
          field-name (peek source-path)
          path (:target-path row)]
      (when-not (and (nil? position) (= [:args field-name] source-path)
                     (simple-keyword? field-name) (= field-name (peek field))
                     (vector? path) (= 1 (count path)) (uuid? (first path))
                     (= "ref" (:expression-kind row)) (uuid? (:ref-fn-id row)))
        (reject-fixture! :unsupported-scoped-inline-declaration))
      {:legacy-field field-name :path path :target-id (:ref-fn-id row)})
    {:legacy-field field :path (:path (input/resolve-address contract scope [field]))}))


(defn- expand-fixture
  [source module-namespace ctx normalize-inline-parent field position body]
  (let [origin (original/inline-origin body)]
    (when-not origin (reject-fixture! :unsupported-inline-declaration))
    (let [{:keys [legacy-field path target-id]} (inline-site ctx field position)
          normalized (normalize-inline-origin body origin module-namespace normalize-inline-parent)
          host (cond-> [(:name source) legacy-field] (some? position) (conj position))
          named (parse/inline-declaration normalized host module-namespace)]
      (doseq [[helper field] (original/inline-public-cells body)]
        (when-not (= helper (cell-form/field-name (ids/fn-id module-namespace (:name named)) field))
          (reject-fixture! :scoped-inline-origin-mismatch)))
      {:path path :target-id target-id
       :child (merge (dissoc named :args) (select-keys body [:bind :input :configure]))})))


(defn- module-options
  [environment owner proofs origins]
  (let [children (for [[id {:keys [legacy-leaf]}] proofs
                       :when (and (not= owner id) (:owner-value? legacy-leaf))]
                   [id legacy-leaf])
        environment (reduce (fn [env [id proof]]
                              (public-cell-environment env id (:public-inputs proof) (:public-cells proof))) environment children)
        proofs (reduce (fn [proofs cell]
                         (assoc proofs (:helper-id cell) {:arguments [] :generated-cell cell}))
                       proofs (mapcat (comp :public-cells second) children))]
    {:context-for (verification-context environment owner proofs origins)
     :normalize-inline-parent (fn [ns-id parent]
                                (let [names (get-in environment [:context :name->id])
                                      ref (parse/normalize-ref parent names ns-id)]
                                  (when (uuid? (get names ref)) ref)))}))


(defn- captured-fields
  [v2 owner {:keys [anchors initializer initializers]} names module-name]
  (let [fields (into [] (comp (filter :owner-value?) (map #(assoc (select-keys % [:field :type]) :required true)))
                     (or initializers [initializer]))
        fields (cond-> fields (:caller initializer) (conj (:caller initializer)))]
    (-> (precise/with-proven-inputs v2 fields names module-name)
        (precise/with-proven-public-inputs anchors names module-name)
        (assoc-in [:origin-ledger :public-inputs]
                  (into {} (keep (fn [{:keys [field public-receipt]}]
                                   (when public-receipt [(ids/slot-id owner field) public-receipt]))) anchors)))))


(defn- with-inline-captured-fields
  [environment v2]
  (cond-> v2
    (seq (:inline-definitions v2))
    (update :inline-definitions update-vals
            (fn [{:keys [fn-id] :as child}]
              (let [child (with-inline-captured-fields environment child)
                    capture (get-in environment [:context ::certified-inlines fn-id :captured-inputs])]
                (if capture
                  (captured-fields child fn-id capture (get-in environment [:context :name->id]) (:namespace child))
                  child))))))


(defn- verify-compact-definition
  [environment definition]
  (let [{definition-id :identity :keys [source proposed legacy legacy-leaf existing-input-projections]} definition
        prepared (get-in environment [:definition-by-id definition-id])
        records (:records legacy)
        bindings (filterv #(= :binding (:kind %)) records)
        legacy-context (source-context/declaration-context environment prepared records bindings)
        _ (doseq [argument (:arguments legacy) :let [field (second (:source-path argument))]
                  :when (get-in environment [:context :graphden.input.source-rename/public-aliases definition-id field])]
            (let [origin (rename/public-alias-origin (:context environment) prepared
                                                     (some #(when (= definition-id (:id %)) %) records)
                                                     (group-by :kind records) field (get-in prepared [:args field]))
                  certificates (into [(:lexical-certificate origin)] (:public-copies origin))]
              (when-not (and origin (= origin (:rename argument))
                             (= (:lexical-certificate origin) (:scope-certificate argument))
                             (= (:public-copies origin) (:scoped-copies argument))
                             (every? #(= [:project (:source-names %)] (get-in proposed [:bind (:public-path %)])) certificates))
                (throw (ex-info "Public alias reader receipt changed" {:code :public-alias-receipt-mismatch})))))
        arguments (cond-> (:arguments legacy)
                    (seq existing-input-projections) (conj {:forwarded-certificates existing-input-projections}))
        proofs (inline-proof-index definition-id arguments legacy-leaf)
        options (module-options environment definition-id proofs bindings)
        proposed-module {:input-format 2 :namespace (:namespace source) :fns [proposed]}
        parsed (module/read-declarations expand-fixture proposed-module options)
        emitted (module/emit-declarations expand-fixture parsed options)
        reread (module/read-declarations expand-fixture (read-emitted emitted) options)
        v2 (first (:definitions reread))
        [lowered] (source-context/lower-declarations environment (assoc (:source v2) :namespace (:namespace v2)))
        legacy-meaning (legacy-authored-meaning prepared legacy-context bindings (:arguments legacy))
        v2-meaning (v2-authored-meaning lowered v2 legacy-leaf)]
    (verify-inline-children! environment definition prepared v2 proofs)
    (when-not (migration/same-edn? (dissoc parsed :definitions) (dissoc reread :definitions))
      (throw (ex-info "Structured source records changed on round trip"
                      {:type :input/source-verification :code :v2-round-trip-mismatch})))
    (when-not (migration/same-edn? legacy-meaning v2-meaning)
      (throw (ex-info "Structured source changed authored meaning"
                      {:type :input/source-verification :code :legacy-v2-meaning-mismatch})))
    (assoc definition :verification :authored-source-equivalent :v2 (with-inline-captured-fields environment v2))))


(defn- verify-standard-definition
  [environment {definition-id :identity :keys [source legacy] :as definition}]
  (let [prepared (get-in environment [:definition-by-id definition-id])
        witness (source-context/occupied-reference-alias (:context environment) prepared)]
    (when-not (= witness (:occupied-reference-alias legacy))
      (throw (ex-info "Reference alias source changed" {:code :reference-alias-origin-mismatch})))
    (if-not witness
      (verify-compact-definition environment definition)
      (let [compact (source-context/compact-reference prepared witness)
            rows-of (:records-of environment)
            records (rows-of compact)]
        (when-not (and (= (:records legacy) (rows-of prepared))
                       (= (get-in prepared [:args (:field witness) :as]) (get-in source [:args (:field witness) :as]))
                       (empty? (alignment-blockers source prepared (normalize-source source (:context environment)))))
          (throw (ex-info "Reference alias declaration changed" {:code :reference-alias-origin-mismatch})))
        (let [result (verify-compact-definition
                       (-> environment (assoc-in [:definition-by-id definition-id] compact)
                           (assoc-in [::source-context/occupied-reference-aliases definition-id] witness))
                       (-> definition (update :source source-context/compact-reference witness)
                           (assoc-in [:legacy :records] records)))]
          (assoc result :source source :legacy legacy))))))


(defn- verify-shared-inputs
  [{:keys [context] :as environment} {id :identity :keys [source legacy implicit-legacy] :as definition}]
  ((requiring-resolve 'graphden.input.source-legacy-readers/check-shared-input!) context id source)
  (when-not (surface/exact-additions? id legacy implicit-legacy)
    (throw (ex-info "Shared input view changed legacy rows" {:code :unproved-shared-input})))
  (let [expanded (surface/declare-fields (get-in environment [:definition-by-id id]))
        context (-> context
                    (assoc :fn-defs [expanded])
                    (update :defs-by-name update-vals #(if (= id (:fn-id %)) expanded %)))
        result (verify-standard-definition (source-context/environment context)
                                           (assoc definition :source (surface/declare-fields source) :legacy implicit-legacy))
        expected (into #{} (comp (mapcat :forwarded-certificates) (map :row)) (:arguments implicit-legacy))
        actual (into #{} (map :row) (vals (get-in result [:v2 :scoped-inputs])))]
    (when-not (and (seq expected) (= expected actual))
      (throw (ex-info "Shared input projection changed" {:type :input/source-verification :code :shared-projection-mismatch})))
    (assoc result :source source :legacy legacy)))


(defn- local-writer-reader?
  [{:keys [original-reader edges address public-path row]}]
  (and original-reader (empty? edges) (= 1 (count public-path))
       (= [(:fn-id row) []] (first address))
       (= (:id row) (migration/derived-id :forwarded-field (:fn-id row) [] (first (:target-path row))))))


(defn- reader-bind-key
  [reader]
  (if (local-writer-reader? reader) (first (:public-path reader)) (:public-path reader)))


(defn captured-input-proposal
  "Write one local input per original environment name and route all of its
   checked readers to the same cell."
  ([proposed anchors readers] (captured-input-proposal proposed anchors readers []))
  ([proposed anchors readers public-cells]
   (when (some #(or (contains? (:bind proposed) (reader-bind-key %)) (contains? (:configure proposed) (:public-path %))) readers)
     (throw (ex-info "Existing capture reader" {:code :capture-reader-already-bound})))
   (public-cells/proposal
     (reduce
       (fn [draft {:keys [field type expression required configuration] :as anchor}]
         (when (or (contains? (:input draft) field) (contains? (:bind draft) field) (contains? (:configure draft) [field]))
           (throw (ex-info "Existing capture field" {:code :capture-field-already-declared})))
         (cond-> (assoc-in draft [:input field] (cond-> {:type type :required (if (contains? anchor :required) required true)}
                                                  (contains? anchor :default) (assoc :default (:default anchor))))
           expression (assoc-in [:bind field] expression)
           configuration (assoc-in [:configure [field]] configuration)))
       (reduce (fn [form {:keys [public-path source-names configuration list-terminal] :as reader}]
                 (if configuration
                   (assoc-in form [:configure public-path] configuration)
                   (assoc-in form [:bind (reader-bind-key reader)] (if list-terminal [:value []] [:project source-names]))))
               proposed readers)
       anchors) readers public-cells)))


(defn- public-input-projections?
  [owner anchors readers]
  (let [public (filterv :public-receipt anchors)
        routed (filterv :public-input? readers)]
    (and (= (set (map :field public)) (set (map (comp first :source-names) routed)))
         (every? (fn [{:keys [field public-receipt]}]
                   (let [selected (filterv #(= [field] (:source-names %)) routed)
                         addresses (mapv #(or (:original-address %) (:address %)) selected)
                         expected (into #{} (map (fn [{:keys [uses slot-id]}] [[owner uses] [slot-id]])) (:readers public-receipt))]
                     (and (= (count selected) (count expected)) (= expected (set addresses))
                          (every? (fn [{:keys [address row]}]
                                    (and (= owner (:fn-id row)) (= address [[owner (:scope-path row)] (:target-path row)])
                                         (= "projection" (:expression-kind row)) (= [] (:projection-scope-path row))
                                         (= [(ids/slot-id owner field)] (:projection-path row)))) selected)))) public))))


(defn- verify-captured-inputs
  [environment {owner :identity :keys [source proposed legacy captured-inputs] :as definition}]
  (let [{:keys [baseline anchors readers initializer initializers owner-value? public-cells joint-writers]} captured-inputs
        cell-plans public-cells
        public-cells (mapv (partial public-cells/resolved-plan (get-in environment [:context :name->id]) source owner) cell-plans)
        initializers (or initializers [initializer])
        leaf (assoc initializer :other-initializers (vec (rest initializers)) :public-cells public-cells
                    :public-inputs (filterv :public-receipt anchors))
        original (get-in environment [:definition-by-id owner])
        records ((:records-of environment) original)
        origins (filterv #(= :binding (:kind %)) records)
        root-bindings (get-in baseline [:v2 :bindings])
        materialized (public-cells/materialized-readers owner readers public-cells)
        scoped (remove local-writer-reader? materialized)
        local (into {} (map (juxt reader-bind-key #(vector :project (:source-names %)))) (filter local-writer-reader? materialized))
        generated (mapv #(merge (select-keys (first readers) [:snapshot-id :owner-parents]) (public-cells/certificate owner %)) public-cells)
        expected (into (set root-bindings) (concat (map :row materialized) (map :row initializers)
                                                   (map :writer-row public-cells) (map (comp :row :raw-projection) public-cells)))
        draft (captured-input-proposal (:proposed baseline) anchors readers public-cells)
        environment (-> (public-cell-environment environment owner anchors public-cells)
                        (assoc-in [:context ::source-context/local-writer-projections owner] local)
                        (assoc-in [::local-writer-readers owner] (filterv local-writer-reader? materialized)))]
    (when-not (and (or joint-writers (not-any? #(or (:list-terminal %)
                                                    (and (:original-address %) (not= (:address %) (:original-address %)))) readers))
                   (or (empty? local) (and joint-writers (get-in environment [:context ::joint-capture-verifiers owner])))
                   (= :authored-source-equivalent (:verification baseline))
                   (= owner (:identity baseline)) (every? #(= owner (get-in % [:row :fn-id])) initializers)
                   (= records (:records legacy))
                   (public-input-projections? owner anchors readers)
                   (or (empty? cell-plans) (= cell-plans (into [] (keep (fn [{:keys [public-receipt]}]
                                                                          (when public-receipt (public-cells/plan source owner public-receipt)))) anchors)))
                   (if (or joint-writers (get-in environment [:context ::joint-capture-verifiers owner]))
                     (when-let [verify (get-in environment [:context ::joint-capture-verifiers owner])]
                       (verify source records captured-inputs))
                     (restored/source-anchors? owner source initializer (filterv (complement :public-receipt) anchors) (filterv (complement :public-input?) readers)
                                               (when (get-in initializer [:caller :public-identity])
                                                 (let [ctx (:context environment)
                                                       roots (:graphden.input.source-legacy-readers/frozen-roots ctx)
                                                       graph ((requiring-resolve 'graphden.input.source-legacy-readers/owner-index) ctx owner)
                                                       binding (some #(when (= (get-in initializer [:row :id]) (:id %)) %) origins)]
                                                   (:public-identity ((requiring-resolve 'graphden.input.source-legacy-readers/restored-public-input)
                                                                      ctx graph owner roots (:source-field initializer) binding))))))
                   (every? (fn [{:keys [field authored public-receipt] :as anchor}]
                             (and (= (get-in source [:args (or (:source-field anchor) field)]) authored)
                                  (or (nil? public-receipt)
                                      (and (not (contains? (:args source) field))
                                           (= (select-keys anchor [:field :type :required :default]) (select-keys public-receipt [:field :type :required :default]))
                                           (= public-receipt
                                              ((requiring-resolve 'graphden.input.source-legacy-readers/public-input-receipt)
                                               (:context environment) owner
                                               (:graphden.input.source-legacy-readers/frozen-roots (:context environment)) field)))))) anchors)
                   (migration/same-edn? draft proposed))
      (throw (ex-info "Captured input source changed" {:code :captured-input-source-mismatch})))
    (let [environment (if (get-in initializer [:caller :public-identity])
                        (update-in environment [:context ::rename/proven-captured-owners] (fnil conj #{}) owner) environment)
          args (mapv (fn [argument]
                       (if (and owner-value? (some #(= [:args (or (:source-field %) (:field %))] (:source-path argument)) initializers))
                         (assoc argument :forwarded-certificates (into (vec scoped) generated))
                         argument))
                     (:arguments legacy))
          proofs (into (inline-proof-index owner args leaf)
                       (map (fn [cell] [(:helper-id cell) {:arguments [] :generated-cell cell}])) public-cells)
          options (if-not owner-value?
                    (let [scoped (into {} (map (juxt :public-path identity)) readers)
                          lexical (into #{} (comp (mapcat (comp rest :edges)) (filter :source-legacy-slot)) readers)
                          context-for (fn [form]
                                        (let [[lowered rows] (source-context/lower-declarations environment form)]
                                          (-> (source-context/declaration-context environment lowered rows origins)
                                              (assoc :scoped-inputs scoped :verified-lexical-edges lexical)
                                              (legacy-leaf-context initializer origins))))]
                      {:context-for context-for})
                    (module-options environment owner proofs origins))
          parsed (module/read-declarations expand-fixture {:input-format 2 :namespace (:namespace source) :fns [proposed]} options)
          reread (module/read-declarations expand-fixture (read-emitted (module/emit-declarations expand-fixture parsed options)) options)
          v2 (first (:definitions reread))
          proof (when owner-value?
                  (let [seen (volatile! (set (get-in baseline [:v2 :declaration-records])))
                        with-type-rows (fn [origin]
                                         (let [rows (into [] (remove @seen)
                                                          (concat (parse/inline-record-rows-for-return-type (:type origin)
                                                                                                            (get-in environment [:context :name->id]))
                                                                  (types/inline-fn-type-rows-from-form (:type origin))))]
                                           (vswap! seen into rows)
                                           (assoc origin :field-type-rows rows)))
                        primary (with-type-rows initializer)
                        others (mapv with-type-rows (rest initializers))
                        public (into (mapv with-type-rows (filter (some-fn :public-receipt :ignored-formal) anchors))
                                     (map (fn [cell]
                                            {:field (:field cell) :type :any :required true :generated-input? true
                                             :row (:writer-row cell)})) public-cells)]
                    (assoc primary :public-inputs public :other-initializers others :public-cells public-cells)))
          context-fields [:contract :declaration-records :origin-ledger]]
      (when-not (and (or (not owner-value?)
                         (migration/same-edn? (select-keys (original-owner-context v2 proof) context-fields)
                                              (select-keys (source-context/declaration-context environment original records origins) context-fields)))
                     (migration/same-edn? parsed reread)
                     (= expected (set (:bindings v2)))
                     (= (count expected) (count (:bindings v2)))
                     (= (into (set (keys (get-in baseline [:v2 :scoped-inputs]))) (comp (remove :configuration) (map :public-path)) (into (vec scoped) generated)) (set (keys (:scoped-inputs v2))))
                     (= (into (set (map :field anchors)) (map :field) public-cells)
                        (into #{} (keep (fn [{:keys [id name]}]
                                          (when (= id (ids/slot-id owner name)) name)))
                              (remove (set (get-in baseline [:v2 :contract :fields])) (:fields (:contract v2))))))
        (throw (ex-info "Captured input records changed" {:code :captured-input-record-mismatch})))
      (cond-> (assoc definition :verification :authored-source-equivalent
                     :v2 (captured-fields v2 owner captured-inputs (get-in environment [:context :name->id]) (:namespace source)))
        owner-value?
        (assoc :legacy-leaf proof :legacy (assoc legacy :arguments args))))))


(defn- verify-definition
  [environment {id :identity :as definition}]
  (if-let [verify (get-in environment [:context ::normalized-verifiers id])]
    (or (when (fn? verify) (verify definition))
        (throw (ex-info "Normalized source changed on staged replay"
                        {:type :input/source-verification :code :normalized-source-mismatch})))
    (cond
      (:captured-inputs definition) (verify-captured-inputs environment definition)
      (:implicit-legacy definition) (verify-shared-inputs environment definition)
      :else (verify-standard-definition environment definition))))


(defn verify-module
  "Verify each supported plan entry with a source-derived v2 resolver.
   Compares declared field contracts, row identities, authored metadata and
   whole-value/ref binding meaning after v2 parse, emit, EDN read and reparse.
   Ancestor declarations come from the frozen prepared context. Ref execution,
   residual interfaces, whole-corpus and database proofs are separate stages.

   Keep the returned v2 rows and contracts private like the source plan.
   Use :counts, :blockers and per-definition :verification for reports."
  [plan context]
  (let [environment (delay (source-context/environment context))
        definitions
        (mapv (fn [{:keys [source status] :as definition}]
                (if (= :supported status)
                  (try
                    (verify-definition @environment definition)
                    (catch Exception failure
                      (let [{:keys [type code path]} (ex-data failure)]
                        (-> definition
                            (dissoc :proposed :verification :v2)
                            (assoc :status :blocked
                                   :blockers [(assoc (blocker source (or code :v2-verification-failed) (or path []))
                                                     :cause-type type)])))))
                  definition))
              (:definitions plan))]
    (assoc plan :definitions definitions
           :blockers (vec (mapcat :blockers definitions))
           :counts (merge {:supported 0 :blocked 0} (frequencies (map :status definitions))))))


(defn omit-forwarded-links
  "Build the declaration with its local fields and original membership intact."
  [{:keys [source legacy] :as entry} field-ids]
  (let [arguments (:arguments legacy)]
    (-> entry
        (assoc :status :supported :blockers [] :proposed (composed-source source arguments (keep :rename arguments)))
        (update-in [:legacy :records]
                   (fn [records]
                     (mapv #(cond-> % (and (= :slot (:kind %)) (contains? field-ids (:id %)))
                                    (dissoc :source-slot-id)) records))))))


(defn forwarded-proofs
  "Locate all authored forwarding origins in a forwarding-only plan view."
  [context entry fields]
  (when-not (and (vector? fields) (seq fields) (= (count fields) (count (set fields)))
                 (= (set (for [field-name fields] [[:args field-name] :field-projection-required]))
                    (set (map (juxt :source-path :code) (:blockers entry))))
                 (= (count fields) (count (:blockers entry))))
    (throw (ex-info "Every implicit local forwarding must be proved together"
                    {:type :input/source-verification :code :incomplete-forwarded-fields})))
  (into [] (mapcat #(forward/verify-forwarded-uses context entry %)) fields))


(defn verify-forwarding-candidate
  "A revised slot needs its immutable source link to validate the field
   receipt. Keep the two input addresses free until a projection is proved."
  [context {owner :identity :as original} fields prepare]
  (let [links (into {} (keep (fn [{:keys [id kind source-slot-id] :as row}]
                               (when (and (= :slot kind) (contains? fields id) (history/token row))
                                 [id source-slot-id])))
                    (get-in original [:legacy :records]))
        candidate (prepare (omit-forwarded-links original (apply disj fields (keys links))))
        context (cond-> context
                  (seq links) (assoc-in [::source-context/composed-owner owner]
                                        {:links links :syntax (select-keys (:proposed candidate) [:parent :parents :input :bind :configure])}))]
    (first (:definitions (verify-module {:definitions [candidate]} context)))))


(defn forwarded-fields-baseline
  "Keep both addresses free for the complete group of structural links.
   Each link must have its own exact legacy field and reference origin."
  [context entry fields]
  (let [proofs (forwarded-proofs context entry fields)]
    {:proofs proofs :entry (verify-forwarding-candidate context entry (set (map :field-id proofs)) identity)}))


(defn forwarded-field-baseline
  "Build the offline owner declaration with both addresses still free.
   The structural proof identifies the one link to project explicitly."
  [context entry field]
  (let [{:keys [proofs entry]} (forwarded-fields-baseline context entry [field])]
    (when-not (= 1 (count proofs))
      (throw (ex-info "Expected one forwarded field occurrence"
                      {:type :input/source-verification :code :nonunique-reference-use})))
    {:proof (first proofs) :entry entry}))


(defn public-forwarding-baseline
  "Keep checked inputs free so the frozen checker can locate all
   physical readers before emitting explicit projections."
  [{:keys [name->id] :as context} entry fields]
  (let [links (mapv #(:slot (forward/linked-declaration entry % name->id)) fields)]
    (verify-forwarding-candidate context entry (set (map :id links)) identity)))


(defn- checked-forwarded-certificate!
  [{:keys [owner-id field-id target-address target-field-id root-use-id projection-id target-fn-id generic-reference list-operand named-leaf? inherited-reader-slot]}
   field {:keys [source-names public-path row address edges] :as certificate}]
  (when-not (and (= [field] source-names) (vector? public-path) (= (inc (count edges)) (count public-path))
                 (= field (peek public-path)) (= (or target-address address) address)
                 (= owner-id (ffirst address)) (= target-field-id (first (second address)))
                 (= root-use-id (first (second (first address))))
                 (= "projection" (:expression-kind row)) (= projection-id (:id row))
                 (= owner-id (:fn-id row)) (= [field-id] (:projection-path row))
                 (= target-fn-id (:target-fn-id (first edges)))
                 (or (nil? list-operand) (= list-operand (:source-list-operand (second edges))))
                 (= named-leaf? (:named-leaf? certificate)) (= inherited-reader-slot (:inherited-reader-slot certificate))
                 (= generic-reference (:generic-reference certificate)))
    (throw (ex-info "Forwarded field differs from its checked projection"
                    {:type :input/source-verification :code :forwarded-certificate-mismatch}))))


(defn with-checked-projections
  "Add one explicit projection for each checked occurrence to the candidate."
  [candidate proofs certificates]
  (when-not (= (count proofs) (count certificates))
    (throw (ex-info "Every forwarded field needs its checked projection"
                    {:type :input/source-verification :code :forwarded-certificate-mismatch})))
  (run! (fn [[proof certificate]] (checked-forwarded-certificate! proof (peek (:source-path proof)) certificate))
        (map vector proofs certificates))
  (let [by-path (reduce (fn [acc [proof certificate]]
                          (update acc (:source-path proof) (fnil conj []) certificate))
                        {} (map vector proofs certificates))]
    (-> candidate
        (update-in [:proposed :bind] (fnil into {}) (map (fn [{:keys [public-path source-names]}]
                                                           [public-path [:project source-names]]) certificates))
        (update-in [:legacy :arguments]
                   (fn [arguments]
                     (mapv (fn [argument]
                             (let [[one & more :as reads] (get by-path (:source-path argument))]
                               (cond
                                 (seq more) (assoc argument :forwarded-certificates reads)
                                 one (assoc argument :scope-certificate one)
                                 :else argument))) arguments))))))


(defn verify-forwarded-projections
  "Check the projection independently, then restore the complete original
   field rows before emitting their precise input contracts."
  [context entry proofs certificates]
  (let [checked (verify-forwarding-candidate context entry (set (map :field-id proofs))
                                             #(with-checked-projections % proofs certificates))]
    (if (= :authored-source-equivalent (:verification checked))
      (let [owner (:identity entry)
            originals (into {} (map (juxt :id identity)) (get-in entry [:legacy :records]))
            links (into {} (map (fn [{:keys [field-id]}]
                                  [field-id (:source-slot-id (get originals field-id))])) proofs)
            canonical (assoc-in checked [:legacy :records] (get-in entry [:legacy :records]))
            canonical-context (assoc-in context [::source-context/composed-owner owner]
                                        {:links links :syntax (select-keys (:proposed checked) [:parent :parents :input :bind :configure])})]
        (first (:definitions (verify-module {:definitions [canonical]} canonical-context))))
      checked)))


(defn rewrite-forwarded-fields
  "Verify the original reference uses before replaying their projections."
  [context entry fields certificates]
  (verify-forwarded-projections context entry (forwarded-proofs context entry fields) certificates))


(defn rewrite-forwarded-field
  "Single-field convenience form of the atomic forwarding replay."
  [context entry field certificate]
  (rewrite-forwarded-fields context entry [field] [certificate]))


(defn- transparent-forwarding
  [owner projections arguments]
  (let [destinations (group-by (comp first :projection-path :row) projections)
        declared (into {} (keep (fn [{:keys [kind source-path source-slot-id]}]
                                  (let [field (peek source-path)]
                                    (when (and (= :declaration kind) (simple-keyword? field)
                                               (= [:args field] source-path) (uuid? source-slot-id))
                                      (let [slot (ids/slot-id owner field)]
                                        (when (contains? destinations slot) [slot [field source-slot-id]]))))))
                       arguments)]
    (when (and (= (set (keys declared)) (set (keys destinations)))
               (every? (fn [[slot [field source]]]
                         (let [reads (get destinations slot)]
                           (and (every? #(and (:named-leaf? %) (nil? (:inherited-reader-slot %))
                                              (= [field] (:source-names %))) reads)
                                (some #(= [source] (get-in % [:row :target-path])) reads))))
                       declared))
      (cond-> {:links (update-vals declared second) :fields (into #{} (map first) (vals declared))}
        (every? (fn [{:keys [address row]}]
                  (and (seq (:scope-path row)) (= address [[owner (:scope-path row)] (:target-path row)]))) projections)
        (assoc :readers (update-vals destinations #(into #{} (map (comp first :target-path :row)) %))
               :occurrences (update-vals destinations #(into #{} (map (comp (juxt :scope-path :target-path) :row)) %)))))))


(defn- with-public-alias-parent
  [context {owner :identity :keys [verification legacy v2]}]
  (let [arguments (filter #(contains? (:rename %) :public-copies) (:arguments legacy))]
    (if (empty? arguments)
      context
      (let [checked (rename/prepare-context context)
            records (:records legacy)
            own (some #(when (= owner (:id %)) %) records)
            witnesses (get-in context [::rename/public-aliases owner])
            links (into {} (map (fn [{:keys [source-path rename]}]
                                  (let [field (second source-path)
                                        definition (get-in witnesses [field :definition])
                                        origin (graphden.input.source-rename/public-alias-origin
                                                 checked definition own (group-by :kind records) field (get-in definition source-path))
                                        certificates (into [(:lexical-certificate origin)] (:public-copies origin))
                                        input (some #(when (= (:alias-id origin) (:id %)) %) (get-in v2 [:contract :fields]))]
                                    (when-not (and (= :authored-source-equivalent verification) origin (= origin rename)
                                                   (= (:declaration origin) (:declaration input))
                                                   (every? #(= (:row %) (get-in v2 [:scoped-inputs (:public-path %) :row])) certificates))
                                      (throw (ex-info "Unverified public alias parent" {:code :public-alias-parent-required})))
                                    [(:alias-id origin) (:field-id origin)]))) arguments)
            prior (get-in context [::source-context/forwarded-parent-links owner])]
        (when (some (fn [[field target]] (and (contains? prior field) (not= target (get prior field)))) links)
          (throw (ex-info "Conflicting public alias parent" {:code :public-alias-parent-required})))
        (assoc-in context [::source-context/forwarded-parent-links owner] (merge prior links))))))


(defn- with-forwarded-parent*
  "Allow descendants to read the legacy declaration under an already verified
   forwarding proof. Bind only the exact original local and destination IDs."
  [context {owner-id :identity :keys [verification v2 legacy implicit-legacy proposed]}]
  (let [projections (filter #(or (:source-names %) (:lexical-source-names %)) (vals (:scoped-inputs v2)))
        rows (set (:bindings v2))
        terminal? (some #(and (:named-leaf? %) (nil? (:inherited-reader-slot %))) projections)
        pairs (into #{} (map (fn [{:keys [row inherited-reader-slot]}]
                               [(first (:projection-path row)) (or inherited-reader-slot (first (:target-path row)))]))
                    projections)
        links (into {} pairs)]
    (when-not (and (= :authored-source-equivalent verification) (uuid? owner-id) (seq links)
                   (or terminal? (= (count links) (count pairs)))
                   (every? (fn [{:keys [inherited-reader-slot named-leaf? row]}]
                             (or (nil? inherited-reader-slot)
                                 (and named-leaf?
                                      (some (fn [{:keys [kind source-path source-slot-id]}]
                                              (and (= :declaration kind) (= inherited-reader-slot source-slot-id)
                                                   (= [:args (second source-path)] source-path)
                                                   (= [(ids/slot-id owner-id (second source-path))] (:projection-path row))))
                                            (:arguments legacy)))))
                           projections)
                   (every? (fn [{:keys [row]}]
                             (and (contains? rows row) (= "projection" (:expression-kind row))
                                  (= owner-id (:fn-id row)) (empty? (:projection-scope-path row))
                                  (= 1 (count (:projection-path row)) (count (:target-path row)))))
                           projections))
      (throw (ex-info "Cannot reuse an unchecked parent forwarding"
                      {:type :input/source-verification :code :forwarded-parent-required})))
    (if terminal?
      (if-let [proof (transparent-forwarding owner-id projections (:arguments legacy))]
        (assoc-in context [::source-context/transparent-forwarding owner-id] proof)
        context)
      (cond-> (assoc-in context [::source-context/forwarded-parent-links owner-id]
                        (if implicit-legacy
                          (select-keys links (into #{} (keep #(when (= :slot (:kind %)) (:id %))) (:records legacy)))
                          links))
        (some (fn [{:keys [composed-reader? inherited-reader-slot row]}]
                (and composed-reader? (= [inherited-reader-slot] (:target-path row)) (contains? rows row)))
              (mapcat :forwarded-certificates (:arguments legacy)))
        (assoc-in [::source-context/composed-owner owner-id] {:links links :syntax (select-keys proposed [:parent :parents :input :bind :configure])})))))


(defn with-forwarded-parent
  "Reuse independently checked forwarding and public-alias links in descendants."
  [context {owner :identity :keys [legacy v2 proposed] :as entry}]
  (let [context (with-public-alias-parent (with-forwarded-parent* context entry) entry)
        projected (into #{} (keep (comp first :projection-path :row)) (vals (:scoped-inputs v2)))
        originals (into {} (map (juxt :id identity)) (:records legacy))
        links (into {} (keep (fn [{:keys [kind source-path source-slot-id]}]
                               (when (and (= :declaration kind) (= [:args (second source-path)] source-path)
                                          (simple-keyword? (second source-path)) (uuid? source-slot-id))
                                 (let [field (ids/slot-id owner (second source-path))]
                                   (when (and (projected field) (= source-slot-id (:source-slot-id (get originals field))))
                                     [field source-slot-id]))))) (:arguments legacy))]
    (cond-> context
      (seq links) (assoc-in [::source-context/composed-owner owner]
                            {:links links :syntax (select-keys proposed [:parent :parents :input :bind :configure])}))))
