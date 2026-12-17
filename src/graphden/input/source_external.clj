(ns graphden.input.source-external
  "Check the relationship between callable parameters, external inputs and source bindings."
  (:require
    [graphden.input.callback-input :as callbacks]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.hof-contracts :as hof]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.source-mapped-captures :as mapped-captures]
    [graphden.input.source-mapped-reader :as mapped-reader]
    [graphden.input.source-query-parameters :as query-parameters]
    [graphden.input.source-read-checks :as read-checks]
    [graphden.input.source-restored-input :as restored]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(defn- leaves
  [routes]
  (let [groups (into #{} (comp (filter seq) (map pop)) (keys routes))]
    (remove (fn [[path _]] (or (empty? path) (contains? groups path))) routes)))


(defn- retain-leaves
  [graph routes inputs]
  (let [paths (into #{}
                    (mapcat (fn [[path]]
                              (map #(subvec path 0 %) (range 1 (inc (count path))))))
                    inputs)]
    (assoc-in graph [:public-input :routes] (select-keys routes paths))))


(defn matching-inputs?
  "Match every free field of the original use by scoped address, source path,
   field identity, read type and requiredness against its exposed capture."
  [original after [owner prefix] public-path captures rename-type value-path]
  (let [source-routes (get-in original [:public-input :routes])
        after-routes (get-in after [:public-input :routes])
        source (leaves source-routes)
        installed (into {} (keep (fn [[path route]]
                                   (when (and (<= (count public-path) (count path))
                                              (= public-path (subvec path 0 (count public-path))))
                                     [(subvec path (count public-path)) route]))) after-routes)
        facts [:name :kind :origin-field-id :whole-bindable? :required :required-now?]
        rebased (fn [[[root path] field-path]]
                  (when (= root (:fn-id original))
                    [[owner (into prefix path)] field-path]))
        expected (mapv (fn [[path {:keys [address]}]]
                         {:target (rebased address) :value-path (value-path path)}) source)]
    (and (map? source-routes) (map? after-routes)
         (= (set (map key source)) (set (map key (leaves installed))))
         (= (count captures) (count (set (map :target captures))))
         (= (frequencies expected) (frequencies captures))
         (every? (fn [[path route]]
                   (let [nested (get installed path)]
                     (and (= :input-field (:kind route)) (true? (:whole-bindable? route))
                          (uuid? (:origin-field-id route))
                          (= (peek (second (:address route))) (:origin-field-id route))
                          (some? (:address nested)) (= (rebased (:address route)) (:address nested))
                          (= (select-keys route facts) (select-keys nested facts))
                          (= (rename-type (:completion-type route)) (:completion-type nested))
                          (= (rename-type (:type route)) (:type nested)))))
                 source))))


(defn same-inputs?
  "A callable's argument group contributes its fields beneath the parameter."
  [original after use-scope public-path captures rename-type]
  (and (seq captures) (matching-inputs? original after use-scope public-path captures rename-type #(subvec % 1))))


(defn nested-record-parameter
  "Match one whole positional record in the independently checked target.
   The legacy environment writer must dispatch to its exact physical UUID.
   Rebase every leaf of the record to the actual checked callback scope."
  [snapshot original [owner prefix] row slot parameter call-sites]
  (let [target (:fn-id original)
        routes (get-in original [:public-input :routes])
        [[path record] & others] (filter (fn [[_ r]] (and (= parameter (:name r)) (= :input-field (:kind r)))) routes)
        inputs (leaves routes)
        [original-scope field] (:address record)
        id (:origin-field-id record)
        type (:completion-type record)
        leaf-sites (mapv (fn [[leaf {:keys [address name origin-field-id kind whole-bindable? completion-type]}]]
                           (let [[scope fields] address]
                             (when (and (= path (pop leaf)) (= name (peek leaf)) (= :input-field kind) whole-bindable?
                                        (uuid? origin-field-id) (= original-scope scope) (= fields [id origin-field-id])
                                        (= (get type name) completion-type))
                               {:target [[owner (into prefix (second scope))] fields] :value-path [name] :parameter parameter})))
                         inputs)
        readers (:source-callback-readers snapshot)]
    (when (and readers record (empty? others) (= target (:ref-fn-id row) (first original-scope))
               (seq (second original-scope)) (= field [id]) (uuid? id)
               (= type (:type record)) (types/record-type? type) (:whole-bindable? record)
               (= (set (keys type)) (set (map (comp peek key) inputs)))
               (every? some? leaf-sites) (= (frequencies call-sites) (frequencies leaf-sites))
               (= {:parameters [parameter] :positional {id parameter} :captured {}}
                  (readers slot target (:id row) :environment)))
      {parameter type})))


(defn- record-parameter-sites
  [original [owner prefix] parameter [path record] fields]
  (let [{:keys [origin-field-id completion-type address type]} record
        [scope slot] address
        sites (mapv (fn [[leaf field]]
                      (let [name (peek leaf)
                            id (:origin-field-id field)]
                        (when (and (= path (pop leaf)) (= name (:name field)) (uuid? id)
                                   (= [scope [origin-field-id id]] (:address field))
                                   (= :input-field (:kind field)) (true? (:whole-bindable? field))
                                   (= (get type name) (:completion-type field) (:type field)))
                          {:target [[owner (into prefix (second scope))] [origin-field-id id]]
                           :value-path [name] :parameter parameter})))
                    fields)]
    (when (and (= (:fn-id original) (first scope)) (= [origin-field-id] slot) (uuid? origin-field-id)
               (= type completion-type) (true? (:whole-bindable? record))
               (= (count type) (count fields)) (= (set (keys type)) (set (map (comp peek first) fields)))
               (every? some? sites))
      sites)))


(defn- checked-record-parameter
  [snapshot original after use-scope public-path address row rename-type]
  (let [{:keys [parameters call-sites external-captures]} (get-in after [:closures address])
        parameter (first parameters)
        target (:ref-fn-id row)
        slot (first (second address))
        direct (:source-callback-readers snapshot)
        environment (:source-env-callback-readers snapshot)
        routes (get-in original [:public-input :routes])]
    (when (and direct (= target (:fn-id original)) (= 1 (count parameters)) (seq external-captures))
      (let [{:keys [positional captured] :as witness} (direct slot target (:id row) :environment)
            inputs (leaves routes)
            children (group-by (comp pop key) inputs)
            records (filter (fn [[_ route]]
                              (and (= parameter (:name route) (get positional (:origin-field-id route)))
                                   (= :input-field (:kind route)) (types/record-type? (:completion-type route))))
                            routes)
            types (set (map (comp :completion-type val) records))
            sites (map (fn [[path :as record]]
                         (record-parameter-sites original use-scope parameter record (get children path)))
                       records)]
        (when (and (= parameters (:parameters witness)) (= 1 (count types))
                   (= positional (into {} (map (fn [[_ route]] [(:origin-field-id route) parameter])) records))
                   (every? some? sites) (= (frequencies call-sites) (frequencies (mapcat identity sites)))
                   (or (= {} captured)
                       (when-let [writer (when environment (environment slot target (:id row)))]
                         (and (= (select-keys witness [:parameters :positional :captured])
                                 (select-keys writer [:parameters :positional :captured]))
                              (mapped-captures/writers-complete? snapshot original after use-scope writer)))))
          (let [positional-paths (set (map key records))
                residual (retain-leaves original routes (remove #(positional-paths (pop (key %))) inputs))]
            (when (same-inputs? residual after use-scope public-path external-captures rename-type)
              {parameter (first types)})))))))


(defn record-parameter-with-captures
  "Prove a unary record parameter against every physical reader of the old
   callback and retain the remaining free fields as independent captures."
  [snapshot original after use-scope public-path address row rename-type]
  (or (checked-record-parameter snapshot original after use-scope public-path address row rename-type)
      (when-let [normalized (query-parameters/callback-context snapshot original after public-path address row)]
        (checked-record-parameter normalized original after use-scope public-path address row rename-type))))


(defn- captured-writers-match?
  [snapshot original after use-scope slot row witness remaining]
  (let [names (reduce (fn [result [_ {:keys [origin-field-id name]}]] (update result origin-field-id (fnil conj #{}) name))
                      {} remaining)
        local (into {} (remove (fn [[id spelling]] (= #{spelling} (get names id)))) (:captured witness))]
    (or (empty? local)
        (when-let [reader (:source-env-callback-readers snapshot)]
          (let [writer (reader slot (:ref-fn-id row) (:id row))]
            (and (= witness (dissoc writer :writes-captured-slot?))
                 (mapped-captures/writers-complete? snapshot original after use-scope (assoc writer :captured local))))))))


(defn scalar-parameter-with-captures
  "Keep a unary whole-value argument and its independent external captures at
   the original use. Different generic lookup readers must agree on one domain."
  [snapshot original after [root prefix :as use-scope] public-path address row rename-type]
  (let [{:keys [parameters call-sites external-captures callable-type]} (get-in after [:closures address])
        parameter (first parameters)
        target (:ref-fn-id row)
        slot (first (second address))
        direct (:source-callback-readers snapshot)
        routes (get-in original [:public-input :routes])]
    (when (and direct (= target (:fn-id original)) (= 1 (count parameters)) (seq external-captures)
               (seq call-sites) (every? #(= [] (:value-path %)) call-sites))
      (let [{:keys [positional] :as witness} (direct slot target (:id row) :environment)
            reads-parameter? (fn [[_ {:keys [name origin-field-id]}]] (= parameter name (get positional origin-field-id)))
            inputs (leaves routes)
            readers (filter reads-parameter? inputs)
            remaining (remove reads-parameter? inputs)
            sites (map (fn [[_ {[[owner path] fields] :address :keys [origin-field-id kind whole-bindable?]}]]
                         (when (and (= owner (:fn-id original)) (= fields [origin-field-id]) (uuid? origin-field-id)
                                    (= :input-field kind) (true? whole-bindable?))
                           {:target [[root (into prefix path)] fields] :value-path [] :parameter parameter}))
                       readers)]
        (when (and (= parameters (:parameters witness)) (seq readers) (every? some? sites)
                   (= positional (into {} (map (fn [[_ route]] [(:origin-field-id route) parameter])) readers))
                   (= (frequencies call-sites) (frequencies sites))
                   (same-inputs? (retain-leaves original routes remaining) after use-scope public-path external-captures rename-type)
                   (captured-writers-match? snapshot original after use-scope slot row witness remaining))
          (let [domains (map (comp (partial types/resolve (:substitution after)) rename-type :completion-type val) readers)
                expected (get (types/fn-args callable-type) parameter)
                narrowed (variables/nullable-lookup-domain domains)
                domain (or (variables/shared-value-domain domains)
                           (when narrowed (variables/shared-value-domain [expected narrowed])))]
            (when (and domain (= expected domain))
              {parameter domain})))))))


(defn- lexical-capture-slot
  [graph snapshot [caller caller-path :as caller-scope] [_ callback-path] [[root path] _]]
  (when (and (= caller root) (<= (count callback-path) (count path))
             (= callback-path (subvec path 0 (count callback-path))))
    (some (fn [depth]
            (let [id (nth path depth)
                  use-path (subvec path 0 depth)
                  {:keys [row address]} (get-in snapshot [:source-scoped-references id])
                  fields (:target-path row)
                  local (when (<= (count caller-path) depth) (subvec path (count caller-path) depth))
                  binding (get-in graph [:scopes use-path :bindings [[root use-path] fields]])]
              (when (and (seq local) (= row (get-in snapshot [:bindings id]))
                         (= local (:scope-path row)) (= [(:fn-id row) local] (first address))
                         (= (get-in graph [:scopes caller-path :fn-id]) (:fn-id row) (:origin-fn-id binding))
                         (= caller-scope (:lexical-value-owner binding))
                         (= fields (second address)) (= 1 (count fields)) (uuid? (first fields))
                         (= id (:id row) (:binding-id binding))
                         (= "ref" (:expression-kind row)) (= :value (get-in binding [:reference :mode]))
                         (= {:kind :ref :fn-id (:ref-fn-id row)} (:expression binding)))
                (first fields))))
          (range (count callback-path) (count path)))))


(defn- whole-record-site
  [graph [[scope field parameter] routes]]
  (let [record (descriptor/find-node (get-in graph [:scopes (second scope) :configured-contract]) [field])
        children (:fields record)
        shape (:type record)
        sites (mapv (fn [{:keys [id name]}]
                      {:target [scope [field id]] :value-path [name] :parameter parameter}) children)]
    (when (and (= field (:id record)) (uuid? field) (= parameter (:name record))
               (types/record-type? shape) (seq children)
               (= (count children) (count shape) (count (set (map :id children))))
               (every? (fn [{:keys [name id type fields]}]
                         (and (uuid? id) (simple-keyword? name) (contains? shape name) (= type (get shape name))
                              (empty? fields))) children)
               (= (frequencies sites) (frequencies routes)))
      {:target [scope [field]] :parameter parameter :value-path []})))


(defn- positional-record-sites
  [graph [owner callback-path] call-sites]
  (when (and (seq call-sites)
             (every? (fn [{[[root path] fields] :target}]
                       (and (= root owner) (= 2 (count fields)) (<= (count callback-path) (count path))
                            (= callback-path (subvec path 0 (count callback-path))))) call-sites))
    (let [groups (group-by (fn [{[scope [field]] :target :keys [parameter]}] [scope field parameter]) call-sites)
          sites (mapv (partial whole-record-site graph) groups)]
      (when (every? some? sites) sites))))


(defn- original-call-site?
  [graph snapshot {:keys [from to binding-id target-fn-id]} address {:keys [parameters call-sites external-captures]}]
  (let [[[_ caller-path] [slot :as fields]] from
        caller (get-in graph [:scopes caller-path :fn-id])
        origin (get-in graph [:public-input :bindings from :origin-fn-id])
        readers (if (empty? caller-path)
                  (:source-callback-readers snapshot)
                  (when (and (= caller origin) (uuid? caller))
                    (when-let [nested (:source-nested-callback-readers snapshot)]
                      (nested caller))))]
    (when readers
      (let [{:keys [positional captured captured-aliases] original-parameters :parameters}
            (when (= fields [slot])
              (readers slot target-fn-id binding-id))
            [slot-id :as path] (second address)
            call-sites (or (positional-record-sites graph to call-sites) call-sites)
            positional-slot (partial restored/original-slot graph snapshot to positional)
            positional-uses (into {} (map (fn [{:keys [parameter] :as site}] [(positional-slot site) parameter])) call-sites)
            installed-slot (fn [target]
                             (let [[id :as fields] (second target)]
                               (if (= fields [id])
                                 (or (when (contains? captured id) id)
                                     (get captured-aliases id)
                                     (lexical-capture-slot graph snapshot (first from) to target))
                                 (lexical-capture-slot graph snapshot (first from) to target))))
            field-id (installed-slot address)
            field-name (get captured field-id)
            field-readers (into #{} (keep (fn [[id spelling]] (when (= field-name spelling) id))) captured)
            named-readers (filter (fn [{[[_ scope] fields :as target] :target}]
                                    (or (= field-id (installed-slot target))
                                        (= field-name (:name (descriptor/find-node (get-in graph [:scopes scope :configured-contract]) fields)))))
                                  external-captures)]
        (and (= parameters original-parameters) (= path [slot-id]) (uuid? slot-id)
             (= positional positional-uses)
             (= (count call-sites) (count (set (map :target call-sites))))
             (every? (fn [{[scope path] :target :keys [parameter value-path] :as site}]
                       (and (= 1 (count path)) (uuid? (first path)) (vector? (second scope)) (= [] value-path)
                            (= parameter (get positional (positional-slot site)))))
                     call-sites)
             (simple-keyword? field-name)
             (some #(= address (:target %)) named-readers)
             (= (count named-readers) (count (set (map :target named-readers))))
             (every? (fn [{:keys [target value-path]}]
                       (and (contains? field-readers (installed-slot target))
                            (if (= 1 (count (second target)))
                              (or (= field-name (peek value-path))
                                  (and (= [] value-path) (= to (first target)))
                                  ;; A scoped lexical writer retains one shared cell even
                                  ;; when its input record exposes deeper producer reads.
                                  (and (= field-id (lexical-capture-slot graph snapshot (first from) to target))
                                       (some #{field-name} value-path)))
                              (some #{field-name} value-path))))
                     named-readers)
             (= field-readers (into #{} (map (comp installed-slot :target)) named-readers)))))))


(defn- matched-callable?
  [expected callable original-use?]
  (and (types/fn-type? callable)
       (or (= callable expected)
           ;; Checked generated lists can prove a JVM stage for the callback.
           ;; This supplies evidence for an unspecified stage only.
           (and (types/fn-type? expected) (= :unknown (types/fn-execution expected))
                (= callable (types/make-fn-type (types/fn-args expected) (types/fn-ret expected)
                                                (types/fn-effects expected) #{:jvm-server})))
           (and original-use? (types/fn-type? expected)
                (not-any? #(types/type-any? types/type-var? %) [expected callable])
                (types/subtype? callable expected))
           (and original-use? (types/fn-type? expected)
                (= (types/fn-args expected) (types/fn-args callable))
                (or (= (types/fn-effects expected) (types/fn-effects callable))
                    (and (= :any (types/fn-effects expected)) (set? (types/fn-effects callable))))
                (or (= (types/fn-ret expected) (types/fn-ret callable)) (= :any (types/fn-ret expected)))
                (or (= (types/fn-execution expected) (types/fn-execution callable))
                    (and (= :unknown (types/fn-execution expected)) (set? (types/fn-execution callable))))))))


(defn- explicit-nullary-signature?
  [declaration closure expected]
  (let [callable (:callable-type closure)]
    (and (= [] declaration (:parameters closure) (:call-sites closure))
         (seq (:external-captures closure))
         (types/fn-type? expected) (types/fn-type? callable)
         (= (types/fn-args expected) (types/fn-args callable))
         (= (types/fn-ret expected) (types/fn-ret callable))
         (= :any (types/fn-effects expected)) (set? (types/fn-effects callable))
         (= :unknown (types/fn-execution expected))
         (or (= :unknown (types/fn-execution callable)) (set? (types/fn-execution callable)))
         (types/subtype? callable expected))))


(defn- checked-positional-map?
  [graph snapshot {:keys [from] :as edge} address {:keys [callable-type] :as closure} expected]
  (when (and (= from (:func (mapped-reader/native-map-ports graph (first from))))
             (types/fn-type? expected) (types/fn-type? callable-type)
             (= 1 (count (types/fn-args expected)) (count (types/fn-args callable-type)))
             (original-call-site? graph snapshot edge address closure))
    ;; map passes the item positionally. The authored label still identifies
    ;; the callback's physical readers, as proved by the original call site.
    (let [parameter (ffirst (types/fn-args callable-type))
          item-type (first (vals (types/fn-args expected)))
          aligned (types/make-fn-type {parameter item-type} (types/fn-ret expected)
                                      (types/fn-effects expected) (types/fn-execution expected))]
      (and (or (not-any? #(types/type-any? types/type-var? %) [expected callable-type])
               (and (positional-record-sites graph (:to edge) (:call-sites closure))
                    (= (types/fn-args aligned) (types/fn-args callable-type))
                    (= (types/fn-ret aligned) (types/fn-ret callable-type))))
           (types/subtype? callable-type aligned)))))


(defn- checked-unary-list-callback?
  [graph snapshot {[scope path] :from :as edge} address {:keys [callable-type] :as closure} expected]
  (let [source (get-in graph [:scopes (second scope) :signature-source])
        name (get-in source [:root-entry :name])
        [arg args returned] (callbacks/unary-list-abis name)
        params (types/fn-args callable-type)]
    (and arg (= path (get-in source [:argument-paths arg]))
         (domain/native-source? source (ids/fn-id "core.hof" name) args returned #{})
         (types/fn-type? expected) (types/fn-type? callable-type)
         (= 1 (count params)) (= (:parameters closure) (vec (keys params)))
         (= [:item] (vec (keys (types/fn-args expected))))
         (= (first (vals params)) (get (types/fn-args expected) :item))
         (original-call-site? graph snapshot edge address closure)
         (types/subtype? callable-type (assoc expected 1 params)))))


(defn- checked-positional-record?
  [graph snapshot {:keys [to] :as edge} address {:keys [callable-type call-sites] :as closure} expected]
  (when (and (types/fn-type? expected) (types/fn-type? callable-type)
             (= 1 (count (types/fn-args expected)) (count (types/fn-args callable-type)))
             (positional-record-sites graph to call-sites)
             (original-call-site? graph snapshot edge address closure))
    (let [parameter (ffirst (types/fn-args callable-type))
          aligned (types/make-fn-type {parameter (first (vals (types/fn-args expected)))}
                                      (types/fn-ret expected) (types/fn-effects expected) (types/fn-execution expected))]
      (types/subtype? callable-type aligned))))


(defn- checked-declared-callable?
  [graph snapshot {:keys [target-fn-id] :as edge} address {:keys [parameters callable-type] :as closure} expected]
  (and (= parameters (some->> (get-in snapshot [:fns target-fn-id :lambda-params]) (mapv keyword)))
       (original-call-site? graph snapshot edge address closure)
       (types/fn-type? expected) (types/fn-type? callable-type)
       (= (types/fn-args expected) (types/fn-args callable-type))
       (= (types/fn-ret expected) (types/fn-ret callable-type))
       (types/subtype? callable-type expected)))


(defn captured-input?
  "Check a captured field against explicit parameters or the original
   compiler's exact positional and external readers for this call site."
  [graph snapshot {:keys [from to mode target-fn-id] :as edge} address]
  (let [{:keys [parameters call-sites captures external-captures callable-type] :as closure} (get-in graph [:closures from])
        declaration (get-in snapshot [:fns target-fn-id :lambda-params])
        bound (get-in graph [:public-input :bindings from])]
    (and address (= :graph-callable mode (get-in bound [:reference :mode]))
         (true? (get-in bound [:reference :capture-resolved?]))
         (uuid? target-fn-id) (= target-fn-id (get-in graph [:scopes (second to) :fn-id]))
         (= [] captures) (not-any? #(= address (:target %)) call-sites)
         (= 1 (count (filter #(= address (:target %)) external-captures)))
         (= (set parameters) (set (map :parameter call-sites)))
         (= callable-type (get-in bound [:reference :callable-type]))
         (let [original-use? (and (nil? declaration) (original-call-site? graph snapshot edge address closure))]
           (and (or original-use? (and (vector? declaration) (= parameters (mapv keyword declaration))))
                (or (matched-callable? (:expected-type bound) callable-type original-use?)
                    (explicit-nullary-signature? declaration closure (:expected-type bound))
                    (and (original-call-site? graph snapshot edge address closure)
                         (some (fn [{:keys [expected-type additional-types]}]
                                 (and (= 1 (count additional-types))
                                      (hof/specialization graph from expected-type (first additional-types))))
                               (filter #(= from (:address %)) (:obligations graph))))
                    (and (callbacks/every-graph-predicate? graph from)
                         (original-call-site? graph snapshot edge address closure)
                         (matched-callable? (types/set-predicate-signature (:expected-type bound)) callable-type true))
                    (checked-unary-list-callback? graph snapshot edge address closure (:expected-type bound))
                    (checked-positional-map? graph snapshot edge address closure (:expected-type bound))
                    (checked-positional-record? graph snapshot edge address closure (:expected-type bound))
                    (checked-declared-callable? graph snapshot edge address closure (:expected-type bound))))))))


(defn direct-record-captures
  "Verify the complete set of direct record fields captured by a nullary use."
  [graph snapshot {:keys [from to mode binding-id target-fn-id]} [scope [field :as fields]]]
  (when (and (= :graph-callable mode) (= to scope) (= fields [field]))
    (let [bound (get-in graph [:public-input :bindings from])
          {:keys [parameters call-sites captures external-captures callable-type]} (get-in graph [:closures from])
          node (descriptor/find-node (get-in graph [:scopes (second to) :configured-contract]) fields)
          reader (:source-callback-readers snapshot)]
      (when (and reader (= [] (second (first from))) (uuid? field)
                 (= :graph-callable (get-in bound [:reference :mode])) (true? (get-in bound [:reference :capture-resolved?]))
                 (= target-fn-id (get-in graph [:scopes (second to) :fn-id]))
                 (= [] parameters call-sites captures) (= callable-type (get-in bound [:reference :callable-type]))
                 (matched-callable? (:expected-type bound) callable-type true)
                 (seq (:fields node)) (every? #(and (uuid? (:id %)) (simple-keyword? (:name %)) (empty? (:fields %))) (:fields node)))
        (let [{:keys [parameters positional captured]} (reader (first (second from)) target-fn-id binding-id)
              wanted (mapv (fn [{:keys [id name]}] {:target [to [field id]] :value-path [name]}) (:fields node))
              included (filter (fn [{[s path] :target}] (and (= to s) (= field (first path)))) external-captures)]
          (when (and (= [] parameters) (= {} positional) (= [field] (into [] (keep (fn [[id name]] (when (= (:name node) name) id))) captured))
                     (= (count wanted) (count (set (map :target wanted))) (count (set (map :value-path wanted))))
                     (= (frequencies wanted) (frequencies included)))
            (mapv :target wanted)))))))


(defn- source-capture-edges
  [before {:keys [address edges] :as certificate}]
  (if (read-checks/terminal-row? before certificate)
    (map (fn [{:keys [from] :as edge}]
           (cond-> edge
             (some #(= address (:target %)) (get-in before [:closures from :external-captures]))
             (assoc :captured-input address))) edges)
    edges))


(defn- retained-callable-type?
  [original actual binding evidence]
  (or (= original actual)
      (and evidence (types/fn-type? original) (= 5 (count original))
           (= (:binding-id evidence) (:binding-id binding))
           (= (:target evidence) (get-in binding [:expression :fn-id]))
           (= (:effects evidence) (types/fn-effects original))
           (= actual (assoc original 4 (:execution evidence))))))


(defn preserves-capture-inputs?
  "Installing scoped rows consumes just their external capture addresses.
   Any inputs exposed by an installed value reference need independent source
   evidence. Positional uses, lexical sources and invocation types stay equal."
  ([before after certificates replacement-inputs?]
   (preserves-capture-inputs? before after certificates replacement-inputs? nil))
  ([before after certificates replacement-inputs? original-contracts]
   (let [by-address (into {} (map (juxt :address identity)) certificates)
         by-edge (group-by :from (filter :captured-input (mapcat (partial source-capture-edges before) certificates)))]
     (every? (fn [[from edges]]
               (let [old (get-in before [:closures from])
                     new (get-in after [:closures from])
                     readers (set (map :captured-input edges))
                     targets (into #{} (filter #(get-in by-address [% :row :expression-kind])) readers)
                     consumed (into targets (mapcat (fn [{:keys [captured-input captured-record-fields]}]
                                                      (when (= "projection" (get-in by-address [captured-input :row :expression-kind]))
                                                        captured-record-fields))) edges)
                     remaining (remove #(contains? consumed (:target %)) (:external-captures old))
                     installed (:external-captures new)
                     extras (remove (set remaining) installed)
                     [target & more] targets
                     previous (some #(when (= target (:target %)) %) (:external-captures old))
                     certificate (get by-address target)
                     bound (get-in after [:public-input :bindings from])
                     original-bound (get-in before [:public-input :bindings from])]
                 (and (every? by-address readers) (= :graph-callable (get-in bound [:reference :mode]))
                      (true? (get-in bound [:reference :capture-resolved?]))
                      (= (:expected-type original-bound) (:expected-type bound))
                      (or (retained-callable-type? (:callable-type old) (:callable-type new) bound (get original-contracts from))
                          (let [prior (:callable-type old)
                                current (:callable-type new)]
                            (and (types/fn-type? prior) (types/fn-type? current)
                                 (= :any (types/fn-ret (:expected-type bound)))
                                 (= current (assoc prior 2 (types/fn-ret current)))
                                 (read-checks/retained-lookup-result? before after (ffirst from)
                                                                      (types/fn-ret prior) (types/fn-ret current)))))
                      (= (:callable-type new) (get-in bound [:reference :callable-type]))
                      (= (dissoc old :external-captures :callable-type) (dissoc new :external-captures :callable-type))
                      (= (frequencies remaining) (frequencies (filter (set remaining) installed)))
                      (if (some #(get-in by-address [% :row :ref-fn-id]) targets)
                        (and (empty? more) previous
                             (replacement-inputs? certificate (:value-path previous) extras))
                        (empty? extras))))) by-edge))))
