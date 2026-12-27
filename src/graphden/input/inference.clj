(ns graphden.input.inference
  "Signature ordering over canonical reference and projection dependencies.
   Rules run through the existing checker adapter, never through implementations."
  (:require
    [graphden.input.callback-map :as callback-map]
    [graphden.input.captures :as captures]
    [graphden.input.checking :as checking]
    [graphden.input.conditional-reads :as conditional-reads]
    [graphden.input.context :as context]
    [graphden.input.list-signature :as list-signature]
    [graphden.input.lookup-abi :as lookup-abi]
    [graphden.input.mcp-upsert-guard :as mcp-upsert]
    [graphden.input.metadata :as metadata]
    [graphden.input.nullable-operands :as nullable-operands]
    [graphden.input.projections :as projections]
    [graphden.input.resolvers :as resolvers]
    [graphden.input.signatures :as signatures]
    [graphden.input.surface :as surface]))


(defn with-root-signatures
  "Seed traversal with frozen root declarations. These are provisional shapes,
   not inferred target signatures; reference checks must wait for analysis."
  [ctx implementations]
  (reduce-kv (fn [ctx fn-id {:keys [root-entry]}]
               (when-not (and (map? root-entry) (:return root-entry))
                 (context/reject! :signature-provider-required {:fn-id fn-id}))
               (update-in ctx [:signatures fn-id] #(merge root-entry %)))
             ctx implementations))


(defn- scope-dependencies
  [graph]
  (let [edges (projections/value-dependencies graph (:projections graph))
        targets (into {} (map (fn [{:keys [from to mode]}]
                                (when (= :unresolved mode)
                                  (let [entry (get-in graph [:scopes (second (first from)) :bindings from])]
                                    (context/reject! :reference-mode-required {:address from :reason (get-in entry [:reference :reason])})))
                                [from (second to)])) (:dependencies graph))
        ;; A call already waits for its target scope. That scope waits for
        ;; every binding it owns, so copying their entire transitive closure
        ;; into each caller adds no ordering constraint. Keep external reads,
        ;; including projections onto just one binding of a sibling scope.
        reachable (reduce (fn [result address]
                            (let [target (targets address)
                                  owned (when target (get-in graph [:scopes target :bindings]))
                                  direct (if target #{target} #{})]
                              (assoc result address
                                     (reduce (fn [deps child]
                                               (if (contains? owned child)
                                                 deps
                                                 (into deps (get result child))))
                                             direct (get edges address)))))
                          {} (projections/value-order edges))]
    (into {} (map (fn [[path node]]
                    [path (into #{} (mapcat #(get reachable % #{})) (keys (:bindings node)))])) (:scopes graph))))


(defn- dependency-order
  [graph]
  (let [dependencies (scope-dependencies graph)
        dependents (reduce-kv (fn [result scope dependencies]
                                (reduce #(update %1 %2 (fnil conj #{}) scope) result dependencies))
                              {} dependencies)
        scope-key (memoize #(mapv str %))
        sorted-paths #(into (sorted-set-by (fn [a b] (compare (scope-key a) (scope-key b)))) %)]
    (loop [pending dependencies
           ready (sorted-paths (keep (fn [[scope dependencies]] (when (empty? dependencies) scope)) dependencies))
           result []]
      (if-let [scope (first ready)]
        (let [pending (dissoc pending scope)
              pending (reduce #(update %1 %2 disj scope) pending (get dependents scope))
              next-ready (keep #(when (empty? (get pending %)) %) (get dependents scope))]
          (recur pending (into (disj ready scope) next-ready) (conj result scope)))
        (if (empty? pending)
          result
          (context/reject! :signature-dependency-cycle {}))))))


(defn- prepare-reference
  [ctx graph edge-index]
  (let [{:keys [from to mode] :as edge} (get-in graph [:dependencies edge-index])
        entry-path [:scopes (second (first from)) :bindings from]
        entry (get-in graph entry-path)
        target (signatures/reference-signature graph to (:expected-type entry))
        _ (when-not target (context/reject! :reference-signature-required {:address from}))
        dispatch (if (= :resolved-value mode)
                   {:mode :resolved-value :actual-type (:return target)}
                   (callback-map/classify-reference (:host-selector? entry)
                                                    (or (:dispatch-type entry) (:expected-type entry))
                                                    target))
        mode (:mode dispatch)]
    (when-not (contains? #{:value :graph-callable :callable-producer :resolved-value} mode)
      (context/reject! :reference-mode-required {:address from :reason (:reason dispatch)}))
    (let [entry (assoc entry :reference dispatch)
          graph (-> graph (assoc-in (conj entry-path :reference) dispatch)
                    (assoc-in [:dependencies edge-index :mode] mode))
          asserted (metadata/asserted-read-type (get-in graph [:scopes (second (first from))]) entry (:actual-type dispatch))
          literal-choice (or (conditional-reads/literal-result-type graph from entry (:expected-type entry))
                             (lookup-abi/literal-result-type graph from entry (:expected-type entry)))
          graph (cond-> graph
                  literal-choice (assoc-in (conj entry-path :literal-result-type) literal-choice)
                  asserted (assoc-in (conj entry-path :asserted-read-type) asserted))]
      (if (= :resolved-value mode)
        graph
        (captures/prepare-edge ctx graph (assoc edge :mode mode))))))


(defn- reference-index
  [dependencies]
  (reduce-kv (fn [index offset {:keys [from to mode] :as edge}]
               (let [target (second to)]
                 (cond-> (-> index
                             (update-in [:outgoing (second (first from))] (fnil conj []) offset)
                             (assoc-in [:by-address from] offset))
                   (and (= :resolved-value mode) (not (contains? (:resolvers index) target)))
                   (assoc-in [:resolvers target] edge))))
             {:outgoing {} :by-address {} :resolvers {}} dependencies))


(defn- infer-scope
  [ctx implementations infer-signature references graph path]
  (let [graph (reduce (partial prepare-reference ctx) graph (get-in references [:outgoing path]))
        incoming (get-in references [:resolvers path])
        graph (if incoming (resolvers/bind-argument graph incoming) graph)
        graph (conditional-reads/install graph path implementations (::conditional-reads/baseline-readers ctx))
        graph (mcp-upsert/install graph path implementations)
        graph (nullable-operands/bound-map-removal graph path (get implementations (get-in graph [:scopes path :fn-id])))
        graph (list-signature/check-index-operand ctx implementations graph path)
        node (get-in graph [:scopes path])
        scope [(:fn-id graph) path]
        result (signatures/infer-use ctx graph scope (get implementations (:fn-id node)) infer-signature)
        diagnostics (into [] (keep (fn [[_ proof]]
                                     (when (= :deferred (:status proof))
                                       {:code (:reason proof) :address (:address proof)
                                        :expected-type (:expected-type proof)}))) (:argument-proofs result))]
    (-> graph
        (signatures/install-inferred-signature path (:signature result))
        (assoc-in [:scopes path :signature-source] (:signature-source result))
        (cond-> (seq (:operand-reads result))
          (update :list-operand-read-types (fnil into {}) (map (juxt :address :type) (vals (:operand-reads result)))))
        (cond-> (seq (:disjunction-reads result))
          (update-in [:scopes path :bindings]
                     (fn [bindings]
                       (reduce-kv (fn [out address type]
                                    (assoc-in out [address :disjunction-read-type] type))
                                  bindings (:disjunction-reads result)))))
        (assoc-in [:scopes path :signature-proofs] (:argument-proofs result))
        (update-in [:scopes path :substitution] checking/merge-solutions (:substitution result))
        (update-in [:scopes path :diagnostics] into diagnostics)
        (update :diagnostics into diagnostics))))


(defn analyze
  "Infer target uses before classifying their incoming references. Explicit
   projections participate in ordering. Lexical captures are routed after the
   target's authored/configured signature is known, preserving mode selection
   independently of speculative caller capture values."
  [ctx graph {:keys [implementations infer-signature]}]
  (when-not (and (map? implementations) (fn? infer-signature))
    (context/reject! :signature-provider-required {}))
  ;; Inference changes edge modes in place. Their order and endpoints are
  ;; fixed by traversal, and stored-value resolver edges keep their mode.
  (let [references (reference-index (:dependencies graph))
        initial (-> graph
                    resolvers/mark-boundaries
                    captures/initialize
                    (assoc ::surface/dependency-indices (:by-address references)
                           ::conditional-reads/implementations implementations))]
    (-> (reduce (partial infer-scope ctx implementations infer-signature references)
                (signatures/with-inference-view ctx initial)
                (dependency-order graph))
        (dissoc ::signatures/inference-view ::surface/dependency-indices ::conditional-reads/implementations)
        (assoc-in [:coverage :signatures] true))))
