(ns graphden.input.surface
  "Typed residual input presentation and a separate frozen-route binder.
   Reference-input groups never denote the bound reference's result fields."
  (:require
    [graphden.input.archived-alias-reads :as alias-reads]
    [graphden.input.context :as context]
    [graphden.input.core :as input]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.syntax :as syntax]
    [graphden.types.core :as types]))


(defn- residual-type
  [declared fields]
  (cond
    (types/marker-type? declared)
    (types/make-marker-type (types/marker-tag declared)
                            (residual-type (types/marker-inner declared) fields))
    (types/refine-type? declared) (residual-type (types/refine-base declared) fields)
    :else (into {} (map (juxt :name :type)) fields)))


(defn- named-fields
  [fields]
  (when-not (= (count fields) (count (set (map :name fields))))
    (context/reject! :ambiguous-public-input {}))
  fields)


(defn- scope-input
  [graph edge-at scope-path]
  (let [scope [(:fn-id graph) scope-path]
        node (get-in graph [:scopes scope-path :remaining-contract])]
    (letfn [(expose
              [node field]
              (let [declared (:name node)
                    public (when (::public-names? graph) (some-> (:public-name node) keyword))
                    named (cond-> (assoc field :name (or public declared))
                            (and public (not= public declared)) (assoc :declared-name declared))]
                (if (and (:public-root node) (::exports graph) (seq scope-path))
                  (do (vswap! (::exports graph) conj named) nil)
                  named)))
            (visit
              [node path]
              (let [address [scope path]]
                (cond
                  (contains? (:hidden-input-addresses graph) address) nil
                  (= :bound (:state node))
                  (when-let [edge (edge-at address)]
                    (when (get-in graph [:scopes (second (:to edge))])
                      (let [child (scope-input graph edge-at (second (:to edge)))
                            required? (boolean (some :required-now? (:fields child)))]
                        (when (seq (:fields child))
                          (expose node {:kind :reference-inputs
                                        :input-scope (:to edge) :result-address address :result-type (:type node)
                                        :reference-binding-id (:binding-id edge) :target-fn-id (:target-fn-id edge)
                                        :reference-mode (:mode edge)
                                        :required required? :required-now? required?
                                        :type (:type child) :fields (:fields child)})))))
                  :else
                  (let [fields (when (:fields node)
                                 (named-fields (into [] (keep #(visit % (conj path (:id %)))) (:fields node))))
                        route {:kind (if (empty? path) :input-record :input-field)
                               :origin-field-id (:id node) :address address
                               :type (if fields (residual-type (:type node) fields) (:type node))
                               :completion-type (:type node) :required (:required node)
                               :required-now? (:required-now? node)
                               :whole-bindable? (and (= :free (:state node))
                                                     (or (nil? fields)
                                                         (and (= (count fields) (count (:fields node)))
                                                              (every? :whole-bindable? fields))))}]
                    (when-not (and (seq (:fields node)) (empty? fields))
                      (expose node (cond-> route fields (assoc :fields fields))))))))]
      (or (visit node []) {:kind :input-record :type {} :fields []}))))


(defn input-at-scope
  "Residual presentation for one use, retaining source addresses and kinds."
  [{:keys [dependencies] ::keys [dependency-indices] :as graph} scope-path]
  (let [edge-at (if dependency-indices
                  #(get dependencies (get dependency-indices %))
                  (into {} (map (juxt :from identity)) dependencies))]
    (scope-input graph edge-at scope-path)))


(defn- route-ledger
  [root]
  (letfn [(walk
            [node path]
            (into {path (dissoc node :fields)}
                  (mapcat (fn [field] (walk field (conj path (:name field))))) (:fields node)))]
    (walk root [])))


(defn- list-input-order
  "When a list exposes all inputs through its operands, follow each operand
   in order and use the first read of a projected field. An inherited alias
   can be declared after the slot that consumes it."
  [{:keys [scopes projections dependencies]} fields]
  (when (and (next fields)
             (some (fn [[path scope]] (and (= 1 (count path)) (get-in scope [:signature-source :generated-list]))) scopes))
    (let [address #(or (:address %) (:result-address %))
          inputs (into {} (map (juxt address identity)) fields)
          links (into {} (map (juxt :from :source)) projections)
          children (into {} (map (juxt :from :to)) dependencies)
          read-input (fn [start]
                       (loop [at start seen #{}]
                         (cond
                           (inputs at) at
                           (or (seen at) (nil? (links at))) nil
                           :else (recur (links at) (conj seen at)))))]
      (letfn [(reads
                [[_ path :as scope]]
                (mapcat (fn [{:keys [id]}]
                          (let [at [scope [id]]
                                [_ child :as next-scope] (children at)]
                            (if (and child (= (inc (count path)) (count child)))
                              (reads next-scope)
                              (when-let [input (read-input at)] [input]))))
                        (get-in scopes [path :remaining-contract :fields])))]
        (let [lists (for [[_ [_ path :as scope]] children
                          :when (and (= 1 (count path)) (get-in scopes [path :signature-source :generated-list]))]
                      scope)
              order (when (= 1 (count lists)) (distinct (reads (first lists))))]
          (when (= (count fields) (count inputs) (count order))
            (mapv inputs order)))))))


(defn- record-inputs?
  "A record parent already declares the order of its fields. When only
   those inputs remain, a consumer reading them in a different order
   must not move controls during a partial edit."
  [{:keys [fns members]} {:keys [fn-id scopes]} fields]
  (when (and (next fields)
             (every? #(and (= :input-field (:kind %)) (= [fn-id []] (first (:address %)))
                           (= 1 (count (second (:address %))))) fields))
    (some (fn [id]
            (let [row (get fns id)]
              (when (and row (not= id fn-id) (empty? (:parent-ids row))
                         (not-any? row [:input-type-fn-id :base-fn-id :return-type-fn-id]))
                (let [slots (set (map :slot-id (get members id)))]
                  (every? (comp slots first second :address) fields)))))
          (get-in scopes [[] :declaration-order]))))


(defn- local-lookup-order
  "When a child reads one input through multiple local lookups, put that
   input before the inherited argument. Keep the optional fallback last."
  [{:keys [fn-id scopes projections]} fields]
  (when (and (= 3 (count fields)) (= [:input :default] (mapv :name (rest fields)))
             (= [true false false] (mapv :required-now? fields))
             (every? #(and (= :input-field (:kind %)) (= [fn-id []] (first (:address %)))) fields))
    (let [[parent argument fallback] fields
          origins (into {} (map (juxt :binding-id :origin-fn-id)) (vals (get-in scopes [[] :bindings])))
          reads (group-by :source projections)
          paths (fn [field] (mapv (comp second first :from) (reads (:address field))))
          local (paths argument)
          defaults (paths fallback)
          inherited (paths parent)]
      (when (and (seq inherited)
                 (every? #(let [owner (origins (first %))] (and owner (not= owner fn-id))) inherited)
                 (< 1 (count (set (map first local))))
                 (every? (set defaults) local)
                 (every? #(and (= fn-id (origins (first %)))
                               (= :key (get-in scopes [% :signature-source :root-entry :lookup-mode]))) defaults))
        [argument parent fallback]))))


(defn- forwarded-call?
  "Keep a callable and its argument together when the same direct call
   receives both. Deeper reads of the argument can precede that call."
  [reads [handler argument & more]]
  (let [[edge & others] (reads (:address handler))
        [[_ via :as scope] target] (:from edge)]
    (and edge (empty? others) (= 1 (count via)) (= target (second (:address handler)))
         (types/callable-signature (:type handler))
         (not (types/callable-signature (:type argument)))
         (some #(= scope (first (:from %))) (reads (:address argument)))
         (every? #(false? (:required-now? %)) more))))


(defn- forwarded-inputs?
  "Nested uses of the same declared names do not establish aliases.
   Preserve independent declarations, including a required argument
   inherited from outside this call before its local optional fallback."
  [ctx {:keys [fn-id projections]} fields]
  (when (and (next fields) (seq projections))
    (let [reads (group-by :source projections)
          slots (mapv (comp first second :address) fields)
          sources (mapv #(get-in ctx [:fields % :source-slot-id]) slots)
          independent? (or (every? nil? sources)
                           (forwarded-call? reads fields)
                           (and (= [true false] (mapv :required fields))
                                (nil? (second sources))
                                (not-any? #{(first sources)} slots)))]
      (and independent?
           (every? (fn [{:keys [kind address name]}]
                     (let [[[owner path] [slot :as target-path]] address
                           callers (reads address)]
                       (and (= :input-field kind) (= owner fn-id) (= [] path) (seq callers)
                            (= 1 (count target-path)) (keyword? name)
                            (= (clojure.core/name name) (get-in ctx [:fields slot :name]))
                            (every? (fn [{[[root via] [id :as target]] :from}]
                                      (and (= root owner) (seq via) (= 1 (count target))
                                           (= (clojure.core/name name) (get-in ctx [:fields id :name]))))
                                    callers))))
                   fields)))))


(defn- shared-capture?
  "An argument can supply its original reader in a child that also
   captures a field from the caller. A sibling reading the same field
   does not put the capture ahead of the declared argument."
  [ctx {:keys [fn-id projections]} [argument capture & more]]
  (let [root [fn-id []]
        slot (fn [field] (first (second (:address field))))
        source (get-in ctx [:fields (slot argument) :source-slot-id])]
    (when (and capture (empty? more) source
               (every? #(and (= :input-field (:kind %)) (= [root [(slot %)]] (:address %)))
                       [argument capture]))
      (let [reads (group-by :source projections)
            [{[[owner via] path] :from} & others] (reads (:address argument))
            uses (map :from (reads (:address capture)))]
        (and (= owner fn-id) (= 1 (count via)) (= path [source]) (empty? others)
             (some (fn [[[_ route]]] (and (= 1 (count route)) (not= route via))) uses)
             (some (fn [[[_ route]]] (and (next route) (= (first via) (first route)))) uses)
             (every? (fn [[[id route] [field :as target]]]
                       (and (= id owner) (seq route) (= 1 (count target))
                            (= (name (:name capture)) (get-in ctx [:fields field :name]))))
                     uses))))))


(defn- paired-input-order
  "When two names select different readers, present the local alias
   before its inherited source without changing either address."
  [ctx {:keys [fn-id]} fields]
  (when (alias-reads/precedence? (get-in ctx [:fns fn-id :constraint]))
    (let [scope [fn-id []]
          by-address (into {} (map (juxt :address identity)) fields)
          [pair & others] (for [{[[owner path] [slot]] :address :as field} fields
                                :let [source (get-in ctx [:fields slot :source-slot-id])
                                      parent (by-address [scope [source]])]
                                :when (and (= owner fn-id) (= [] path) source parent (not= field parent)
                                           (= :input-field (:kind field) (:kind parent)))]
                            [field parent])]
      (when (and pair (empty? others))
        (into pair (remove (set pair)) fields)))))


(defn- alias-default-order
  "Present a declared alias before the inherited field it supplies by default.
   The inherited field remains independently bindable, including explicit nil."
  [ctx {:keys [fn-id scopes]} fields]
  (when (= 2 (count fields))
    (let [scope [fn-id []]
          by-address (into {} (map (juxt :address identity)) fields)]
      (some (fn [{:keys [id default-source]}]
              (let [preferred (by-address [scope [id]])
                    local-field (by-address default-source)]
                (when (and preferred local-field (not= preferred local-field)
                           (= :input-field (:kind preferred) (:kind local-field))
                           (= [:union :null [:map :keyword :any]] (:type local-field) (:type preferred))
                           (false? (:required local-field)) (false? (:required-now? local-field))
                           (= scope (first default-source)) (= 1 (count (second default-source)))
                           (= id (get-in ctx [:fields (first (second default-source)) :source-slot-id])))
                  ;; Both names can be omitted. The optional alias supplies
                  ;; nil in that case, even if the inherited reader is required.
                  [local-field (assoc preferred :required false :required-now? false)])))
            (get-in scopes [[] :remaining-contract :fields])))))


(defn- direct-argument-order
  "A local call forwarding its own field precedes a renamed capture inside
   an inherited call. Same-name relays keep their original use order."
  [ctx {:keys [fn-id scopes projections]} fields]
  (when (and (next fields) (seq projections) (every? #(= :input-field (:kind %)) fields))
    (let [scope [fn-id []]
          reads (group-by :source projections)
          [prefix tail] (split-with #(not (reads (:address %))) fields)
          [capture argument & more] tail
          [direct & others] (reads (:address argument))
          [nested & extra] (reads (:address capture))
          [[_ via] path] (:from direct)
          [[root chain] nested-path] (:from nested)
          origins (into {} (map (juxt :binding-id :origin-fn-id)) (vals (get-in scopes [[] :bindings])))
          parent (origins (first chain))
          inherited (first (second (:address capture)))
          capture-name (get-in ctx [:fields inherited :name])
          reader (get-in ctx [:fields (first nested-path) :name])]
      (when (and direct nested (empty? more) (empty? others) (empty? extra)
                 (= scope (first (:address capture)) (first (:address argument)))
                 (= 1 (count path) (count via) (count (second (:address capture))))
                 (= path (second (:address argument)))
                 (= fn-id root (ffirst (:from direct)) (origins (first via)))
                 (< 1 (count chain)) parent (not= parent fn-id)
                 (= 1 (count nested-path)) (string? capture-name) (string? reader) (not= capture-name reader)
                 (uuid? (get-in ctx [:fields inherited :source-slot-id]))
                 (nil? (get-in ctx [:fields (first path) :source-slot-id])))
        (into (vec prefix) [argument capture])))))


(defn- forwarded-call-addresses
  "When a nested call receives the complete public signature in its own
   names, its callable is an argument before its body reads the captures."
  [inputs links scope fields]
  (let [source (fn [address]
                 (loop [at address seen #{}]
                   (when-not (seen at)
                     (if-let [next-address (links at)]
                       (recur next-address (conj seen at))
                       at))))
        arguments (keep (fn [{:keys [id name]}]
                          (let [at (source [scope [id]])]
                            (when (= name (:name (inputs at))) at))) fields)
        handler (inputs (first arguments))]
    (when (and (:required-now? handler) (types/callable-signature (:type handler))
               (= (count inputs) (count arguments)) (= (set (keys inputs)) (set arguments)))
      arguments)))


(defn- declared-input-order
  "Order declared and exported fields by their first use. Follow aliases
   to the supplied input. A projection of a computed result does not move
   the producer or any of its inputs ahead of its declaration. A deferred
   callback reads captures only after its caller receives its inputs.
   When all inputs are callbacks, their uses inside the body establish
   their relative order."
  [{:keys [fn-id scopes projections dependencies closures]} fields]
  (when (and fn-id (next fields) (seq projections)
             (every? #(and (= :input-field (:kind %)) (= fn-id (ffirst (:address %)))) fields))
    (let [inputs (into {} (map (juxt :address identity)) fields)
          links (into {} (map (juxt :from :source)) projections)
          children (into {} (map (juxt :from :to)) dependencies)
          deferred (when-not (every? (comp types/callable-signature :type) fields) closures)
          callable? (some (comp types/callable-signature :type) fields)
          addresses (fn [[_ path :as scope]]
                      (let [ports (get-in scopes [path :remaining-contract :fields])]
                        (or (when (and callable? (seq path) (>= (count ports) (count inputs)))
                              (forwarded-call-addresses inputs links scope ports))
                            (for [port ports] [scope [(:id port)]]))))]
      (when (every? (fn [[from source]]
                      (or (not (children source)) (some #{from} (addresses (first from)))))
                    links)
        (loop [pending (addresses [fn-id []]) seen #{} result []]
          (if-let [at (first pending)]
            (let [tail (rest pending)]
              (if (seen at)
                (recur tail seen result)
                (recur (cond
                         (and (links at) (not (children (links at)))) (cons (links at) tail)
                         (contains? deferred at) tail
                         (children at) (concat (addresses (children at)) tail)
                         :else tail)
                       (conj seen at)
                       (cond-> result (inputs at) (conj (inputs at))))))
            (when (= (count fields) (count result) (count inputs))
              result)))))))


(defn- exported-call-order
  "When a child supplies an inherited argument through its own call,
   expose that call's inputs before independent parent calls. If the
   parent reads a computed result, keep declaration order unless the
   child supplies a single forwarded input at the same field address.
   A required callable of the consuming parent retains its position."
  [{:keys [fn-id scopes projections]} exports]
  (when (and fn-id (next exports) (every? #(= :input-field (:kind %)) exports))
    (let [{:keys [bindings declaration-order]} (get scopes [])
          origins (into {} (map (juxt :binding-id :origin-fn-id)) (vals bindings))
          ranks (zipmap (reverse declaration-order) (range))
          rank (fn [{[[root [edge]] _] :address}]
                 (when (and (= fn-id root) edge) (ranks (origins edge))))
          positions (mapv rank exports)
          exported (set (map #(get-in % [:address 0 1 0]) exports))
          inherited (filter (fn [{:keys [from source]}]
                              (let [consumer (get-in from [0 1 0])
                                    producer (get-in bindings [source :binding-id])]
                                (and (= fn-id (origins producer))
                                     (origins consumer) (not= fn-id (origins consumer)))))
                            projections)
          coupled? (some (fn [{:keys [from source]}]
                           (and (exported (get-in from [0 1 0])) (exported (get-in bindings [source :binding-id]))))
                         inherited)
          callable? (some #(and (:required-now? %) (types/callable-signature (:type %))
                                (some-> (rank %) pos?)) exports)
          forwarded? (and coupled? (not callable?) (apply = (map :source inherited))
                          (some (fn [{:keys [from source]}]
                                  (and (exported (get-in from [0 1 0]))
                                       (= (second from) (second source))))
                                inherited))]
      (when (and (= fn-id (last declaration-order)) (every? some? positions)
                 (some zero? positions) (some pos? positions) (or (not coupled?) forwarded?))
        (vec (sort-by rank exports))))))


(defn- shared-call-order
  "When two operands supply each other, traversal can visit a shared
   argument before its declaration. Use the one call that reads every
   exported slot at its original identity, if there is exactly one."
  [{:keys [fn-id scopes projections]} exports]
  (when (and (>= (count exports) 3) (every? #(= :input-field (:kind %)) exports))
    (let [addresses (set (map :address exports))
          branches (set (map #(get-in % [0 1 0]) addresses))
          slots (into {} (map (juxt #(get-in % [:address 1 0]) identity)) exports)
          links (filter (fn [{:keys [from source]}]
                          (and (addresses source) (= fn-id (ffirst from))
                               (= (second from) (second source))
                               (not= (get-in from [0 1 0]) (get-in source [0 1 0])))) projections)]
      (when (and (= 2 (count branches)) (not (contains? branches nil))
                 (= (count exports) (count slots))
                 (every? (fn [[[root _] path]] (and (= root fn-id) (= 1 (count path)))) addresses)
                 (= branches (set (map #(get-in % [:from 0 1 0]) links))
                    (set (map #(get-in % [:source 0 1 0]) links))))
        (let [reads (into addresses (map :from) links)
              [scope & more] (filter (fn [scope] (every? #(reads [scope [%]]) (keys slots)))
                                     (set (map first addresses)))
              fields (into [] (keep (comp slots :id)) (get-in scopes [(second scope) :remaining-contract :fields]))]
          (when (and scope (empty? more) (= (count exports) (count fields) (count (set fields))))
            fields))))))


(defn- computed-override-order
  "Place an optional override after the inputs to its computed fallback.
   A direct literal or a default from another free field has no such call."
  [{:keys [scopes projections]} [first-field & others :as fields]]
  (let [[[owner via] [slot]] (:address first-field)
        field (some #(when (= slot (:id %)) %) (get-in scopes [via :remaining-contract :fields]))
        source (:default-source field)
        binding (get-in scopes [via :bindings source])
        path (conj via (:binding-id binding))
        arguments (set (map :address others))
        inside? (fn [[[_ route]]]
                  (and (<= (count path) (count route)) (= path (subvec route 0 (count path)))))]
    (if (and (seq others) source (= [owner via] (first source))
             (false? (:required-now? first-field)) (= :value (get-in binding [:reference :mode]))
             (= :ref (get-in binding [:expression :kind]))
             (or (some inside? arguments)
                 (some #(and (arguments (:source %)) (inside? (:from %))) projections)))
      (conj (vec others) first-field)
      fields)))


(defn- public-field-order
  "Prefer complete operand or alias order. Otherwise interleave exports.
   A projection can read an alias before its declaration. Keep the order
   within both groups, including ties at a shared reference. In this fallback preserve the
   declaration-first presentation for callable inputs."
  [{:keys [scopes dependencies projections] :as graph} declared exports]
  (let [positions (zipmap (map :id (get-in scopes [[] :remaining-contract :fields])) (range))
        references (into {} (keep (fn [{:keys [from to]}]
                                    (when (= 1 (count (second to)))
                                      [(first (second to)) (first (second from))]))) dependencies)
        position (fn [[[_ via] [field]]] (positions (if (seq via) (references (first via)) field)))
        earliest (reduce (fn [order {:keys [source from]}]
                           (let [[[_ via] [field]] source
                                 read-at (position from)]
                             (if (and (empty? via) (positions field) read-at)
                               (update order field min read-at)
                               order)))
                         positions projections)
        address #(or (:address %) (:result-address %))
        local (mapv #(earliest (first (second (address %)))) declared)
        nested (mapv #(position (address %)) exports)
        ordered? #(and (seq %) (every? some? %) (apply <= %))
        fields (into declared exports)]
    (or (when (seq exports) (list-input-order graph fields))
        (when (empty? declared) (exported-call-order graph exports))
        (when (empty? declared) (shared-call-order graph exports))
        (declared-input-order graph fields)
        (when (and (ordered? local) (ordered? nested) (not-any? (comp types/callable-signature :type) fields))
          (mapv second (sort-by first (map vector (concat local nested) fields))))
        fields)))


(defn project
  "Produce a nested typed surface with authored names and explicit route kinds.
   A bound ref at :left exposes a :reference-inputs group, never a reopened
   result field. Completion constraints and source identities stay separate."
  [ctx graph]
  (context/call-with-types
    ctx
    (fn []
      (let [exports (volatile! [])
            root (input-at-scope (assoc graph ::public-names? true ::exports exports) [])
            ;; A declaration can expose a particular use at the root. Keep
            ;; the original address for binding, invocation and diagnostics.
            root (if (seq @exports)
                   (let [fields (named-fields (computed-override-order graph (public-field-order graph (:fields root) @exports)))]
                     (assoc root :fields fields :type (residual-type (:type root) fields)))
                   (if-let [fields (or (local-lookup-order graph (:fields root)) (when-not (or (record-inputs? ctx graph (:fields root))
                                                                                               (forwarded-inputs? ctx graph (:fields root))
                                                                                               (shared-capture? ctx graph (:fields root)))
                                                                                   (or (paired-input-order ctx graph (:fields root))
                                                                                       (direct-argument-order ctx graph (:fields root))
                                                                                       (alias-default-order ctx graph (:fields root))
                                                                                       (declared-input-order graph (:fields root)))))]
                     (assoc root :fields fields)
                     root))]
        {:snapshot-id (:snapshot-id ctx) :fn-id (:fn-id graph) :root root
         :routes (route-ledger root)
         :scope-contracts (into {} (map (fn [[path node]]
                                          [[(:fn-id graph) path] (:configured-contract node)])) (:scopes graph))
         :bindings (into {} (mapcat (comp :bindings val)) (:scopes graph))}))))


(defn- validate-snapshot!
  [ctx surface]
  (when-not (and (some? (:snapshot-id surface)) (= (:snapshot-id ctx) (:snapshot-id surface)))
    (context/reject! :stale-input-surface {:fn-id (:fn-id surface)})))


(defn- field-names
  [contract path]
  (loop [node contract ids path names []]
    (if-let [id (first ids)]
      (let [field (descriptor/node-at node [id])]
        (recur field (next ids) (conj names (:name field))))
      names)))


(defn- declared-record-value
  [{:keys [fields]} value]
  (if (and (map? value) (seq fields))
    (let [aliases (into {} (keep (fn [{:keys [name declared-name]}]
                                   (when declared-name [name declared-name]))) fields)
          by-name (into {} (map (juxt :name identity)) fields)
          old-names (into #{} (remove by-name) (vals aliases))]
      (when (some old-names (keys value))
        (context/reject! :unknown-public-input {}))
      (reduce-kv (fn [record name field-value]
                   (assoc record (get aliases name name)
                          (declared-record-value (by-name name) field-value)))
                 {} value))
    value))


(defn- bind-expression
  [surface state node form options]
  (let [[scope path] (:address node)
        contract (get-in surface [:scope-contracts scope])
        form (if (and (vector? form) (= :value (first form)) (= 2 (count form)))
               [:value (declared-record-value node (second form))]
               form)
        full-form (reduce (fn [form name] {name form}) form (reverse (field-names contract path)))
        expression (syntax/parse-expression contract scope full-form options)]
    (input/bind-input contract state scope expression)))


(defn- bind-route
  [surface state node form options]
  (when-not (:whole-bindable? node)
    (context/reject! :occupied-public-input {:address (:address node)}))
  (bind-expression surface state node form options))


(defn- public-record
  [node]
  (let [public (some-> (:public-name node) keyword)]
    (cond-> node
      public (assoc :name public :declared-name (:name node))
      (:fields node) (update :fields #(named-fields (mapv public-record %))))))


(defn replace-expression
  "Replace one owned occurrence in a frozen surface. A temporarily vacant
   field need not satisfy the return contract. The caller checks the postimage."
  [ctx surface [scope path :as address] id form options]
  (validate-snapshot! ctx surface)
  (let [prior (get-in surface [:bindings address])
        contract (get-in surface [:scope-contracts scope])]
    (when-not (and (uuid? id) (= id (:binding-id prior))
                   (= (:fn-id surface) (:origin-fn-id prior) (first scope)))
      (context/reject! :unknown-public-input {}))
    (bind-expression surface (dissoc (:bindings surface) address)
                     (assoc (public-record (descriptor/node-at contract path)) :address address)
                     form (assoc options :binding-id (constantly id)))))


(defn bind-input
  "Bind through this surface's frozen routes, using the existing expression
   grammar and occupancy algebra. This is separate from declared source :bind.
   options supplies :name->id and :binding-id; no rows are persisted. Optional
   state permits incremental edits and defaults to the analyzed occupancy."
  ([ctx surface form options] (bind-input ctx surface (:bindings surface) form options))
  ([ctx surface state form options]
   (validate-snapshot! ctx surface)
   (letfn [(bind-node
             [state node form]
             (if (and (:fields node) (map? form))
               (let [by-name (into {} (map (juxt :name identity)) (:fields node))]
                 (when-not (every? #(contains? by-name %) (keys form))
                   (context/reject! :unknown-public-input {}))
                 (reduce (fn [state field]
                           (if (contains? form (:name field))
                             (bind-node state field (get form (:name field))) state))
                         state (:fields node)))
               (if (= :reference-inputs (:kind node))
                 (context/reject! :reference-inputs-require-partial-map {})
                 (bind-route surface state node form options))))]
     (bind-node (input/merge-bindings (:bindings surface) state) (:root surface) form))))
