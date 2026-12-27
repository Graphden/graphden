(ns graphden.input.projections
  "Typed field routes and demand propagation over the derived use-scope graph."
  (:require
    [graphden.input.context :as context]
    [graphden.input.core :as input]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.migration :as migration]
    [graphden.input.native-input-links :as links]
    [graphden.input.signatures :as-alias signatures]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(defn- prefix?
  [a b]
  (and (<= (count a) (count b)) (= a (subvec b 0 (count a)))))


(defn- contract-at
  [graph [root path]]
  (or (when (= root (:fn-id graph))
        (get-in graph [:scopes path :configured-contract]))
      (context/reject! :unknown-projection-scope {:scope [root path]})))


(defn- entries
  [graph]
  (into {} (mapcat (comp :bindings val)) (:scopes graph)))


(defn- source-bindings
  [addresses-by-scope [scope path]]
  (into #{}
        (filter (fn [[_ other-path]]
                  (or (prefix? path other-path) (prefix? other-path path))))
        (get addresses-by-scope scope)))


(defn value-dependencies
  "Binding dependency addresses, including explicit and lexical cell routes.
   Used by cycle validation and signature ordering; never evaluates a value."
  [graph routes]
  (let [addresses-by-scope (group-by first (concat (keys (entries graph)) (map :from (:input-routes graph))))
        projection-edges (into {} (map (fn [{:keys [from source]}]
                                         [from (source-bindings addresses-by-scope source)])) routes)]
    (reduce (fn [edges {:keys [from to]}]
              (update edges from (fnil into #{}) (get addresses-by-scope to)))
            projection-edges (:dependencies graph))))


(defn value-order
  "Dependency-first order without recursive stack growth. Cycles reject."
  [edges]
  (let [address-key (memoize context/address-sort-key)
        roots (reverse (sort-by address-key (keys edges)))]
    (loop [pending (mapv #(vector % false) roots) active #{} visited #{} result []]
      (if-let [[address exit?] (peek pending)]
        (cond
          exit? (recur (pop pending) (disj active address) (conj visited address) (conj result address))
          (contains? visited address) (recur (pop pending) active visited result)
          (contains? active address) (context/reject! :projection-cycle {:address address})
          :else
          (recur (into (conj (pop pending) [address true])
                       (map #(vector % false))
                       (reverse (sort-by address-key (get edges address))))
                 (conj active address) visited result))
        result))))


(defn- optional-rename?
  [renames {:keys [binding-id origin-fn-id address]} [source-scope [source-id :as source-path]] source-node target]
  (let [[target-scope [target-id :as target-path]] address
        witness (get renames binding-id)
        domain (:type witness :any)]
    (and (= source-scope target-scope)
         (= [source-id] source-path) (= [target-id] target-path)
         (false? (:required source-node)) (= domain (:type source-node) (:type target))
         (= {:origin-fn-id origin-fn-id :source-id source-id :target-id target-id}
            (dissoc witness :type)))))


(defn- callback-only-source?
  "An optional field forwarded into a private initializer stays absent when
   omitted. Propagate its reader's requiredness only when an ordinary use can
   consume it outside a callback. Its checked field read stays in place."
  [graph by-source by-scope {:keys [source from]}]
  (let [[parent source-path] source
        [root prefix] parent
        [child ids] from
        edge (get by-scope child)
        writer (:from edge)
        reads (get by-source writer)]
    (when (and (= :value (:mode edge)) (= parent (first writer)) (seq reads)
               (= 1 (count source-path) (count ids) (count (get by-source source))))
      (let [field (descriptor/find-node (contract-at graph parent) source-path)
            target (descriptor/find-node (contract-at graph child) ids)
            computed (descriptor/find-node (contract-at graph parent) (second writer))
            arguments (get-in graph [:scopes prefix :signature-source :argument-paths])]
        (and (false? (:required field)) (false? (:required target)) (some? (:type target))
             (= (:type field) (:type target))
             (not-any? :fields [field target computed]) (seq arguments)
             (not-any? #{source-path (second writer)} (vals arguments))
             (every? (fn [{[[other path] fields] :from}]
                       (and (= ids fields) (= root other) (prefix? prefix path)
                            (some (fn [n] (= :graph-callable (:mode (get by-scope [root (subvec path 0 n)]))))
                                  (range (inc (count prefix)) (inc (count path)))))) reads)
             (not-any? #(contains? #{source writer} (:source %)) (:input-routes graph)))))))


(defn identity-presence
  "An optional field keeps the original presence of a proved identity return.
   The producer's value is still read through its own checked cell."
  [graph edge [scope field] actual-type]
  (when (= :value (:mode edge))
    (let [target (descriptor/find-node (contract-at graph scope) field)
          signature (get-in graph [:scopes (second (:to edge)) :signature])
          input (:graphden.input.signatures/optional-identity signature)
          origin (:source input)]
      (when (and input (= (:to edge) (first origin))
                 (= (:type input) (if (= :sequence (:type target)) [:list :any] (:type target)))
                 (false? (:required target)) (not (contains? target :default)) (nil? (:default-source target))
                 (= (:return signature) (:nullable-type input (types/make-union [:null (:type input)])))
                 (or (= actual-type (:return signature)) (and (:nullable-return? input) (= :any actual-type))))
        {:presence-source origin :actual-type (:type input)}))))


(defn- bound-dictionary-read-type
  "A checked dictionary keeps its type through a nullable forwarding field
   when it comes from a root input or an occupied producer."
  [graph by-writer source declared {:keys [address binding-id expression reference]}]
  (let [{:keys [actual-type mode] upstream :source} reference]
    (when (and (= source address) (uuid? binding-id)
               (= :projection mode (:kind expression))
               (types/map-type? actual-type) (types/union-type? declared)
               (not (types/type-any? types/type-var? actual-type))
               (= #{:null actual-type} (set (types/union-members declared)))
               (= upstream ((juxt :scope :path) expression))
               (not-any? some? (map reference [:presence-source :nil-when-absent? :callback-only?])))
      (let [[[root parent] fields] upstream
            [[owner scope] local] source
            bound (get-in graph [:scopes parent :bindings upstream])
            child (conj parent (:binding-id bound))
            target (get-in bound [:expression :fn-id])
            producer (get-in graph [:scopes child])]
        (when (and (= root owner (:fn-id graph))
                   (= 1 (count fields) (count local)) (prefix? parent scope)
                   (or (and (empty? parent) (nil? bound)
                            (let [contract (get-in graph [:scopes parent :configured-contract])
                                  field (descriptor/find-node contract fields)]
                              (and field (not (contains? field :default)) (nil? (:default-source field))
                                   (= actual-type (:type field) (descriptor/read-type-at contract fields)))))
                       (and (= upstream (:address bound)) (uuid? (:binding-id bound)) (uuid? target)
                            (= :ref (get-in bound [:expression :kind]))
                            (= :value (get-in bound [:reference :mode]))
                            (= target (:fn-id producer))
                            (= actual-type (get-in bound [:reference :actual-type]) (get-in producer [:signature :return]))
                            (some #(= [upstream [root child] :value target]
                                      (mapv % [:from :to :mode :target-fn-id])) (by-writer upstream)))))
          actual-type)))))


(defn- projected-null?
  "A chain of occupied nullable projections retains an explicit null literal."
  [graph source]
  (loop [[scope path :as address] source seen #{}]
    (when-not (seen address)
      (let [node (get-in graph [:scopes (second scope)])
            {:keys [binding-id expression reference] :as entry} (get-in node [:bindings address])
            contract (:configured-contract node)]
        (when (and (= (:fn-id graph) (first scope))
                   (= address (:address entry)) (uuid? binding-id)
                   (descriptor/find-node contract path)
                   (types/subtype? :null (descriptor/read-type-at contract path))
                   (not-any? reference [:presence-source :nil-when-absent? :callback-only?]))
          (case (:kind expression)
            :projection
            (let [upstream ((juxt :scope :path) expression)]
              (when (and (or (nil? reference) (= :projection (:mode reference)))
                         (or (nil? (:source reference)) (= upstream (:source reference))))
                (recur upstream (conj seen address))))

            :value
            (and (= {:kind :value :value nil} expression)
                 (= [:literal :null] ((juxt :mode :actual-type) reference))
                 (= :checked (get-in node [:proofs address :status])))

            nil))))))


(defn- bound-list-read-type
  "Keep the declared type of an occupied list producer through its exact projections."
  [graph by-writer source declared]
  (when (types/list-type? (types/strip-null declared))
    (loop [[scope path :as address] source seen #{}]
      (when (and (= (:fn-id graph) (first scope)) (= 1 (count path)) (not (seen address)))
        (let [{:keys [binding-id expression reference] :as entry}
              (get-in graph [:scopes (second scope) :bindings address])]
          (when (and (= address (:address entry)) (uuid? binding-id)
                     (not-any? reference [:presence-source :nil-when-absent? :callback-only?]))
            (case (:kind expression)
              :projection
              (let [[parent fields :as upstream] ((juxt :scope :path) expression)]
                (when (and (contains? #{:unresolved :projection} (:mode reference))
                           (or (= :unresolved (:mode reference)) (= upstream (:source reference)))
                           (= (:fn-id graph) (first parent)) (= 1 (count fields))
                           (prefix? (second parent) (second scope)))
                  (recur upstream (conj seen address))))

              :ref
              (let [child [(first scope) (conj (second scope) binding-id)]
                    producer (get-in graph [:scopes (second child)])
                    actual (:actual-type reference)
                    target (:fn-id expression)]
                (when (and (= :value (:mode reference))
                           (uuid? target) (= target (:fn-id producer))
                           (= actual (get-in producer [:signature :return]))
                           (types/list-type? (types/strip-null actual))
                           (not (types/type-any? #(or (types/type-var? %) (types/marker-type? %)) actual))
                           (types/subtype? actual declared)
                           (some #(= [address child :value target]
                                     (mapv % [:from :to :mode :target-fn-id])) (by-writer address)))
                  actual))

              nil)))))))


(defn- source-read-type
  ([graph source declared]
   (source-read-type graph (group-by :from (:dependencies graph)) source declared))
  ([graph by-writer [scope :as source] declared]
   (let [node (get-in graph [:scopes (second scope)])
         entry (get-in node [:bindings source])
         expression (:expression entry)
         actual (get-in entry [:reference :actual-type])]
     (if (and (= source (:address entry)) (uuid? (:binding-id entry))
              (= :value (:kind expression)) (contains? expression :value)
              (= :literal (get-in entry [:reference :mode]))
              (= :checked (get-in node [:proofs source :status]))
              actual (types/subtype? actual declared))
       actual
       (or (when (and (= :projection (:kind expression)) (projected-null? graph source)) :null)
           (bound-dictionary-read-type graph by-writer source declared entry)
           (bound-list-read-type graph by-writer source declared)
           declared)))))


(defn- outer-parameter-read
  "A subcall can validate its own view of a callback argument when demanded.
   Its successful local read cannot constrain the enclosing callable's binder."
  [graph by-scope {:keys [source from actual-type]}]
  (when (types/type-var? actual-type)
    (let [[[owner prefix :as scope] [slot :as fields]] source
          [[root path] target] from
          node (get-in graph [:scopes prefix])
          field (descriptor/find-node (:configured-contract node) fields)
          edge (get by-scope scope)
          call (get-in graph [:scopes (second (first (:from edge))) :bindings (:from edge)])
          parameter (:name field)
          schema (:expected-type call)]
      (when (and (uuid? owner) (= root owner (:fn-id graph))
                 (= [slot] fields) (= 1 (count target)) (seq prefix)
                 (< (count prefix) (count path)) (prefix? prefix path)
                 (= :graph-callable (:mode edge)) (= (peek prefix) (:binding-id edge) (:binding-id call))
                 (= (:fn-id node) (:target-fn-id edge) (get-in call [:expression :fn-id]))
                 (= :ref (get-in call [:expression :kind])) (types/fn-type? schema)
                 (= #{parameter} (set (keys (types/fn-args schema))))
                 (= slot (:id field)) (not (:fields field)) (= actual-type (:type field))
                 (nil? (get-in node [:bindings source])) (nil? (:default-source field))
                 (or (not (contains? field :default)) (nil? (:default field))))
        actual-type))))


(defn- required-record-lookup?
  "A root get always reads its collection. If that field requires a
   concrete record, an identity supplying it cannot omit the record.
   Do not propagate this across lazy calls or into the default branch."
  [{:keys [fn-id scopes]} [child _] domain]
  (when (and (types/record-type? domain) (= 1 (count (second child))))
    (let [root (scopes [])
          {:keys [base-fn-id root-entry argument-paths]} (:signature-source root)
          path (:coll argument-paths)
          entry (get-in root [:bindings [[fn-id []] path]])
          lookup (ids/fn-id "core.collections" :get)]
      (and (= lookup base-fn-id (:fn-id root-entry))
           (= ["core.collections" :get #{}] (mapv root-entry [:namespace :name :effects]))
           (= [(ids/slot-id lookup :coll)] path)
           (= :value (get-in entry [:reference :mode]))
           (uuid? (:binding-id entry))
           (= [fn-id [(:binding-id entry)]] child)
           (= :ref (get-in entry [:expression :kind]))
           (= (get-in entry [:expression :fn-id]) (:fn-id (scopes (second child))))
           (= domain (:expected-type entry) (get-in entry [:reference :actual-type]))
           (true? (:required (descriptor/find-node (:configured-contract root) path)))))))


(defn- optional-envelope-field?
  [ctx node {:keys [origin-fn-id binding-id address]} [[root source] path] field port label slot domain owners]
  (when (and (= label (:name field)) (= :fallback (:name port)))
    (let [selector-id (ids/fn-id "core.collections" :_callback-envelope-value)
          [[caller via] target] address
          selection (peek via)
          row (get-in ctx [:bindings selection])
          operand (fn [key] (get-in ctx [:bindings (migration/derived-id :callback-envelope-operand selection key)]))
          native (:signature-source node)]
      (and (= root caller) (seq via) (prefix? source (pop via))
           (contains? owners origin-fn-id)
           (= [slot] path (:target-path row)) (= domain (:type field)) (false? (:required field))
           (not (contains? field :default)) (= :any (:type port))
           (= selector-id (:fn-id node) (:base-fn-id native) (get-in native [:root-entry :fn-id]) (:ref-fn-id row))
           (= target [(ids/slot-id selector-id :fallback)] (get-in native [:argument-paths :fallback]))
           (= origin-fn-id (:fn-id row)) (= (:scope-path row) (subvec (pop via) (if (= label :default) (dec (count source)) (count source))))
           (= selection (migration/derived-id :callback-envelope-lookup origin-fn-id (:scope-path row) path))
           (= binding-id (migration/derived-id :callback-envelope-operand selection :fallback))
           (every? (fn [[key value]]
                     (let [literal (operand key)]
                       (= [origin-fn-id (conj (:scope-path row) selection) [(ids/slot-id selector-id key)] "value" true value]
                          (mapv #(get literal %) [:fn-id :scope-path :target-path :expression-kind :value-present :value]))))
                   [[:preferred slot] [:secondary label]])))))


(defn- optional-form-end?
  [ctx node entry source field port]
  (when (= :end (:name field))
    (optional-envelope-field? ctx node entry source field port :end (ids/slot-id (ids/fn-id "core.strings" :subs) :end)
                              :int #{(ids/fn-id "web.crud" :create-entity-handler) (ids/fn-id "web.crud" :update-entity-handler)})))


(defn- optional-delete-default?
  "The checked reference-count fragment and the inline body must see
   the same nil on omission of the optional branch lookup default."
  [ctx node {:keys [address origin-fn-id binding-id] :as entry} [[root via] path :as source] field port]
  (when (and (= :default (:name field)) (seq via) (false? (:required field))
             (not (contains? field :default)) (= :any (:type field) (:type port)))
    (let [handler (ids/fn-id "web.crud" :delete-entity-handler)
          slot (ids/slot-id (ids/fn-id "core.collections" :get) :default)
          total (ids/fn-id "web.crud" :_delete-fn-refs-total)
          [[caller dest] target] address
          native (:signature-source node)]
      (and (= handler origin-fn-id) (= path [slot]) (= root caller)
           (= (ids/fn-id "web.crud" :process-delete-entity) (get-in ctx [:bindings (peek via) :ref-fn-id]))
           (prefix? via dest)
           (or (optional-envelope-field? ctx node entry source field port :default slot :any #{handler})
               (and (= :branch-default (:name port))
                    (= total (:fn-id node) (:base-fn-id native) (get-in native [:root-entry :fn-id]))
                    (= {:arg [:map :any :any] :parsed :any :branch-default :any} (get-in native [:root-entry :args]))
                    (= target (get-in native [:argument-paths :branch-default]))
                    (= [handler (subvec dest (dec (count via))) target [(peek via)] path]
                       (mapv (get-in ctx [:bindings binding-id])
                             [:fn-id :scope-path :target-path :projection-scope-path :projection-path]))))))))


(defn prepare
  "Resolve every projection to an existing typed source address. Dependency
   cycles include paths that cross evaluated reference uses. No source value
   is read and no shared declaration is modified."
  ([graph optional-renames] (prepare graph optional-renames nil nil))
  ([graph optional-renames ctx implementations]
   (let [by-writer (group-by :from (:dependencies graph))
         projections (filter #(= :projection (get-in (val %) [:expression :kind])) (entries graph))
         routes (mapv (fn [[address {:keys [expression] :as entry}]]
                        (let [source [(:scope expression) (:path expression)]
                              source-contract (contract-at graph (first source))
                              target (descriptor/node-at (contract-at graph (first address)) (second address))
                              field (descriptor/node-at source-contract (second source))
                              node (get-in graph [:scopes (second (first address))])
                              alias? (or (optional-rename? optional-renames entry source field target)
                                         (links/optional-port-rename? ctx implementations node entry source field target)
                                         (optional-form-end? ctx node entry source field target)
                                         (optional-delete-default? ctx node entry source field target))
                              default (:default-source target)
                              sibling? (and (= (first address) (first default))
                                            (= [:union :null [:map :keyword :any]] (:type target))
                                            (= (first (second address))
                                               (get-in ctx [:fields (first (second default)) :source-slot-id]))
                                            (not= (first address) (first source))
                                            (prefix? (second (first source)) (second (first address))))
                              optional (get-in node [:signature ::signatures/optional-identity])
                              optional-identity? (and optional (= source (:source optional))
                                                      (not (required-record-lookup? graph address (:type optional)))
                                                      (= (second address) (get-in node [:signature-source :argument-paths :value]))
                                                      (= (:type optional) (:type (descriptor/node-at source-contract (second source)))))]
                          (cond-> {:from address :source source
                                   :actual-type (source-read-type graph by-writer source (descriptor/read-type-at source-contract (second source)))
                                   :required? (and (not alias?) (not optional-identity?) (not sibling?)
                                                   (or (empty? (second address)) (:required target)))}
                            sibling? (assoc :sibling-default default)
                            alias? (assoc :nil-when-absent? true))))
                      (sort-by (comp context/address-sort-key key) projections))
         routes (mapv (fn [{:keys [from source actual-type] :as route}]
                        (let [[edge & others] (get by-writer source)]
                          (if (seq others) route (merge route (identity-presence graph edge from actual-type))))) routes)
         by-source (group-by :source routes)
         by-scope (into {} (map (juxt :to identity)) (:dependencies graph))
         routes (mapv #(if (callback-only-source? graph by-source by-scope %)
                         (assoc % :callback-only? true) %) routes)
         input-routes (mapv (fn [{:keys [source] :as route}]
                              (assoc route :actual-type
                                     (source-read-type graph by-writer source (descriptor/read-type-at (contract-at graph (first source)) (second source)))))
                            (:input-routes graph))
         graph (assoc graph :input-routes input-routes)]
     (value-order (value-dependencies graph (concat routes input-routes)))
     (reduce (fn [result {:keys [from source actual-type presence-source nil-when-absent? callback-only?] :as route}]
               (let [at [:scopes (second (first from)) :bindings from]
                     binder (outer-parameter-read graph by-scope route)
                     reference (cond-> {:mode :projection :actual-type actual-type :source source}
                                 (:sibling-default route) (assoc :sibling-default (:sibling-default route))
                                 presence-source (assoc :presence-source presence-source)
                                 nil-when-absent? (assoc :nil-when-absent? true)
                                 callback-only? (assoc :callback-only? true))]
                 (update-in result at (fn [entry]
                                        (cond-> (assoc entry :reference reference)
                                          binder (assoc :outer-parameter-binder binder)
                                          (not binder) (dissoc :outer-parameter-binder))))))
             (assoc graph :projections routes) routes))))


(defn- required-sources
  [routes]
  (let [by-scope (group-by (comp first :from) (remove #(or (:callback-only? %) (:sibling-default %)) routes))]
    (loop [pending (mapv :source (filter :required? routes)) seen #{}]
      (if-let [[scope path :as address] (peek pending)]
        (if (contains? seen address)
          (recur (pop pending) seen)
          (let [next-sources (keep (fn [{[_ target-path] :from :keys [source]}]
                                     (when (or (prefix? path target-path) (prefix? target-path path))
                                       source)) (by-scope scope))]
            (recur (into (pop pending) next-sources) (conj seen address))))
        seen))))


(defn- concrete-default?
  [graph field]
  (or (contains? field :default)
      (when-let [[[_ path] _ :as source] (:default-source field)]
        (let [binding (get-in graph [:scopes path :bindings source])]
          (and (= :literal (get-in binding [:reference :mode]))
               (= :value (get-in binding [:expression :kind])))))))


(defn apply-demands
  "A required projected value requires its source, including optional record
   ancestors, unless the source has a concrete default. Existing source
   occupancy still wins. Chained routes propagate demand without marking an
   unrelated reference use required."
  [graph]
  (let [demands (group-by (comp second first) (required-sources (concat (:projections graph) (:input-routes graph))))
        hidden (group-by first (:hidden-input-addresses graph))
        scopes (into {}
                     (map (fn [[path node]]
                            (let [contract (reduce (fn [contract [_ field-path]]
                                                     (if (concrete-default? graph (descriptor/node-at contract field-path))
                                                       contract
                                                       (reduce (fn [contract length]
                                                                 (descriptor/update-node
                                                                   contract (subvec field-path 0 length)
                                                                   #(assoc % :required true)))
                                                               contract (range 1 (inc (count field-path))))))
                                                   (:configured-contract node) (get demands path))
                                  scope [(:fn-id graph) path]
                                  remaining (input/remaining-input contract (:bindings node) scope)
                                  visible? (fn [field-path]
                                             (not-any? (fn [[_ hidden-path]] (prefix? hidden-path field-path))
                                                       (hidden scope)))]
                              [path (assoc node :remaining-contract (:descriptor remaining)
                                           :required-addresses (into [] (comp (filter visible?) (map #(vector scope %))) (:missing remaining)))])))
                     (:scopes graph))]
    (assoc graph :scopes scopes
           :required-addresses (into [] (mapcat (comp :required-addresses val))
                                     (sort-by (comp (partial mapv str) key) scopes)))))
