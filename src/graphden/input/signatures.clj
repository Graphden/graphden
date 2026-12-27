(ns graphden.input.signatures
  "Canonical input facts for the existing signature engine. Implementation
   argument paths are explicit ABI provenance, never inferred from field names."
  (:require
    [clojure.string :as str]
    [graphden.input.callback-map :as callback-map]
    [graphden.input.checking :as checking]
    [graphden.input.conditional-reads :as conditional]
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.host-callable :as host]
    [graphden.input.lazy-list-abi :as lazy-list]
    [graphden.input.list-operand-reads :as operand-reads]
    [graphden.input.lookup-abi :as lookup-abi]
    [graphden.input.metadata :as metadata]
    [graphden.input.native-schema :as native]
    [graphden.input.nullable-operands :as nullable-operands]
    [graphden.input.optional-get :as optional-get]
    [graphden.input.projections :as projections]
    [graphden.input.surface :as surface]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.reference :as reference]
    [graphden.types.validator :as validator])
  (:import
    (java.nio.charset
      StandardCharsets)
    (java.util
      UUID)))


(defn use-id
  "Internal lookup identity for one use. Never an authored or stored fn ID."
  [[owner use-path]]
  (UUID/nameUUIDFromBytes
    (String/.getBytes (str "graphden.input.signature/" owner "/" (str/join "/" use-path))
                      StandardCharsets/UTF_8)))


(defn local-type-rules?
  "A frozen closure can run audited callbacks that use its binding facts and
   frozen type/signature policy. Missing signature lookups must remain
   conservative. Callbacks with other state or I/O dependencies need proof."
  [signature]
  (every? (fn [[rule callback]]
            (or (nil? callback)
                (true? (:graphden.input/local-type-rule (meta callback)))
                (identical? (get-in signature [:local-type-rule-evidence rule]) callback)))
          (select-keys signature [:return-type-rule :slot-types-rule :nav-types-rule])))


(defn validated-type-argument
  "An audited rule can use a bound argument as a runtime type declaration."
  [entry]
  (get (meta (:return-type-rule entry)) :graphden.input/validated-type-argument))


(defn- check-rule-type!
  [entry bindings]
  (when-let [argument (validated-type-argument entry)]
    (let [{:keys [value value-present]} (get bindings argument)]
      (when (and value-present (some? value) (not (types/primitive? value)))
        ;; The native rule conservatively falls back for unsupported types.
        ;; A missing frozen alias cannot establish that the legacy rule did so.
        (try (validator/checked-type value)
             (catch clojure.lang.ExceptionInfo _
               (context/reject! :rule-type-source-required {:fn-id (:fn-id entry)})))))))


(defn- names-at
  [contract path]
  (mapv (fn [length] (:name (descriptor/node-at contract (subvec path 0 length))))
        (range 1 (inc (count path)))))


