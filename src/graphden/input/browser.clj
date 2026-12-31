(ns graphden.input.browser
  "Offline format-2 export of a checked structured-input graph."
  (:require
    [clojure.string :as str]
    [graphden.executor.browser-plan :as browser]
    [graphden.executor.capabilities :as capabilities]
    [graphden.input.browser-default :as browser-default]
    [graphden.input.callback-input :as callback-input]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.field-default :as field-default]
    [graphden.input.ir :as ir]
    [graphden.input.mapped-sequence :as mapped-sequence]
    [graphden.types.core :as types]
    [graphden.types.core.shapes :as shapes]))


;; Field expressions are local instructions, with no installed function identity.
(def ^:private field-operation {:id "field-value" :op "const"})


(defn- scope-primitive!
  [{:keys [allow-fn? allow-list?]} {:keys [target-id base-fn-id root-entry generated-list]}]
  (when-not (or (and (true? (allow-fn? target-id)) (true? (allow-fn? base-fn-id)))
                ;; A compiler-owned list is a sequence expression under its
                ;; caller, never an independently invokable primitive.
                (and generated-list (:append-only? generated-list) (= target-id base-fn-id)
                     allow-list? (true? (allow-fn? (:owner-id generated-list)))
                     (true? (allow-list? target-id (:owner-id generated-list)))))
    (ir/reject! :browser-visibility-denied {}))
  (when (seq (:effects root-entry))
    (ir/reject! :unsupported-browser-primitive {:base-fn-id base-fn-id}))
  (if generated-list
    field-operation
    (let [op (capabilities/browser-op base-fn-id)]
      (when-not (and op (not= "server-call" op))
        (ir/reject! :unsupported-browser-primitive {:base-fn-id base-fn-id}))
      {:id (str base-fn-id) :op op})))


(defn- call-expr
  [id]
  {:kind "call" :fn id :renames []})


(defn- function-plan
  [id primitive owner args]
  {:id id :primitive (str primitive) :frame owner :aliases [] :env [] :args args})


