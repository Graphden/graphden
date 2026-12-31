(ns graphden.input.captures
  "Resolve callable parameters and lexical inputs by stable field identity."
  (:require
    [graphden.input.callback-map :as callback-map]
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.migration :as migration]
    [graphden.input.recursion-abi :as recursion]
    [graphden.input.resolvers :as resolvers]
    [graphden.input.surface :as surface]
    [graphden.input.variables :as variables]
    [graphden.types.core :as types]
    [graphden.types.reference :as reference]))


(defn direct-unary-sites?
  "Every invocation site receives the whole, single positional argument."
  [parameters call-sites]
  (and (= 1 (count parameters)) (seq call-sites)
       (every? #(= [(first parameters) []] ((juxt :parameter :value-path) %)) call-sites)))


(defn- source-address
  [graph [[owner use-path] field-path]]
  ;; Look only at ancestors of this use. A boundary can supply its own
  ;; fields, but a capture must never cross out of it.
  (loop [path use-path]
    (when (and (seq path) (not (contains? (:lexical-boundaries graph) path)))
      (let [parent (pop path)
            node (get-in graph [:scopes parent])
            source (when (descriptor/find-node (:configured-contract node) field-path)
                     ;; Only a matching field can supply this use. Avoid hashing
                     ;; the full ancestor address on every unsuccessful lookup.
                     (let [candidate [[owner parent] field-path]
                           dependency (get-in node [:bindings candidate])]
                       ;; This initializer cannot read the value it is still producing.
                       (when-not (and (= :value (get-in dependency [:reference :mode]))
                                      (= (peek path) (:binding-id dependency)))
                         candidate)))]
        (or source
            (recur parent))))))


(defn- direct-routes
  [node value-path]
  (if (seq (:fields node))
    (mapcat #(direct-routes % (conj value-path (:name %))) (:fields node))
    (when (:address node) [{:target (:address node) :value-path value-path}])))


(defn- lexical-routes
  [graph node role via]
  (let [source (when (and (:address node) (:whole-bindable? node))
                 (source-address graph (:address node)))]
    (cond
      source [{:from (:address node) :source source :required? (:required-now? node) :role role :via via}]
      (seq (:fields node)) (mapcat #(lexical-routes graph % role via) (:fields node))
      :else [])))


(defn- fully-sourced?
  [node sources]
  (or (contains? sources (:address node))
      (and (seq (:fields node)) (every? #(fully-sourced? % sources) (:fields node)))))


(defn- supplied-by?
  [[scope path] sources]
  ;; A whole-record capture supplies its descendants only in the same scope.
  (loop [prefix path]
    (or (contains? sources [scope prefix])
        (and (seq prefix) (recur (pop prefix))))))


(defn- declared-params
  [ctx target]
  (when-let [params (or (get-in ctx [:fns target :lambda-params])
                        (get-in ctx [:signatures target :lambda-params]))]
    (let [params (mapv keyword params)]
      (when-not (= (count params) (count (set params)))
        (context/reject! :invalid-lambda-params {:fn-id target}))
      params)))


(defn- nested-parameter-fields
  ([fields] (nested-parameter-fields fields (constantly true)))
  ([fields reference?]
   (let [branch? (fn [field] (and (= :reference-inputs (:kind field)) (reference? field)))]
     (->> fields
          (filter branch?)
          (mapcat #(tree-seq branch? :fields %))
          (filter #(= :input-field (:kind %)))
          (group-by :name)))))


(defn- whole-parameter-field?
  [{:keys [address whole-bindable?]}]
  (and whole-bindable? (= 1 (count (second address)))))


(defn- matching-parameter-readers?
  [fields]
  (and (seq fields)
       (every? whole-parameter-field? fields)
       (if (some #(contains? % :fields) fields)
         (or (and (every? #(contains? % :fields) fields) (apply = (map :type fields)))
             (some? (variables/shared-whole-record (map :type fields))))
         (some? (variables/shared-value-domain (map :type fields))))))


(defn- inferred-unary-readers?
  [fields]
  (and (matching-parameter-readers? fields)
       (or (not (contains? (first fields) :fields))
           (and (types/record-type? (:type (first fields)))
                (not (types/type-any? types/type-var? (:type (first fields))))))))


(defn- closed-parameter-readers?
  [fields]
  (and (seq fields) (every? whole-parameter-field? fields)
       (apply = (map :type fields)) (not (types/type-any? types/type-var? (:type (first fields))))))


(defn- lookup-domain
  [ctx edge declared matches]
  (let [original (get-in ctx [:source-scoped-references (:binding-id edge)])
        ids (into #{} (map (comp first second :address)) matches)]
    (when (and (= 1 (count declared)) (every? whole-parameter-field? matches) (not-any? :fields matches)
               (= (:target-fn-id edge) (get-in original [:row :ref-fn-id]))
               (= {:parameters declared :positional (zipmap ids (repeat (first declared)))} (:original-parameters original))
               (< 1 (count ids)))
      (variables/nullable-lookup-domain (map :type matches)))))


(defn- explicit-parameter-fields
  [direct nested params target lookup-type]
  (into []
        (mapcat (fn [param]
                  (if-let [field (get direct param)]
                    [field]
                    (let [matches (get @nested param)]
                      (when-not (and (seq matches)
                                     (every? whole-parameter-field? matches)
                                     (or (= 1 (count matches))
                                         (if (= 1 (count params))
                                           (or lookup-type (matching-parameter-readers? matches)
                                               (matching-parameter-readers? (remove #(= :any (:type %)) matches)))
                                           (closed-parameter-readers? matches))))
                        (context/reject! :invalid-lambda-params {:fn-id target}))
                      matches))))
        params))


(defn- caller-bound-field?
  "A value installed beneath the callback by an enclosing scope retains
   its own inputs. None can become positional readers of this callback."
  [ctx graph callback-path {:keys [address]}]
  (let [[root path] (first address)]
    (some (fn [pos]
            (let [id (get path pos)]
              (when-let [row (get-in ctx [:source-scoped-references id :row])]
                (let [parent (subvec path 0 pos)
                      reader (get-in graph [:scopes parent :bindings [[root parent] (:target-path row)]])
                      [owner declared-at] (:lexical-value-owner reader)]
                  (and (= root owner) (< (count declared-at) (count callback-path))
                       (= :value (get-in reader [:reference :mode]))
                       (= id (:binding-id reader)))))))
          (range (count callback-path) (count path)))))


(defn- nested-structural-readers
  [ctx graph callback-path direct nested names]
  (let [compatible? (if (= 1 (count names)) inferred-unary-readers? closed-parameter-readers?)]
    (into {}
          (keep (fn [parameter]
                  (when-not (contains? direct parameter)
                    (let [matches (get @nested parameter)
                          matches (if (seq (:source-scoped-references ctx))
                                    (remove (partial caller-bound-field? ctx graph callback-path) matches)
                                    matches)]
                      (when (compatible? matches) [parameter matches])))))
          names)))


(defn- recursive-readers
  [ctx graph from direct nested]
  (when (and (not-any? direct recursion/parameters)
             (some #(recursion/step? (get-in ctx [:signatures %]) from graph)
                   (get-in graph [:scopes (second (first from)) :declaration-order])))
    (let [readers (select-keys @nested recursion/parameters)]
      (when (every? (fn [parameter]
                      (let [fields (get readers parameter)]
                        (and (seq fields)
                             (every? (fn [{:keys [address type] :as field}]
                                       (and (whole-parameter-field? field)
                                            (recursion/reader? graph address parameter type)))
                                     fields))))
                    recursion/parameters)
        readers))))


(defn- list-append-control?
  [ctx graph {[[_ path] field-path] :target}]
  (let [builder (get-in graph [:scopes path :fn-id])
        {:keys [tail tail-id]} (get-in ctx [:source-list-fragments builder])]
    (and (= :open tail) (uuid? tail-id) (= [tail-id] field-path))))


(defn- implicit-candidates
  [ctx graph fields lexical]
  (let [sources (into #{} (comp (mapcat deref) (map :from)) lexical)]
    (into []
          (comp (remove #(fully-sourced? % sources))
                (remove (fn [field]
                          (let [leaves (seq (direct-routes field []))]
                            (and leaves (every? (partial list-append-control? ctx graph) leaves)))))
                (map :name))
          fields)))


(defn- callable-plan
  [ctx graph {:keys [from to binding-id target-fn-id] :as edge} fields]
  (let [entry (get-in graph [:scopes (second (first from)) :bindings from])
        expected (reference/expected-callable (:expected-type entry))
        lexical (mapv #(delay (vec (lexical-routes graph % :capture binding-id))) fields)
        original-params (declared-params ctx target-fn-id)
        direct (into {} (map (juxt :name identity)) fields)
        raw-parameters (callback-map/parameters ctx edge original-params direct expected)
        declared (if raw-parameters [:arg] original-params)
        nested (delay (nested-parameter-fields fields))
        lookup-type (when (and (= 1 (count declared)) (not (contains? direct (first declared))))
                      (lookup-domain ctx edge declared (get @nested (first declared))))
        structural-names (when (types/fn-type? expected) (mapv key (types/fn-args expected)))
        structural-nested (if (< 1 (count structural-names))
                            (delay (nested-parameter-fields fields #(= :value (:reference-mode %))))
                            nested)
        recursive (when (or (nil? declared) (= recursion/parameters declared))
                    (recursive-readers ctx graph from direct (if declared nested structural-nested)))
        structural-readers (when-not declared
                             (or recursive
                                 (nested-structural-readers ctx graph (second to) direct structural-nested structural-names)))
        params (if recursive
                 recursion/parameters
                 (reference/select-call-site-params
                   {:structural-names structural-names
                    :declared declared
                    :free-names (into (mapv :name fields) (filter (set (keys structural-readers))) structural-names)
                    :candidate-names (delay (implicit-candidates ctx graph fields lexical))
                    :own-names (into #{} (comp (filter #(= :input-field (:kind %))) (map :name)) fields)}))
        selected (set params)
        parameter-fields (cond
                           recursive (into [] (mapcat recursive) params)
                           declared (explicit-parameter-fields direct nested declared target-fn-id lookup-type)
                           :else (into (filterv #(contains? selected (:name %)) fields)
                                       (mapcat structural-readers) params))
        parameter-set (set parameter-fields)
        captured-fields (remove parameter-set fields)
        call-sites (into [] (mapcat (fn [field]
                                      (map #(assoc % :parameter (:name field)) (direct-routes field [])))) parameter-fields)
        parameter-addresses (set (map :target call-sites))
        captures (into [] (comp (keep-indexed (fn [i field]
                                                (when-not (parameter-set field) @(lexical i))))
                                cat
                                (remove #(parameter-addresses (:from %))))
                       fields)
        sources (into #{} (map :from) captures)
        target-info (or (get-in graph [:scopes (second to) :signature])
                        (variables/signature-in-scope to (get-in ctx [:signatures target-fn-id])))
        parameter-types (if recursive
                          recursion/parameter-types
                          (into {} (map (fn [[name readers]]
                                          [name (if (next readers)
                                                  (or lookup-type (variables/shared-value-domain (map :type readers)))
                                                  (:type (first readers)))]))
                                (group-by :name parameter-fields)))
        raw (reference/callable-contract (assoc target-info :args (into (into {} (map (juxt :name :type)) fields)
                                                                        parameter-types)))
        callable (if (types/fn-type? expected)
                   (reference/call-site-contract expected raw (assoc target-info :lambda-params params)) raw)]
    (cond-> {:parameters params :call-sites call-sites :captures captures :callable-type callable
             :external-captures (into [] (comp (mapcat #(direct-routes % []))
                                               (remove #(or (parameter-addresses (:target %))
                                                            (supplied-by? (:target %) sources)))) captured-fields)
             :hidden (into parameter-addresses (keep :address) parameter-fields)}
      raw-parameters (assoc :raw-envelope-parameters raw-parameters)
      lookup-type (assoc :original-parameters (get-in ctx [:source-scoped-references binding-id :original-parameters]))
      recursive (assoc :recursive-parameters? true))))


(defn- omitted-capture?
  "A migrated use may explicitly seal an unused optional scalar. Match
   only that edge's own omission, never an ordinary user-authored seal."
  [{:keys [bindings]} graph {:keys [binding-id to]} {:keys [target value-path]}]
  (let [[scope [field :as path]] target
        [root prefix] to
        [actual-root actual-path] scope
        nested? (and (= root actual-root) (< (count prefix) (count actual-path))
                     (= prefix (subvec actual-path 0 (count prefix))) (seq value-path))
        node (descriptor/find-node (get-in graph [:scopes actual-path :configured-contract]) path)]
    (when (and (or nested? (and (= to scope) (= [] value-path))) (= [field] path)
               (false? (:required node)) (true? (:terminal node))
               (not-any? #(contains? node %) [:default :default-source :fields]))
      (let [{owner :fn-id via :scope-path} (bindings binding-id)
            local (cond-> (conj (vec via) binding-id)
                    nested? (into (subvec actual-path (count prefix))))
            actual actual-path
            id (if nested?
                 (migration/derived-id :omitted-callback-input owner local path)
                 (migration/derived-id :omitted-callback-input owner binding-id field))
            row (bindings id)]
        (and owner (= id (:id row)) (= owner (:fn-id row))
             (= local (:scope-path row)) (= path (:target-path row))
             (<= (count local) (count actual))
             (= local (subvec actual (- (count actual) (count local))))
             (false? (:required row)) (true? (:terminal row))
             (not-any? row [:expression-kind :value-present :projection-path :type-override-fn-id]))))))


(defn- seal-omissions
  [ctx graph edge {:keys [external-captures] :as plan}]
  (let [omitted (into #{} (comp (filter (partial omitted-capture? ctx graph edge)) (map :target)) external-captures)]
    (cond-> plan
      (seq omitted) (-> (assoc :omitted omitted)
                        (update :hidden into omitted)
                        (update :external-captures #(filterv (complement (comp omitted :target)) %))))))


(defn prepare-edge
  "Partition one incoming use after its target's outgoing uses are resolved."
  [ctx graph {:keys [from to binding-id mode] :as edge}]
  (if (= :resolved-value mode)
    (resolvers/bind-argument graph edge)
    (let [fields (:fields (surface/input-at-scope graph (second to)))]
      (if (= :graph-callable mode)
        (let [{:keys [captures hidden callable-type] :as plan} (seal-omissions ctx graph edge (callable-plan ctx graph edge fields))]
          (-> graph
              (update :input-routes into captures)
              (update :hidden-input-addresses into (into hidden (map :from captures)))
              (assoc-in [:closures from] (dissoc plan :hidden))
              (update-in [:scopes (second (first from)) :bindings from :reference]
                         assoc :capture-resolved? true :callable-type callable-type)))
        (let [routes (into [] (mapcat #(lexical-routes graph % :dependency-input binding-id)) fields)]
          (-> graph
              (update :input-routes into routes)
              (update :hidden-input-addresses into (map :from routes))))))))


(defn initialize
  [graph]
  (assoc graph :input-routes [] :closures {} :resolver-arguments {} :hidden-input-addresses #{}))


(defn prepare
  "Partition from deepest uses outward. The shared runtime selector preserves
   authored [], zero-argument captures, positional inference and ambiguity
   rejection. Lexical routes require stable full field-ID paths; a matching
   display name is never evidence of shared identity."
  [ctx graph]
  (reduce (partial prepare-edge ctx)
          (initialize graph)
          (sort-by (fn [{:keys [to from]}] [(- (count (second to))) (context/address-sort-key from)])
                   (filter #(contains? #{:value :callable-producer :graph-callable :resolved-value} (:mode %)) (:dependencies graph)))))