(defn- read-type
  [rich names]
  (if (empty? names)
    rich
    (let [base (cond
                 (types/marker-type? rich) (types/marker-inner rich)
                 (types/refine-type? rich) (types/refine-base rich)
                 :else rich)]
      (types/taint-with-secret-if-tainted
        {:container {:type rich}}
        (cond
          (not= base rich) (read-type base names)
          (types/record-type? base) (read-type (get base (first names) :null) (subvec names 1))
          (types/union-type? base) (types/make-union (map #(read-type % names) (types/union-members base)))
          (types/map-type? base) (read-type (types/map-val base) (subvec names 1))
          :else :any)))))


(defn- project-fact
  [fact names]
  (if (empty? names)
    fact
    (cond-> {:type (read-type (:type fact) names) :effects (:effects fact #{}) :free? (:free? fact)}
      (:value-present fact)
      (assoc :value (get-in (:value fact) names) :value-present true))))


(def ^:private native-list-id (ids/fn-id "core.collections" :list))
(def ^:private native-list-argument {:items [(ids/slot-id native-list-id :items)]})


(defn- checked-list-elements
  "Use only the ordered operands of a verified generated builder whose tail
   is statically empty or itself a checked list. Native list passes its
   checked :items through unchanged. Values are never evaluated."
  [{:keys [signature signature-source]}]
  (let [facts (:resolved-bindings signature)
        {:keys [base-fn-id argument-paths root-entry generated-list]} signature-source]
    (if-let [operands (:operands generated-list)]
      (let [prefix (mapv facts operands)
            tail (:tail facts)
            tail-elements (if (and (:value-present tail) (= [] (:value tail)))
                            []
                            (:list-elements tail))]
        (when (and (vector? tail-elements) (every? :type prefix))
          (into (mapv #(select-keys % [:type :value-present :value :list-elements]) prefix) tail-elements)))
      (when (and (= native-list-id base-fn-id (:fn-id root-entry))
                 (= "core.collections" (:namespace root-entry)) (= :list (:name root-entry))
                 (= #{} (:effects root-entry))
                 (= native-list-argument argument-paths))
        (get-in facts [:items :list-elements])))))


(def ^:private string-join-id (ids/fn-id "core.strings" :str))
(def ^:private string-join-path [(ids/slot-id string-join-id :parts)])


(defn- dependency-at
  [{:keys [dependencies] ::surface/keys [dependency-indices]} address]
  (if dependency-indices
    (get dependencies (get dependency-indices address))
    (some #(when (= address (:from %)) %) dependencies)))


(defn- nonblank-join?
  [graph scope {:keys [base-fn-id root-entry argument-paths]}]
  (when (and (= string-join-id base-fn-id (:fn-id root-entry))
             (= ["core.strings" :str {:parts [:list :any]} :text #{}]
                ((juxt :namespace :name :args :return :effects) root-entry))
             (= {:parts string-join-path} argument-paths))
    (let [address [scope string-join-path]
          bound (get-in graph [:scopes (second scope) :bindings address])
          {:keys [binding-id origin-fn-id]} bound
          {:keys [to target-fn-id mode]} (dependency-at graph address)
          node (get-in graph [:scopes (second to)])
          builder (:signature-source node)
          {:keys [owner-id operands]} (:generated-list builder)]
      (and (= :value mode (get-in bound [:reference :mode])) (uuid? binding-id)
           (= to [(first scope) (conj (second scope) binding-id)])
           (= target-fn-id (:fn-id node) (:base-fn-id builder) (get-in bound [:expression :fn-id]))
           (= owner-id origin-fn-id) (uuid? owner-id)
           (some (fn [operand]
                   (let [part (get-in node [:bindings [to (get-in builder [:argument-paths operand])]])
                         {:keys [kind value]} (:expression part)]
                     (and (= :value kind) (= :literal (get-in part [:reference :mode]))
                          (string? value) (re-find #"\S" value)))) operands)))))


(defn- empty-cond-append?
  [graph scope implementation clauses]
  (when (and (= :cond (get-in implementation [:root-entry :name]))
             (= (ids/fn-id "core.logic" :cond) (:base-fn-id implementation))
             (= [] (:list-elements clauses)))
    (let [address (:address clauses)
          {:keys [mode to]} (dependency-at graph address)
          child (get-in graph [:scopes (second to)])
          tail (get-in child [:signature :resolved-bindings :tail])]
      (and (= :value mode) (= address [scope (get-in implementation [:argument-paths :clauses])])
           (lazy-list/empty-append? (get-in child [:signature-source :generated-list]))
           (true? (:value-present tail)) (= [] (:value tail))))))


(defn reference-signature
  "Use a proved nonblank string only at the read that demands the refinement."
  [graph scope expected]
  (let [{:keys [signature signature-source]} (get-in graph [:scopes (second scope)])]
    (cond-> signature
      (and (= expected [:refine :text [:matches "\\S"]]) (= :text (:return signature))
           (nonblank-join? graph scope signature-source))
      (assoc :return expected))))


(defn- reference-fact
  [graph {:keys [address expression reference dispatch-type expected-type] :as binding}]
  (let [mode (:mode reference)
        target-scope (:to (dependency-at graph address))
        target-node (get-in graph [:scopes (second target-scope)])
        signature (reference-signature graph target-scope expected-type)
        reference (cond
                    (= :resolved-value mode) (assoc reference :actual-type (:return signature))
                    (and signature (= :ref (:kind expression)) (not (:capture-resolved? reference)))
                    (callback-map/classify-reference (:host-selector? binding) (or dispatch-type expected-type) signature)
                    :else reference)
        mode (:mode reference)
        expected-callable (reference/expected-callable (or dispatch-type expected-type))
        reference (cond-> reference
                    (and (= :graph-callable mode) (not (:capture-resolved? reference))
                         (types/fn-type? expected-callable))
                    (update :actual-type #(reference/call-site-contract expected-callable % signature)))
        actual (or (:callable-type reference) (:actual-type reference))]
    (case mode
      ;; A checked literal inhabits the refinement the binding checker
      ;; proved. Keep its concrete base (including any markers) when the
      ;; expected contract would erase precision or is still deferred.
      :literal (let [proof (get-in graph [:scopes (second (first address)) :proofs address])
                     type (if (and (= :checked (:status proof)) (types/refine-type? expected-type)
                                   (= actual (types/refine-base expected-type)))
                            expected-type actual)]
                 {:type type :value (:value expression) :value-present true :effects #{}})
      :identity {:type :fn-ref :value (:fn-id expression) :value-present true :effects #{}}
      (:value :callable-producer :graph-callable :resolved-value)
      (do
        (when-not (and target-scope signature (set? (:effects signature)))
          (context/reject! :reference-signature-required {:address address}))
        (let [list-elements (when (= :value mode) (checked-list-elements target-node))]
          ;; A projected consumer may be inferred before the enclosing
          ;; writer. Use the inferred producer signature for the same
          ;; guard proof that will be required again at the writer.
          (cond-> {:type (or (:selected-read-type binding) (:literal-result-type binding) (:guarded-read-type binding)
                             (metadata/asserted-read-type (get-in graph [:scopes (second (first address))]) binding actual)
                             (when (and (= :value mode) (vector? expected-type) (= :union (first expected-type)) (not= actual expected-type)
                                        (::conditional/implementations graph))
                               (conditional/guarded-type-expression graph (::conditional/implementations graph)
                                                                    (second (first address)) (assoc binding :reference reference)))
                             actual)
                   :effects (:effects signature) :reference-address address
                   (if (= :graph-callable mode) :bound-ref :ref) (use-id target-scope)}
            (and (= :graph-callable mode) (true? (:capture-resolved? reference)))
            (assoc :checked-callback? true)
            list-elements (assoc :list-elements list-elements))))
      (context/reject! :reference-mode-required {:address address :mode mode}))))


(defn- present-projection
  [graph {:keys [address reference]}]
  (when (= :projection (:mode reference))
    (when-let [index (get (::surface/dependency-indices graph) (:source reference))]
      (projections/identity-presence graph (get (:dependencies graph) index) address (:actual-type reference)))))


(defn binding-facts
  "Resolve rule facts for explicit ABI paths from canonical bindings and cell
   routes. Literal maps remain data. Whole-record reads retain content markers;
   partial records expose a literal only when every field is statically known.
   A free argument has no value key. A bound nil has :value nil and
   :value-present true and is absent from :free-arguments.
   This function neither invokes references nor reads a registry."
  [graph scope argument-paths]
  (when-not (and (map? argument-paths) (every? keyword? (keys argument-paths))
                 (every? #(and (vector? %) (every? uuid? %)) (vals argument-paths)))
    (context/reject! :implementation-paths-required {:scope scope}))
  (let [routes (into {} (map (juxt :from :source)) (:input-routes graph))
        cache (volatile! {})]
    (letfn [(fact
              [[scope path :as address] pending]
              (when (contains? pending address)
                (context/reject! :signature-fact-cycle {:address address}))
              (or (get @cache address)
                  (let [node (get-in graph [:scopes (second scope)])
                        contract (:configured-contract node)
                        field (descriptor/node-at contract path)
                        pending (conj pending address)
                        bound (some (fn [length]
                                      (let [prefix (subvec path 0 length)
                                            entry (get-in node [:bindings [scope prefix]])]
                                        (when entry [prefix entry])))
                                    (range (count path) -1 -1))
                        routed (some (fn [length]
                                       (let [prefix (subvec path 0 length)]
                                         (when-let [source (get routes [scope prefix])]
                                           [prefix source])))
                                     (range (count path) -1 -1))
                        resolved (some (fn [length]
                                         (let [prefix (subvec path 0 length)]
                                           (when-let [argument (get-in graph [:resolver-arguments [scope prefix]])]
                                             [prefix argument])))
                                       (range (count path) -1 -1))
                        result
                        (cond
                          resolved
                          (let [[prefix argument] resolved]
                            (project-fact {:type (:actual-type argument) :value (:value argument)
                                           :value-present true :effects #{}}
                                          (subvec (names-at contract path) (count prefix))))
                          bound
                          (let [[prefix entry] bound
                                source (get-in entry [:reference :source])
                                base (if source (fact source pending) (reference-fact graph entry))
                                base (if-let [present (present-projection graph entry)]
                                       (assoc base :type (:actual-type present))
                                       (if-let [arm (and source (lookup-abi/projected-map-arm graph (:address entry)))]
                                         (assoc base :type arm) base))
                                names (subvec (names-at contract path) (count prefix))
                                binder (or (:outer-parameter-binder entry)
                                           (when (and (= scope (first source)) (= 1 (count prefix) (count (second source))))
                                             (:outer-parameter-binder base)))]
                            (cond-> (dissoc (project-fact base names) :outer-parameter-binder)
                              (and binder (empty? names) (:free? base) (= binder (:type base)))
                              (assoc :outer-parameter-binder binder)))
                          routed
                          (let [[prefix source] routed
                                names (subvec (names-at contract path) (count prefix))]
                            (dissoc (project-fact (fact source pending) names) :outer-parameter-binder))
                          (:fields field)
                          (let [children (mapv (fn [child]
                                                 [child (fact [scope (conj path (:id child))] pending)])
                                               (:fields field))
                                shaped (reduce (fn [tree [child info]]
                                                 (descriptor/update-node tree [(:id child)] #(assoc % :type (:type info))))
                                               field children)]
                            (cond-> {:type (:type shaped)
                                     :effects (reduce into #{} (map (comp :effects second) children))
                                     :free? (boolean (some (comp :free? second) children))}
                              (every? (comp :value-present second) children)
                              (assoc :value (into {} (map (fn [[child info]] [(:name child) (:value info)])) children)
                                     :value-present true)))
                          :else {:type (descriptor/read-type-at contract path) :effects #{} :free? true})]
                    (vswap! cache assoc address result)
                    result)))]
      (let [facts (into {} (map (fn [[argument path]] [argument (fact [scope path] #{})])) argument-paths)]
        {:bindings-info (into {} (map (fn [[argument info]]
                                        [argument (assoc (dissoc info :effects :free?)
                                                         :address [scope (get argument-paths argument)])])) facts)
         :argument-effects (update-vals facts :effects)
         :free-arguments (into #{} (keep (fn [[argument info]] (when (:free? info) argument))) facts)}))))


(defn with-inference-view
  "Index the existing signatures once for the ordered inference of this graph."
  [ctx graph]
  (let [view (or (:signature-view ctx) {:by-id (:signatures ctx) :by-name {}})
        owner (first (:root-scope graph))
        uses (into {} (keep (fn [[path node]]
                              (when-let [signature (:signature node)]
                                [(use-id [owner path]) signature])))
                   (:scopes graph))]
    (assoc graph ::inference-view {:view (update view :by-id into uses)
                                   :use-ids (set (keys uses))
                                   :incoming (reduce-kv (fn [m i edge] (assoc m (:to edge) i))
                                                        {} (:dependencies graph))})))


(defn install-inferred-signature
  "Retain the finished use for later consumers without rebuilding its registry view."
  [graph path signature]
  (let [id (use-id [(first (:root-scope graph)) path])]
    (-> graph
        (assoc-in [:scopes path :signature] signature)
        (assoc-in [::inference-view :view :by-id id] signature)
        (update-in [::inference-view :use-ids] conj id))))


(defn- frozen-view
  [ctx graph base-fn-id root-entry]
  (let [{:keys [view use-ids]} (or (::inference-view graph)
                                   (::inference-view (with-inference-view ctx graph)))
        name (:name root-entry)
        previous (get-in view [:by-name name])]
    (when (and name previous (not= previous base-fn-id))
      (context/reject! :ambiguous-signature-root {:base-fn-id base-fn-id}))
    (cond-> view
      (not (contains? use-ids base-fn-id)) (assoc-in [:by-id base-fn-id] root-entry)
      name (assoc-in [:by-name name] base-fn-id))))


(defn- declared-effects
  [{:keys [id expects-effects]}]
  ;; Versioned rows store the authored keyword set as a JSON array of names.
  (when-not (and (or (vector? expects-effects) (set? expects-effects))
                 (every? #(and (or (string? %) (keyword? %))
                               (contains? types/known-effect-categories (keyword %))) expects-effects))
    (context/reject! :invalid-effect-contract {:fn-id id}))
  (into #{} (map keyword) expects-effects))


(defn- declared-return
  [ctx {:keys [id return-type-fn-id]}]
  (if-let [trusted (native/return-type ctx {:id id :return-type-fn-id return-type-fn-id})]
    trusted
    (if-let [witness (get-in ctx [:source-return-types [id return-type-fn-id]])]
      (if (descriptor/stored-source-return-type? witness return-type-fn-id (:alias-ids ctx))
        (types/resolve-alias witness)
        (context/reject! :return-type-witness-mismatch {:fn-id id :type-id return-type-fn-id}))
      (:type (descriptor/resolve-descriptor ctx return-type-fn-id)))))


(defn- declared-binder-renaming
  [node scope implementation-scope root-entry argument-paths declarations]
  (reduce-kv
    (fn [renaming argument {:keys [id type]}]
      (let [path (get argument-paths argument)
            rich (types/resolve-alias type)
            declared (when (= [id] path) (descriptor/node-at (:declared-contract node) path))
            configured (when declared (descriptor/node-at (:configured-contract node) path))]
        ;; A frozen base field and its unchanged inherited declaration share
        ;; a binder. Shape equality alone, another field, or an overlay does
        ;; not prove that an implementation variable names that binder.
        (if (and declared (= rich (get-in root-entry [:args argument]) (:type declared))
                 (= (variables/type-in-scope scope rich) (:type configured)))
          (merge renaming (variables/value-renaming implementation-scope scope rich))
          renaming)))
    {} declarations))


(defn- explicit-native-pin-renaming
  [node scope implementation-scope root-entry argument-paths declarations]
  (let [instances
        (mapcat (fn [[argument {:keys [id type]}]]
                  (let [path (get argument-paths argument)
                        rich (types/resolve-alias type)]
                    (when (and (= [id] path) (= rich (get-in root-entry [:args argument]))
                               (= id (:id (descriptor/node-at (:declared-contract node) path))))
                      (when-let [instance (metadata/native-pin-instance node scope path rich)]
                        ;; An explicit Any domain guards data but supplies no
                        ;; inference evidence for a shared native binder. Keep
                        ;; that binder available to checked callback inference.
                        (keep (fn [[variable type]]
                                (when-not (= :any type)
                                  [(variables/type-in-scope implementation-scope variable) type]))
                              (:substitution instance)))))) declarations)]
    ;; Distinct explicit domains for one binder need a separate joint proof.
    ;; Do not pick a declaration order or erase either constraint.
    (into {} (keep (fn [[variable pairs]]
                     (let [domains (set (map second pairs))]
                       (when (= 1 (count domains)) [variable (first domains)]))))
          (group-by first instances))))


(defn- projected-key-type
  [bound {:keys [type value value-present]}]
  (let [expected (:expected-type bound)
        collection (types/strip-null expected)]
    (when (and (= :projection (get-in bound [:reference :mode]))
               (= expected (get-in bound [:reference :actual-type]))
               (not (types/type-any? types/type-var? expected))
               (or (= type expected)
                   ;; A materialized literal can have a more precise record
                   ;; type. Check all its entries against the projected map.
                   (and (types/map-type? collection) (types/record-type? type)
                        (not (types/type-any? types/type-var? type)) value-present (map? value)
                        (try (validator/validate! expected value) true
                             (catch clojure.lang.ExceptionInfo _ false)))))
      (cond (types/record-type? collection) :any
            (types/map-type? collection) (types/map-key collection)))))


(def ^:private coalesce-id (ids/fn-id "core.logic" :coalesce))
(def ^:private keys-id (ids/fn-id "core.collections" :keys))


(defn- projected-text-dictionary?
  "The record rule for assoc names a literal text key with a keyword.
   At a dictionary boundary the runtime map still has the original key.
   Follow both projections to the producer before dropping record names."
  [graph [owner via :as scope] implementation result]
  (let [node (get-in graph [:scopes via])
        binding #(get-in node [:bindings [scope [(ids/slot-id coalesce-id %)]]])
        value (binding :value)
        [local path :as source] (get-in value [:reference :source])
        relay (get-in node [:bindings source])
        [[root parent] :as at] (get-in relay [:reference :source])
        writer (get-in graph [:scopes parent :bindings at])
        step (:binding-id writer)
        producer (get-in graph [:scopes (conj parent step)])
        id (ids/fn-id "core.collections" :assoc)
        key-address [[owner (conj parent step)] [(ids/slot-id id :key)]]
        literal (get-in producer [:bindings key-address :expression])
        record (get-in producer [:signature :return])]
    (and (= ["core.logic" :coalesce #{} '{:value [:union :null a] :default b} '[:union a b]]
            ((juxt :namespace :name :effects :args :return) (:root-entry implementation)))
         (= {:kind :value :value {}} (:expression (binding :default)))
         (= scope local) (= 1 (count path)) (= root owner)
         (= :jsonb (:expected-type value) (:expected-type relay))
         (= :projection (get-in value [:reference :mode]) (get-in relay [:reference :mode]))
         (= source ((juxt :scope :path) (:expression value)))
         (= at ((juxt :scope :path) (:expression relay)))
         (uuid? step) (= :value (get-in writer [:reference :mode]))
         (= {:kind :ref :fn-id (:fn-id producer)} (:expression writer))
         (= id (get-in producer [:signature-source :base-fn-id]))
         (= ["core.collections" :assoc #{} '{:map [:union :null [:map a :any]] :key :any :value :any} :any]
            ((juxt :namespace :name :effects :args :return) (get-in producer [:signature-source :root-entry])))
         (= :value (:kind literal)) (string? (:value literal))
         (types/record-type? record) (not (types/contains-secret? record))
         (some #(= (:value literal) (name %)) (keys record))
         (= (set [:empty-map record]) (set (types/union-members result))))))


(defn- projected-coalesce-type
  [node scope facts argument]
  (let [address [scope [(ids/slot-id coalesce-id argument)]]
        {:keys [expression reference expected-type]} (get-in node [:bindings address])
        [from path :as source] (:source reference)]
    (when (and (= address (get-in facts [:bindings-info argument :address]))
               (= :projection (:kind expression) (:mode reference))
               (= scope from) (= source ((juxt :scope :path) expression))
               (= expected-type (:actual-type reference)
                  (:type (descriptor/find-node (:configured-contract node) path))))
      expected-type)))


(defn- projected-coalesce-signature
  [implementation root-entry node scope implementation-scope renaming facts]
  (let [value-var (variables/type-in-scope implementation-scope 'a)
        value (types/resolve renaming value-var)
        fallback (types/resolve renaming (variables/type-in-scope implementation-scope 'b))
        domain (projected-coalesce-type node scope facts :value)
        arm (types/strip-null domain)
        address [scope [(ids/slot-id coalesce-id :value)]]]
    ;; A TYPE pin can already have instantiated the native value binder.
    ;; The return rule uses the same checked projection in either case.
    (when (and (= coalesce-id (:fn-id root-entry))
               (= ["core.logic" :coalesce #{} '{:value [:union :null a] :default b} '[:union a b]]
                  ((juxt :namespace :name :effects :args :return) (:root-entry implementation)))
               (= {:value (types/make-union [:null value]) :default fallback} (:args root-entry))
               (= (types/make-union [value fallback]) (:return root-entry))
               (not= value fallback) (or (= value value-var) (= value arm))
               (some #{:null} (types/union-members domain)) (not (types/type-any? types/type-var? domain))
               (= domain (:type (descriptor/find-node (:configured-contract node) (second address)))))
      (variables/resolve-signature {value-var arm} root-entry))))


(defn- projected-lookup-signature
  "The private map-key binder of get and get-in occurs only in their collection.
   A projected open record admits arbitrary keys, including middleware extras."
  [root-entry graph node scope implementation-scope renaming facts]
  (let [variable (variables/type-in-scope implementation-scope 'a)
        {:keys [argument path]} (lookup-abi/collection-argument root-entry variable)
        {:keys [address] :as fact} (get-in facts [:bindings-info argument])]
    (if-let [key-type (when (and argument (= [scope path] address) (not (contains? renaming variable)))
                        (let [bound (get-in node [:bindings address])]
                          (or (projected-key-type bound fact)
                              (when (and (= (:type fact) (:expected-type bound))
                                         (lookup-abi/referenced-record-source graph address bound)) :any))))]
      (update-in root-entry [:args argument] (partial types/resolve {variable key-type}))
      root-entry)))


(defn- nullable-list-substitution
  [root-entry input]
  (let [[null-branch list-branch] (types/union-members (get-in root-entry [:args :coll]))
        binder (when (types/list-type? list-branch) (second list-branch))
        present (types/strip-null input)]
    (if (and (= :null null-branch) (types/type-var? binder)
             (= {:coll [:union :null [:list binder]]} (:args root-entry))
             (= [:union :null binder] (:return root-entry))
             (types/list-type? present) (not (types/type-any? types/type-var? present)))
      {binder (second present)}
      {})))


(defn- optional-writer-scope?
  [graph scope field]
  (let [[root use-path] scope
        forwarded (get-in graph [:scopes use-path :bindings [scope field] :reference :source])
        incoming (get-in graph [::inference-view :incoming])
        outgoing (::surface/dependency-indices graph)
        ;; Each reference use has a distinct path. Modes change during
        ;; inference, so read the current edge at the indexed offset.
        candidates (if (and incoming outgoing)
                     (keep #(get (:dependencies graph) %) [(incoming scope) (outgoing forwarded)])
                     (:dependencies graph))]
    (some (fn [{:keys [from to mode binding-id]}]
            (when (and (= :value mode) (or (= scope to) (= forwarded from)))
              (let [[_ path] to
                    owner (get-in graph [:scopes (pop path) :fn-id])
                    reads (get-in graph [:scopes path :bindings [to field]])]
                (and (= binding-id (ids/binding-id owner (first field)))
                     (= :projection (get-in reads [:reference :mode]))
                     (= [root (pop path)] (first (get-in reads [:reference :source])))))))
          candidates)))


(defn- optional-identity-input
  [graph scope implementation node declaration result]
  (let [{:keys [base-fn-id root-entry argument-paths]} implementation
        constant (ids/fn-id "core.logic" :const)
        address [scope (:value argument-paths)]
        bound (get-in node [:bindings address])
        [from path :as source] (get-in bound [:reference :source])
        field (when (= from scope) (descriptor/find-node (:configured-contract node) path))
        forwarded (get-in node [:bindings source])
        supplied (or (:presence-source (present-projection graph forwarded)) (get-in forwarded [:reference :source]) source)
        [parent outer] supplied
        input (when supplied (descriptor/find-node (get-in graph [:scopes (second parent) :configured-contract]) outer))]
    (when (and (nil? (:return-type-fn-id declaration)) (= [constant] (:parent-ids declaration))
               (= constant base-fn-id (:fn-id root-entry)) (= "core.logic" (:namespace root-entry)) (= :const (:name root-entry))
               (= {:value 'a} (:args root-entry)) (= 'a (:return root-entry)) (= #{} (:effects root-entry))
               (= {:value [(ids/slot-id constant :value)]} argument-paths) (= :projection (get-in bound [:reference :mode]))
               (= scope from) (= 1 (count path)) (false? (:required field))
               (not (contains? field :default)) (nil? (:default-source field))
               (or (nil? forwarded) (= :projection (get-in forwarded [:reference :mode])))
               (false? (:required input)) (not (contains? input :default)) (nil? (:default-source input))
               (apply = (map #(if (= % :sequence) [:list :any] %) [(:return result) (:type input) (:type field)])))
      {:source source :type (:return result)})))


(defn- nullable-conditional?
  "Storage can erase a nullable scalar union to Any. Let the normal if
   rule infer it when the checked reference already includes the nil arm."
  [{:keys [base-fn-id root-entry]} {:keys [bindings-info]}]
  (let [{:keys [then else]} bindings-info
        domain (:type then)]
    (and (= base-fn-id (ids/fn-id "core.logic" :if))
         (= ["core.logic" :if #{} '{:test :any :then a :else b} '[:union a b]]
            ((juxt :namespace :name :effects :args :return) root-entry))
         (uuid? (:ref then)) (= (:address then) (:reference-address then))
         (vector? domain) (= :union (first domain)) (= 3 (count domain))
         (some #{:null} (rest domain))
         (contains? #{:uuid :int :text :keyword :bool :numeric} (types/strip-null domain))
         (= :null (:type else)) (true? (:value-present else)) (nil? (:value else)))))


(defn- conditional-list-result
  "Keep a checked list element type when the other branch is literally
   empty. The signature engine has already checked the sequence declaration."
  [{:keys [base-fn-id root-entry]} {:keys [bindings-info]}]
  (when (and (= base-fn-id (ids/fn-id "core.logic" :if))
             (= ["core.logic" :if #{} '{:test :any :then a :else b} '[:union a b]]
                ((juxt :namespace :name :effects :args :return) root-entry)))
    (let [{:keys [then else]} bindings-info
          refine (fn [{:keys [ref address reference-address type]} literal]
                   (when (and (uuid? ref) address (= address reference-address)
                              (vector? type) (= 2 (count type)) (= :list (first type))
                              (not-any? symbol? (tree-seq coll? seq type))
                              (types/subtype? type :sequence)
                              (= [:list :never] (:type literal)) (true? (:value-present literal))
                              (vector? (:value literal)) (empty? (:value literal)))
                     type))]
      (or (refine then else) (refine else then)))))


(def ^:private invoke-id (ids/fn-id "core.system" :invoke))


(defn- guarded-invoke-facts
  "Infer the native result from the closed contract checked at the function
   read. The supplied value remains opaque until that read succeeds."
  [node scope base-fn-id facts]
  (if (= invoke-id base-fn-id)
    (let [address [scope [(ids/slot-id invoke-id :func)]]
          {:keys [expression reference expected-type dispatch-type]} (get-in node [:bindings address])
          [origin path :as source] (:source reference)]
      (if (and (= address (get-in facts [:bindings-info :func :address]))
               (= :projection (:mode reference) (:kind expression))
               (= source [scope (:path expression)]) (= origin (:scope expression))
               (= 1 (count path)) (not (get-in node [:bindings source]))
               (= :any (:actual-type reference) (get-in facts [:bindings-info :func :type]))
               (= expected-type dispatch-type) (host/read-type expected-type)
               (= [:arg] (keys (types/fn-args expected-type))))
        (assoc-in facts [:bindings-info :func :type] expected-type)
        facts))
    facts))


(defn- precise-list-result
  [graph scope implementation facts stored-return result]
  (if stored-return
    (when (= :sequence stored-return result)
      (conditional-list-result implementation facts))
    (lookup-abi/fixed-list-result graph scope implementation (get-in facts [:bindings-info :key]) result)))


(defn infer-use
  "Infer one use from resolved dependency signatures through the supplied
   existing-engine callback. The implementation descriptor is shared with the
   compiler; :impl is never read or invoked. Returned substitutions/proofs must
   join graph checking before this signature can be called checked."
  [ctx graph scope {:keys [base-fn-id root-entry argument-paths argument-declarations generated-list] :as implementation} infer-signature]
  (when-not (and (uuid? base-fn-id) (map? root-entry) (:return root-entry)
                 (fn? infer-signature))
    (context/reject! :signature-provider-required {:scope scope}))
  (let [node (get-in graph [:scopes (second scope)])
        implementation-scope (variables/implementation-scope base-fn-id scope)
        renaming (merge (declared-binder-renaming node scope implementation-scope root-entry argument-paths argument-declarations)
                        (explicit-native-pin-renaming node scope implementation-scope root-entry argument-paths argument-declarations))
        root-entry (->> (assoc root-entry :fn-id base-fn-id)
                        (variables/signature-in-scope implementation-scope)
                        (variables/resolve-signature renaming))
        declaration (get-in ctx [:fns (:fn-id node)])
        stored-return (when (:return-type-fn-id declaration) (declared-return ctx declaration))
        declaration (cond-> declaration
                      (some? (:expects-effects declaration)) (assoc :expects-effects (declared-effects declaration))
                      (and stored-return (not (:infer-return? generated-list)))
                      (assoc :return-type (types/resolve renaming (variables/type-in-scope implementation-scope stored-return))))
        facts (guarded-invoke-facts node scope base-fn-id (binding-facts graph scope argument-paths))
        declaration (if (and (= :any stored-return) (nullable-conditional? implementation facts))
                      (dissoc declaration :return-type)
                      declaration)
        guarded-reads (into {} (mapcat (fn [{:keys [address type]}]
                                         (conditional/disjunction-narrowing graph address type)))
                            (vals (:bindings-info facts)))
        facts (if (seq guarded-reads)
                (update facts :bindings-info
                        (fn [bindings]
                          (update-vals bindings (fn [{:keys [address] :as fact}]
                                                  (if-let [type (guarded-reads address)]
                                                    (assoc fact :type type)
                                                    fact)))))
                facts)
        operand-reads (operand-reads/checked-operands graph scope implementation facts)
        facts (reduce-kv (fn [facts argument {:keys [type]}]
                           (assoc-in facts [:bindings-info argument :type] type))
                         facts operand-reads)
        projected (when (= coalesce-id base-fn-id)
                    (projected-coalesce-signature implementation root-entry node scope implementation-scope renaming facts))
        inferred-entry (or projected (projected-lookup-signature root-entry graph node scope implementation-scope renaming facts))
        inferred-entry (if (::conditional/vector-assoc? node)
                         (-> inferred-entry (assoc-in [:args :map] [:list :any])
                             (assoc :return [:list :any])
                             (dissoc :return-type-rule))
                         inferred-entry)
        inferred-entry (nullable-operands/map-removal-signature node inferred-entry)
        inferred-entry (if (and (= keys-id base-fn-id)
                                (lookup-abi/literal-text-keys? graph (get-in facts [:bindings-info :map :address])))
                         (-> inferred-entry (assoc :return [:list :text]) (dissoc :return-type-rule))
                         inferred-entry)
        inferred-entry (if (empty-cond-append? graph scope implementation (get-in facts [:bindings-info :clauses]))
                         (-> inferred-entry (assoc :return :null) (dissoc :return-type-rule))
                         inferred-entry)
        nullable-list (nullable-list-substitution inferred-entry (get-in facts [:bindings-info :coll :type]))
        inferred-entry (variables/resolve-signature nullable-list inferred-entry)
        checked-primary (when projected [scope [(ids/slot-id coalesce-id :value)]])
        static-return (when-let [declared (:return-type declaration)]
                        (or (lazy-list/declared-result-type implementation (:bindings-info facts))
                            (conditional/guarded-refinement graph (second scope) implementation declared facts)))
        _ (check-rule-type! root-entry (:bindings-info facts))
        result (infer-signature
                 (cond-> (assoc facts :fn-id (:fn-id node)
                                :root-entry inferred-entry :coalesce-primary-read checked-primary
                                :signature-view (frozen-view ctx graph base-fn-id root-entry)
                                :declaration declaration)
                   static-return (assoc :static-return static-return)))
        precise-list (precise-list-result graph scope implementation facts stored-return (:return result))
        optional (or (optional-identity-input graph scope implementation node declaration result)
                     (optional-get/input graph scope implementation node declaration))
        signature (-> result
                      (cond-> (and (= coalesce-id base-fn-id) (nil? stored-return)
                                   (projected-text-dictionary? graph scope implementation (:return result)))
                        (assoc :return [:map :any :any])
                        precise-list (assoc :return precise-list)
                        optional (assoc ::optional-identity optional)
                        (and optional (or (:nullable-return? optional) (optional-writer-scope? graph scope (second (:source optional)))))
                        (assoc :return (types/make-union [:null (:type optional)])))
                      (dissoc :substitution :argument-proofs)
                      (assoc :primary-parent (or (:name root-entry) base-fn-id)
                             :resolved-bindings (:bindings-info facts)
                             :args (into {} (map (juxt :name :type))
                                         (:fields (surface/input-at-scope graph (second scope)))))
                      (cond-> (contains? declaration :lambda-params)
                        (assoc :lambda-params (:lambda-params declaration))))]
    (when-not (and (:return signature) (set? (:effects signature))
                   (map? (:substitution result)) (map? (:argument-proofs result)))
      (context/reject! :invalid-signature-result {:scope scope}))
    {:operand-reads operand-reads :disjunction-reads guarded-reads
     :signature signature
     :signature-source (cond-> (select-keys implementation [:base-fn-id :root-entry :argument-paths :generated-list])
                         (:return-type-rule inferred-entry) (assoc :return-rule? true))
     :substitution (checking/merge-solutions (:substitution result) nullable-list)
     :argument-proofs (:argument-proofs result)}))