(def ^:private browser-input-types #{:any :null :bool :text :int :numeric :keyword :jsonb :empty-map})


(defn- fixed-text-pattern
  "Compile anchored, fixed-width character alternatives to data. No user
   regex is executed in the browser or interpreted as JavaScript."
  [pattern]
  (when (and (string? pattern) (<= (count pattern) 1024))
    (when-let [[_ prefix body] (re-matches #"\^([A-Za-z0-9_#-]*)\(\?:([^()]+)\)\(\?!\[\\s\\S\]\)" pattern)]
      (let [choices (str/split body #"\|" -1)
            parse (fn [choice]
                    (when-let [[_ alphabet width] (re-matches #"\[([a-zA-Z0-9-]+)\]\{([1-9][0-9]?)\}" choice)]
                      (try
                        (let [match (re-pattern (str "[" alphabet "]"))]
                          [(parse-long width) (str/join (filter #(re-matches match (str %)) (map char (range 128))))])
                        (catch java.util.regex.PatternSyntaxException _ nil))))
            alternatives (mapv parse choices)]
        (when (every? some? alternatives)
          {:textPrefix prefix :textAlternatives alternatives})))))


(defn- supplied-type!
  [type]
  (cond
    (mapped-sequence/computed-list-type type) (supplied-type! (mapped-sequence/computed-list-type type))
    (instance? graphden.input.mapped_sequence.ElementCheck type) (supplied-type! [:list (:type type)])
    (= :hiccup-raw-string type) {:anyOf []}
    (and (types/refine-type? type) (= :int (types/refine-base type))
         (let [[op n :as rule] (types/refine-constraint type)]
           (and (= 2 (count rule)) (= :>= op) (int? n) (<= -9007199254740991 n 9007199254740991))))
    {:intMin (second (types/refine-constraint type))}
    (and (types/refine-type? type) (= :text (types/refine-base type))
         (= :matches (first (types/refine-constraint type))))
    (or (fixed-text-pattern (second (types/refine-constraint type)))
        (ir/reject! :unsupported-browser-input-type {}))
    (contains? browser-input-types type) (name type)
    (= [:refine [:map :any :any] [:= {}]] type) "empty-map"
    (and (types/union-type? type) (seq (types/union-members type)))
    ;; Sets and floating-point values have no browser wire representation.
    {:anyOf (into [] (comp (remove #(or (= :float %) (types/set-type? %))) (map supplied-type!))
                  (types/union-members type))}
    (and (types/record-type? type) (every? keyword? (keys type)))
    {:recordFields (mapv (fn [[field t]] [(namespace field) (name field) (supplied-type! t)])
                         (sort-by key type))}
    (types/list-type? type) {:listOf (supplied-type! (types/list-elem type))}
    (types/map-type? type) {:mapOf [(supplied-type! (types/map-key type))
                                    (supplied-type! (types/map-val type))]}
    :else (if-let [[_ members] (shapes/text-enum-constraint type)]
            {:textEnum (vec (sort (set members)))}
            (ir/reject! :unsupported-browser-input-type {}))))


(defn- wire-presence
  [{:keys [presence-program required-addresses]} address-ids]
  {:presence (mapv (fn [{:keys [address kind sources required-fields default-present? default-members]}]
                     (cond-> {:id (get address-ids address) :kind (if default-present? "always" (name kind))
                              :sources (mapv address-ids sources)}
                       (and (= :supplied-record kind) default-present?)
                       (assoc :fallback-members (mapv address-ids (concat sources default-members)))
                       (seq default-members) (assoc :default-members (vec (sort (map address-ids default-members))))
                       (seq required-fields) (assoc :required-fields (mapv address-ids required-fields))))
                   presence-program)
   :required (vec (sort (map address-ids required-addresses)))})


(defn- supplied-read-type
  [wire address type]
  (or (callback-input/read-type (::callback-input/primary-reads wire) address type) type))


(declare ^:private input-fields)


(defn- closure-expr
  [{:keys [scope parameters call-sites parameter-surface] entry-cell ::callback-input/entry-cell}
   {:keys [scope-ids layouts address-ids encode]}]
  (when (> (count parameters) 1)
    (ir/reject! :unsupported-browser-callback-arity {}))
  (let [{:keys [record-inputs] :as layout} (get layouts scope)
        slots (mapv (comp address-ids :address) call-sites)
        entry-id (get address-ids entry-cell)
        record-params (when parameter-surface
                        (mapv #(select-keys % [:fields :slot :whole])
                              (input-fields (get-in parameter-surface [:root :fields])
                                            address-ids record-inputs (:whole-record-inputs parameter-surface) encode)))]
    (when (and entry-cell (not (and entry-id (some #{entry-id} slots) (empty? record-params))))
      (ir/reject! :unsupported-browser-callback-entry {}))
    (merge (cond-> {:kind (if entry-cell "checked-entry-closure" "checked-closure") :fn (get scope-ids scope)
                    :slots (if (seq record-params) [] slots)}
             entry-cell (assoc :entryCell entry-id)
             (= 1 (count record-params)) (assoc :record (first record-params))
             (> (count record-params) 1) (assoc :records record-params))
           (wire-presence layout address-ids))))


(defn- browser-expression
  [{:keys [op value source scope fields type nil-when-absent? default-source] :as expression}
   address {:keys [address-ids scope-ids encode closures] :as wire}]
  (case op
    :literal {:kind "literal" :value (encode value)}
    :read (let [source-id (get address-ids source)
                source-call (call-expr source-id)]
            (cond
              default-source {:kind "projection-default" :present source-id :expr source-call
                              :fallback (call-expr (get address-ids default-source))}
              nil-when-absent? {:kind "optional-rename" :present source-id :expr source-call}
              :else source-call))
    :invoke (if (:resolver-call? expression)
              (ir/reject! :unsupported-browser-resolver {})
              (call-expr (get scope-ids scope)))
    :closure (closure-expr (get closures address) wire)
    :supplied (cond-> {:kind "supplied" :slot (get address-ids address) :type (supplied-type! (supplied-read-type wire address type))}
                (contains? expression :default)
                (assoc :kind "supplied-default" :fallback (encode (:default expression)))
                default-source
                (assoc :kind "supplied-reference-default" :source (get address-ids default-source)))
    :record (cond-> {:kind "record"
                     :fields (mapv (fn [[key child]]
                                     (let [field-id (get address-ids child)]
                                       (cond-> {:key (encode key) :present field-id :expr (call-expr field-id)}
                                         default-source
                                         (assoc :checks (mapv supplied-type! (distinct (cons (get type key) (get-in wire [:value-obligations child]))))
                                                :required (boolean (some #{child} (:required-fields expression)))))))
                                   fields)}
              default-source (assoc :fallbackRecord {:slot (get address-ids address) :source (get address-ids default-source)})
              (contains? (:whole-record-inputs wire) address) (assoc :wholeSlot (get address-ids address)))))


(defn- validate-expression
  [expression type]
  (if type
    {:kind "validate" :type (supplied-type! type) :expr expression}
    expression))


(defn- check-depth!
  [expressions scopes root]
  ;; Count the actual browser function chain, including the const wrappers.
  ;; The checked IR already proves acyclicity. Bound the traversal itself,
  ;; and account for previous visits reached at a shallower depth.
  (let [max-depths (volatile! {})]
    (letfn [(visit
              [kind key depth]
              (when (> depth browser/max-call-depth)
                (ir/reject! :browser-call-depth-limit {}))
              (when (> depth (get @max-depths [kind key] 0))
                (vswap! max-depths assoc [kind key] depth)
                (let [child-depth (inc depth)]
                  (case kind
                    :scope (doseq [path (vals (get-in scopes [key :argument-paths]))]
                             (visit :address [key path] child-depth))
                    :address (let [{:keys [op source scope fields default-source]} (get expressions key)]
                               (case op
                                 :read (visit :address source child-depth)
                                 :supplied (when default-source (visit :address default-source child-depth))
                                 (:invoke :closure) (visit :scope scope child-depth)
                                 :record (do (when default-source (visit :address default-source child-depth))
                                             (doseq [[_ child] fields] (visit :address child child-depth)))
                                 nil))))))]
      (visit :scope root 1))))


(defn- plan-ids
  [prefix identifiers]
  (into {} (map-indexed (fn [index key] [key (str prefix index)]))
        (sort-by pr-str identifiers)))


(defn- scope-arguments
  [scope paths address-ids]
  (mapv (fn [[arg path]]
          (let [id (get address-ids [scope path])]
            {:name (subs (str arg) 1) :present id :expr (call-expr id)}))
        (sort-by key paths)))


(defn- scope-plan
  [{:keys [address-ids scope-ids expressions]} owners [scope {:keys [base-fn-id argument-paths generated-list]}]]
  (let [id (get scope-ids scope)
        owner (get owners scope)]
    (if generated-list
      (let [{:keys [append-only? operands]} generated-list
            tail (expressions [scope (:tail argument-paths)])]
        (when-not (and append-only? (= :literal (:op tail)) (= [] (:value tail)))
          (ir/reject! :unsupported-browser-list {}))
        (function-plan id (:id field-operation) owner
                       [{:name "value" :expr {:kind "seq" :items (mapv #(call-expr (address-ids [scope (argument-paths %)])) operands)}}]))
      (function-plan id base-fn-id owner (scope-arguments scope argument-paths address-ids)))))


(defn- input-fields
  [nodes address-ids record-inputs whole-record-inputs encode]
  (mapv (fn [{:keys [name address fields] :as node}]
          (let [field {:name (subs (str name) 1) :key (encode name)}]
            (if (contains? node :fields)
              (cond-> (assoc field :fields (input-fields fields address-ids record-inputs whole-record-inputs encode))
                (contains? record-inputs address) (assoc :slot (get address-ids address))
                (contains? whole-record-inputs address) (assoc :whole (if (= :any (get whole-record-inputs address)) "any" true)))
              (assoc field :slot (get address-ids address)))))
        nodes))


(defn- input-plan
  [{:keys [parameters record-inputs] :as layout} surface address-ids whole-record-inputs encode]
  (let [fields (input-fields (get-in surface [:root :fields]) address-ids record-inputs whole-record-inputs encode)
        slots (into [] (keep :slot) (tree-seq #(contains? % :fields) :fields {:fields fields}))
        expected (into #{} (map address-ids) (into parameters record-inputs))]
    (when-not (and (= (set slots) expected) (= (count slots) (count expected)))
      (ir/reject! :browser-input-route-mismatch {}))
    {:structured (assoc (wire-presence layout address-ids) :fields fields)}))


(defn- frame-owners
  [layouts scope-ids]
  (into {} (mapcat (fn [[scope {:keys [scopes presence-program]}]]
                     (let [id (get scope-ids scope)]
                       (for [owner (concat scopes (map :address presence-program))] [owner id]))))
        layouts))


(defn- expression-plan
  [{:keys [address-ids value-obligations container-obligations] :as wire} owners [address expression]]
  (let [checks (get value-obligations address)
        checks (if (= :supplied (:op expression)) (remove #{(supplied-read-type wire address (:type expression))} checks) checks)
        emitted (reduce validate-expression (browser-expression expression address wire) checks)
        emitted (if-let [{:keys [required key-type]} (get container-obligations address)]
                  {:kind "validate" :type {:recordKeys (mapv (juxt namespace name) required) :keyType (name key-type)} :expr emitted}
                  emitted)]
    (function-plan (get address-ids address) (:id field-operation) (get owners address)
                   [{:name "value" :expr emitted}])))


(defn- check-defaults!
  [analysis {:keys [expressions root-scope frame-layouts parameters]} options]
  (let [occurrence? (browser-default/occurrence-checker options (disj browser-input-types :any))]
    (doseq [[[scope path :as address] expression] expressions
            :when (contains? expression :default)]
      (let [node-scope (get-in analysis [:scopes (second scope)])
            node (descriptor/node-at (:configured-contract node-scope) path)
            fallback (:default expression)]
        (when-not (and (= :supplied (:op expression)) (contains? parameters address)
                       (or (nil? fallback) (integer? fallback) (uuid? (:type-id node)))
                       (field-default/supported? (:required node) (:type node) fallback)
                       (or (= 1 (count path))
                           (and (= 2 (count path)) (= root-scope scope)
                                ;; Named input routing supplies the record slot on every explicit
                                ;; member write. The fallback alone cannot activate this record.
                                (contains? (get-in frame-layouts [root-scope :record-inputs]) [scope [(first path)]])
                                (occurrence? node-scope path fallback))))
          (ir/reject! :browser-field-default-unsupported {}))))))


(defn- export*
  [analysis {:keys [allow-fn?] :as options} closed?]
  (when-not (fn? allow-fn?)
    (ir/reject! :browser-visibility-policy-required {}))
  (let [{:keys [root-scope expressions scopes parameters frame-layouts] :as plan}
        (ir/lower-checked analysis options)]
    (check-defaults! analysis plan options)
    (when (and closed?
               (or (seq parameters)
                   (let [{:keys [record-inputs required-addresses]} (get frame-layouts root-scope)]
                     (some record-inputs required-addresses))))
      (ir/reject! :browser-input-validation-required {}))
    (when (> (+ (count expressions) (count scopes)) browser/max-functions)
      (ir/reject! :browser-function-limit {}))
    (check-depth! expressions scopes root-scope)
    (let [primitives (into #{field-operation}
                           (map #(scope-primitive! options %)) (vals scopes))
          encode (browser/literal-encoder)
          root-id (::entry options)
          prefix (when root-id (str root-id "/"))
          scope-ids (cond-> (plan-ids (str prefix "scope-") (keys scopes))
                      root-id (assoc root-scope (str root-id)))
          address-ids (plan-ids (str prefix "field-") (keys expressions))
          entry (get scope-ids root-scope)
          inputs (input-plan (get frame-layouts root-scope) (:public-input analysis) address-ids (:whole-record-inputs plan) encode)
          owners (frame-owners frame-layouts scope-ids)
          wire (assoc plan :address-ids address-ids :scope-ids scope-ids :encode encode :layouts frame-layouts)
          scope-plans (map (partial scope-plan wire owners) scopes)
          expression-plans (map (partial expression-plan wire owners) expressions)]
      {:format 2 :primitiveAbi capabilities/browser-primitive-abi
       :entries {"root" entry}
       :inputs {entry inputs}
       :primitives (vec (sort-by :id primitives))
       :functions (vec (sort-by :id (concat scope-plans expression-plans)))})))


(defn export-closed
  "Emit format 2 for a closed checked graph. The caller authorizes every
   source in the frozen closure before supplying implementations and the
   :allow-fn? visibility policy. No storage reads or route activation."
  [analysis options]
  (export* analysis options true))


(defn export-named
  "Emit format 2 with the graph's named residual routes and primitive leaf
   checks. The source authorization contract is the same as export-closed."
  [analysis options]
  (export* analysis options false))


(defn export-entries
  "Compile each distinct checked entry once. Its UUID names the root and
   namespaces private cells, so no frame can capture another entry's input."
  [entries prepare]
  (let [plans (mapv (fn [id]
                      (let [[analysis options] (prepare id)]
                        (when-not (and (uuid? id) (= id (:fn-id analysis)))
                          (ir/reject! :browser-entry-mismatch {}))
                        (export-named analysis (assoc options ::entry id))))
                    (sort (distinct (vals entries))))
        functions (into [] (mapcat :functions) plans)]
    (when (> (count functions) browser/max-functions)
      (ir/reject! :browser-function-limit {}))
    {:format 2 :primitiveAbi capabilities/browser-primitive-abi
     :entries (update-vals entries str)
     :inputs (into {} (mapcat :inputs) plans)
     :primitives (vec (sort-by :id (into #{} (mapcat :primitives) plans)))
     :functions functions}))
