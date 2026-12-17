(ns graphden.input.recursion-abi
  "Match the native fix callback and the original readers of its two inputs."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.lookup-abi :as lookup]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def fix-id (ids/fn-id "core.recursion" :fix))
(def parameters [:input :self])
(def self-type [:fn {:arg :any} :any :any :unknown])
(def parameter-types {:input :any :self self-type})
(def ^:private step-type [:fn parameter-types :any :any :unknown])
(def ^:private state-type [:union :null [:list :any] [:map :any :any]])
(def ^:private lookup-path [(ids/slot-id (ids/fn-id "core.collections" :get) :coll)])
(def ^:private lookup-key [(ids/slot-id (ids/fn-id "core.collections" :get) :key)])
(def ^:private assoc-id (ids/fn-id "core.collections" :assoc))
(def ^:private assoc-map-path [(ids/slot-id assoc-id :map)])
(def ^:private assoc-value-path [(ids/slot-id assoc-id :value)])
(def ^:private invoke-id (ids/fn-id "core.system" :invoke))
(def ^:private func-path [(ids/slot-id invoke-id :func)])
(def ^:private arg-path [(ids/slot-id invoke-id :arg)])
(def ^:private zipmap-id (ids/fn-id "core.collections" :zipmap))
(def ^:private zipmap-paths (set (for [field [:keys :vals]] [(ids/slot-id zipmap-id field)])))
(def ^:private query-id (ids/fn-id "storage.pg" :pg-query))


(def ^:private branch-state-readers
  (into {}
        (map (fn [[name field]] [(ids/fn-id "storage.branches" name) field]))
        [[:_branch-chain-cur-id #uuid "278fd297-807e-5cf7-a9a5-625da824f494"]
         [:_branch-chain-cur-chain #uuid "a82490bc-a089-5835-b2e4-cc16aa7de6b9"]
         [:_branch-chain-result #uuid "f7a5897a-63e5-5221-a697-45bb1a7201e2"]]))


(defn- archived-state-reader?
  [{:keys [fn-id configured-contract]} path bound type]
  (when-let [field (branch-state-readers fn-id)]
    (let [input (descriptor/find-node configured-contract path)]
      (and (= :any type (:type input)) (= [field] path) (= :input (:name input))
           (= (ids/binding-id fn-id (first lookup-path)) (:binding-id bound))
           (= fn-id (:origin-fn-id bound))))))


(defn step?
  "The native fix supplies the state and the unary re-entry function."
  [native [[_ scope] path] graph]
  (and (= [fix-id "core.recursion" :fix {:step step-type :input :any} :any #{}]
          ((juxt :fn-id :namespace :name :args :return :effects) native))
       (= path [(ids/slot-id fix-id :step)])
       (some? (some #{fix-id} (get-in graph [:scopes scope :declaration-order])))))


(defn- reads-parameter?
  [node scope field [source-scope source-path :as source]]
  (let [bound (get-in node [:bindings [scope field]])]
    (and (= {:kind :projection :scope source-scope :path source-path} (:expression bound))
         (= source (get-in bound [:reference :source])))))


(defn- stores-self?
  [node scope]
  (let [{:keys [root-entry argument-paths base-fn-id]} (:signature-source node)
        key-path [(ids/slot-id assoc-id :key)]
        key-binding (get-in node [:bindings [scope key-path]])]
    (and (= [assoc-id "core.collections" :assoc '{:map [:union :null [:map a :any]] :key :any :value :any} :any #{}]
            ((juxt :fn-id :namespace :name :args :return :effects) root-entry))
         (= assoc-id base-fn-id)
         (= {:map assoc-map-path :key key-path :value assoc-value-path} argument-paths)
         (= {:kind :value :value :recur} (:expression key-binding))
         (= :literal (get-in key-binding [:reference :mode])))))


(defn- direct-reader?
  "The alias must feed the original native lookup or invocation argument in
   that same checked scope."
  [graph [scope path :as address] parameter type]
  (let [node (get-in graph [:scopes (second scope)])
        {:keys [root-entry argument-paths base-fn-id]} (:signature-source node)
        module (case parameter :input "core.collections" :self "core.system")
        operation (case parameter :input :get :self :invoke)
        argument (case parameter :input :coll :self :func)
        id (ids/fn-id module operation)
        native-field [(ids/slot-id id argument)]
        bound (get-in node [:bindings [scope native-field]])]
    (and (= 1 (count path)) (uuid? (first path))
         (or (and (stores-self? node scope)
                  (case parameter
                    :input (and (= (variables/canonical-value-binders type)
                                   (variables/canonical-value-binders (get-in root-entry [:args :map])))
                                (reads-parameter? node scope assoc-map-path address))
                    :self (and (= self-type type) (reads-parameter? node scope assoc-value-path address))))
             (and (= [id module operation #{}] ((juxt :fn-id :namespace :name :effects) root-entry))
                  (= id base-fn-id) (= native-field (get argument-paths argument))
                  (reads-parameter? node scope native-field address)
                  (case parameter
                    :input (and (= native-field (:path (lookup/collection-argument root-entry 'a)))
                                (or (archived-state-reader? node path bound type)
                                    (and (= :any type)
                                         (keyword? (get-in node [:bindings [scope lookup-key] :expression :value]))
                                         (= :literal (get-in node [:bindings [scope lookup-key] :reference :mode])))
                                    (let [arms (set (types/union-members type))
                                          [dictionary & more] (filter types/map-type? arms)
                                          native-arms (set (remove types/map-type?
                                                                   (types/union-members (get-in root-entry [:args :coll]))))]
                                      (and dictionary (empty? more) (= :any (types/map-val dictionary))
                                           (= native-arms (disj arms dictionary))))))
                    :self (and (= '{:func [:fn {:arg a} b :any :unknown] :arg a} (:args root-entry))
                               (= 'b (:return root-entry))
                               (let [raw (variables/type-in-scope scope (get-in root-entry [:args :func]))]
                                 (or (= self-type type) (= raw type) (= (types/resolve (:substitution graph) raw) type))))))))))


(defn- numeric-state-reader?
  "Match an explicit step input projected into a numeric operand or compared
   with an integer literal. The consumer keeps its own runtime type check."
  [graph [[root via :as scope] path :as address] type]
  (let [node (get-in graph [:scopes via])
        source (:signature-source node)
        operation (get-in source [:root-entry :name])
        [usage & more] (filter #(= address (:source %)) (:projections graph))
        [consumer field] (:from usage)
        reader (get-in graph [:scopes (second consumer)])
        input (descriptor/find-node (:configured-contract node) path)]
    (and (= :input (:name input)) (= type (:type input))
         (= path [(ids/slot-id (:fn-id node) :input)])
         (not (contains? (:bindings node) address))
         usage (empty? more) (reads-parameter? reader consumer field address)
         (case operation
           :equal?
           (let [id (ids/fn-id "core.logic" :equal?)
                 other (get-in node [:bindings [scope [(ids/slot-id id :b)]]])]
             (and (domain/native-source? source id '{:a a :b a} :bool #{})
                  (= scope consumer) (= field [(ids/slot-id id :a)])
                  (or (= type :int) (= type (variables/type-in-scope scope 'a)))
                  (= :literal (get-in other [:reference :mode])) (integer? (get-in other [:expression :value]))))
           (:mul :sub)
           (let [id (ids/fn-id "core.arithmetic" operation)
                 nums (get-in node [:bindings [scope [(ids/slot-id id :nums)]]])
                 builder (:signature-source reader)]
             (and (= :any type) (domain/native-source? source id {:nums [:list :numeric]} :numeric #{})
                  (= :value (get-in nums [:reference :mode]))
                  (= [root (conj via (:binding-id nums))] consumer)
                  (= (:fn-id reader) (get-in nums [:expression :fn-id]))
                  (:generated-list builder) (= field (get-in builder [:argument-paths :item-0]))
                  (= :numeric (get-in builder [:root-entry :args :item-0]))))
           false))))


(defn reader?
  "A shared state field may feed multiple descendant lookups. Require the
   original field identity and a direct native state reader at every use."
  [graph [[_ via :as scope] path :as address] parameter type]
  (or (direct-reader? graph address parameter type)
      (and (= :input parameter) (numeric-state-reader? graph address type))
      (and (= :input parameter) (= :any type) (= 1 (count path))
           (let [node (get-in graph [:scopes via])
                 field (descriptor/find-node (:configured-contract node) path)
                 uses (filter #(= address (:source %)) (:projections graph))]
             (and (= :input (:name field)) (= :any (:type field))
                  (not (contains? (:bindings node) [scope path]))
                  (seq uses)
                  (every? (fn [{[[owner child :as target] field-path :as from] :from :keys [actual-type]}]
                            (and (= :any actual-type) (= owner (first scope)) (= path field-path)
                                 (< (count via) (count child)) (= via (subvec child 0 (count via)))
                                 (reads-parameter? (get-in graph [:scopes child]) target path address)
                                 (direct-reader? graph from parameter type)))
                          uses))))))


(defn- self-reader?
  [graph expressions closures address]
  (let [{:keys [op type]} (get expressions address)]
    (and (= :supplied op) (reader? graph address :self type)
         (some (fn [{:keys [recursive-parameters? call-sites]}]
                 (and recursive-parameters?
                      (some #(= [:self address] ((juxt :name :address) %)) call-sites)))
               (vals closures)))))


(defn- self-invocation?
  [graph expressions scopes closures scope]
  (let [{:keys [argument-paths base-fn-id]} (get scopes scope)
        input (get expressions [scope func-path])]
    (and (= invoke-id base-fn-id) (= func-path (:func argument-paths))
         (= :read (:op input)) (self-reader? graph expressions closures (:source input)))))


(defn lower-step-inputs
  "Use the checked runtime domain of the native step inputs for memoization.
   The continuation is a host value created by fix. Its state is keyed by
   the opaque cell identity even at archived readers declared as Any."
  [graph expressions closures]
  (reduce (fn [result {:keys [address name]}]
            (let [{:keys [op type]} (get expressions address)]
              (cond
                (and (= :self name) (self-reader? graph expressions closures address))
                (assoc-in result [address :type] :any)

                (and (= :input name) (= :supplied op) (reader? graph address name type)
                     (not (numeric-state-reader? graph address type)))
                (let [scope (first address)
                      node (get-in graph [:scopes (second scope)])
                      consumer [scope (if (stores-self? node scope) assoc-map-path lookup-path)]]
                  (-> result
                      (assoc-in [address :memo-type] state-type)
                      (assoc-in [consumer :memo-type] state-type)))

                :else result)))
          expressions
          (mapcat :call-sites (filter :recursive-parameters? (vals closures)))))


(defn read-type
  "The verified native fix creates the callable itself. Trust its unary
   contract at its original invocation read and preserve its gradual result."
  [graph expressions scopes closures address expected]
  (let [{:keys [op source scope type]} (get expressions address)]
    (cond
      (and (types/fn-type? expected) (#{:read :supplied} op) (= expected type))
      (let [reader (if (= :supplied op) address source)]
        (when (and (self-reader? graph expressions closures reader)
                   (or (= :supplied op)
                       (= [(first reader) func-path] address)
                       (and (= [(first reader) assoc-value-path] address)
                            (stores-self? (get-in graph [:scopes (second (first reader))]) (first reader)))))
          :any))

      (and (= :invoke op) (types/type-var? expected) (= type expected))
      (when (and (self-invocation? graph expressions scopes closures scope)
                 (= expected (get-in graph [:scopes (second scope) :signature :return])))
        :any)

      (and (= :invoke op) (types/record-type? expected) (= expected type) (= arg-path (second address)))
      (when (and (self-invocation? graph expressions scopes closures (first address))
                 (= expected (get-in graph [:scopes (second scope) :signature :return])))
        expected)

      (and (= :invoke op) (= [:list :uuid] expected type)
           (= (ids/fn-id "storage.branches" :current-branch-chain)
              (get-in graph [:scopes (second scope) :fn-id])))
      (let [step-address [scope [(ids/slot-id fix-id :step)]]]
        (when (and (get-in closures [step-address :recursive-parameters?])
                   (step? (get-in scopes [scope :root-entry]) step-address graph))
          expected))

      (and (= :invoke op) (types/list-type? expected) (= expected type) (zipmap-paths (second address)))
      (when (and (contains? (::state-constructors graph) (second (first address)))
                 (= zipmap-id (get-in scopes [(first address) :base-fn-id]))
                 (get-in scopes [scope :generated-list])
                 (not (types/type-any? types/type-var? expected))
                 (= expected (get-in graph [:scopes (second scope) :signature :return])))
        expected))))


(defn- in-callback?
  [[root prefix] [owner path]]
  (and (= root owner) (<= (count prefix) (count path)) (= prefix (subvec path 0 (count prefix)))))


(defn state-constructors
  "Locate zipmaps that supply initial or next state, or a query used by the
   verified recursive step. Their generated tails are unbound at invocation."
  [graph]
  (let [sites (for [[address {:keys [call-sites recursive-parameters?]}] (:closures graph)
                    :when recursive-parameters?
                    :let [native (get-in graph [:scopes (second (first address)) :signature-source :root-entry])
                          parent (first address)
                          callback (update parent 1 conj (get-in graph [:public-input :bindings address :binding-id]))]
                    :when (step? native address graph)]
                {:parent parent :callback callback :self (into #{} (keep #(when (= :self (:parameter %)) (first (:target %)))) call-sites)})]
    (into #{}
          (keep (fn [{[scope path] :from :keys [to mode]}]
                  (let [{:keys [base-fn-id root-entry]} (get-in graph [:scopes (second scope) :signature-source])
                        target (get-in graph [:scopes (second to) :signature-source :root-entry])]
                    (when (and (= :value mode)
                               (= [zipmap-id "core.collections" :zipmap '{:keys [:list k] :vals [:list v]} '[:map k v] #{}]
                                  ((juxt :fn-id :namespace :name :args :return :effects) target))
                               (some (fn [{:keys [parent callback self]}]
                                       (condp = base-fn-id
                                         fix-id (and (= parent scope) (= path [(ids/slot-id fix-id :input)]))
                                         invoke-id (and (self scope) (= arg-path path))
                                         query-id (and (= :pg-query (:name root-entry)) (in-callback? callback scope)
                                                       (= path [(ids/slot-id query-id :hsql)]))
                                         false))
                                     sites))
                      (second to)))))
          (:dependencies graph))))
