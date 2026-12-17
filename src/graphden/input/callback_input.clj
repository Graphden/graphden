(ns graphden.input.callback-input
  "Delegate list element checks to exhaustive native HOF callback input cells."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.input.list-read-domain :as domain]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(def unary-list-abis
  {:map [:func '{:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]} '[:list b]]
   :filter [:pred '{:pred [:fn {:item a} :bool #{} :unknown] :coll [:union :null [:list a]]} '[:list a]]})


(defn- validatable?
  [type]
  (try (= type (validator/checked-type type))
       (catch clojure.lang.ExceptionInfo e
         (when-not (= :types/unsupported-validator (:type (ex-data e))) (throw e))
         false)))


(defn- guarded-node?
  [expressions node type]
  (let [expression (get expressions (:address node))]
    (and (= type (:type node) (:type expression))
         (if (types/record-type? type)
           (and (= :record (:op expression))
                (= (set (keys type)) (set (map :name (:fields node))))
                (= (:fields expression) (mapv (juxt :name :address) (:fields node)))
                (= (set (map second (:fields expression))) (set (:required-fields expression)))
                (every? #(guarded-node? expressions % (get type (:name %))) (:fields node)))
           (and (= :supplied (:op expression)) (not (:optional-native-read? expression))
                (validatable? type))))))


(defn- inside-callback?
  [[root prefix] [[owner path]]]
  (and (= root owner) (<= (count prefix) (count path)) (= prefix (subvec path 0 (count prefix)))))


(defn- guarded-external-inputs?
  "IR has routed these ordinary inputs to the enclosing frame. Keep their
   own checked cells, independently of the callback's element cells."
  [analysis expressions addresses]
  (every? (fn [address]
            (let [[scope path] address
                  field (descriptor/find-node (get-in analysis [:scopes (second scope) :configured-contract]) path)
                  {:keys [op type fields required-fields optional-native-read?]} (get expressions address)]
              (and field (= type (:type field))
                   (case op
                     :supplied (and (not optional-native-read?) (validatable? type))
                     :record (and (types/record-type? type)
                                  (= (set (keys type)) (set (map first fields)))
                                  (= (set (map second fields)) (set required-fields))
                                  (every? (fn [[name child]]
                                            (and (contains? addresses child)
                                                 (= (get type name) (get-in expressions [child :type])))) fields))
                     false)))) addresses))


(defn- guarded-callback?
  ([analysis expressions closures address element]
   (guarded-callback? analysis expressions closures address element false))
  ([analysis expressions closures address element ordinary-inputs?]
   (let [{:keys [parameters parameter-surface call-sites external-addresses capture-sources type scope]} (get closures address)
         parameter (first parameters)
         nodes (get-in parameter-surface [:root :fields])
         leaves (mapcat #(remove :fields (tree-seq :fields :fields %)) nodes)
         expression (get expressions address)]
     (and (= 1 (count parameters))
          (= 1 (count (types/fn-args type)))
          (= [element] (vec (vals (types/fn-args type))))
          (= :closure (:op expression)) (= scope (:scope expression))
          (= (:target-id expression) (get-in analysis [:scopes (second scope) :fn-id]))
          (or (empty? external-addresses)
              (and ordinary-inputs?
                   (every? #(inside-callback? scope %) external-addresses)
                   (not-any? (set (map :address call-sites)) external-addresses)
                   (guarded-external-inputs? analysis expressions (set external-addresses))))
          (empty? capture-sources)
          (seq call-sites) (every? #(inside-callback? scope (:address %)) call-sites)
          (if parameter-surface
            (and (seq nodes)
                 (every? #(and (= parameter (:name %)) (guarded-node? expressions % element)) nodes)
                 (= (frequencies (map :address leaves)) (frequencies (map :address call-sites))))
            (and (not (types/record-type? element)) (validatable? element)
                 (every? #(= parameter (:name %)) call-sites)
                 (every? (fn [{:keys [address]}]
                           (let [cell (get expressions address)]
                             (and (= :supplied (:op cell))
                                  (or (= element (:type cell))
                                      (and (= element [:list :any]) (= :sequence (:type cell))))
                                  (not (:optional-native-read? cell))))) call-sites)))))))


(defn- consumer
  [analysis expressions scopes closures [scope path] record]
  (some (fn [[name [field args returned]]]
          (let [id (ids/fn-id "core.hof" name)
                paths (get-in scopes [scope :argument-paths])
                callback [scope (get paths field)]]
            (when (and (= path (:coll paths))
                       (domain/native? analysis scopes scope id args returned #{})
                       (= :closure (get-in expressions [callback :op]))
                       (guarded-callback? analysis expressions closures callback record (= :map name)))
              name))) unary-list-abis))


(defn- indexes
  [expressions scopes closures]
  {:reads (reduce-kv (fn [m address {:keys [source default-source]}]
                       (cond-> m source (update source (fnil conj #{}) address)
                               default-source (update default-source (fnil conj #{}) address))) {} expressions)
   :parents (reduce-kv (fn [m address {:keys [op fields]}]
                         (if (= :record op)
                           (reduce #(update %1 (second %2) (fnil conj #{}) address) m fields) m)) {} expressions)
   :arguments (into #{} (mapcat (fn [[scope {:keys [argument-paths]}]]
                                  (for [item (vals argument-paths)] [scope item]))) scopes)
   :captures (into #{} (mapcat (fn [[_ {:keys [external-addresses capture-sources]}]]
                                 (concat external-addresses (keys capture-sources) (vals capture-sources)))) closures)
   :returns (reduce-kv (fn [m address {:keys [op scope]}]
                         (if (= :invoke op) (update m scope (fnil conj #{}) address) m)) {} expressions)})


(defn- container-escape?
  [index address]
  (loop [todo (seq (get-in index [:parents address])) seen #{}]
    (when-let [at (first todo)]
      (if (seen at)
        (recur (next todo) seen)
        (or (contains? (:arguments index) at) (contains? (:captures index) at)
            (seq (get-in index [:reads at]))
            (recur (concat (next todo) (get-in index [:parents at])) (conj seen at)))))))


(def ^:private coalesce-id (ids/fn-id "core.logic" :coalesce))


(defn- exclusive?
  [index address readers]
  (and (= readers (get-in index [:reads address] #{}))
       (not (contains? (:captures index) address))
       (not (container-escape? index address))))


(defn list-parameter-entry
  "Find the supplied parameter cell that validates the incoming list element.
   The callback stays confined to this physical native input."
  [expressions scopes closures address collection element]
  (let [{:keys [parameters call-sites record-addresses]} (get closures address)
        index (indexes expressions scopes closures)]
    (when (and (= 1 (count parameters)) (seq call-sites) (empty? record-addresses)
               (exclusive? index address #{}) (exclusive? index collection #{})
               (every? (fn [site]
                         (let [cell (expressions (:address site))]
                           (and (= (first parameters) (:name site)) (= :supplied (:op cell))
                                (or (= element (:type cell)) (and (= :uuid element) (= :any (:type cell))))
                                (not (:optional-native-read? cell)))))
                       call-sites))
      (some (fn [{:keys [address]}] (when (= element (:type (expressions address))) address))
            call-sites))))


(defn- filter-entry-cell
  [analysis expressions scopes closures index address element producer-type]
  (let [[scope] address
        callback [scope (get-in scopes [scope :argument-paths :pred])]
        {:keys [call-sites parameters type]} (get closures callback)
        cell (:address (first call-sites))]
    ;; A flat map with unconstrained values validates only its keys. Force
    ;; the original supplied cell for the parameter, never a record view.
    (when (and (exclusive? index address #{}) (exclusive? index callback #{})
               (= :filter (consumer analysis expressions scopes closures address element))
               (= [:list element] (types/strip-null (get-in expressions [address :type]))
                  (types/strip-null (get-in analysis [:scopes (second scope) :bindings address :expected-type])))
               (= producer-type (get-in analysis [:scopes (second scope) :bindings address :reference :actual-type]))
               (= :bool (types/fn-ret type)) (= #{} (types/fn-effects type))
               (= (first parameters) (:name (first call-sites)))
               (= {:op :supplied :type element} (select-keys (expressions cell) [:op :type]))
               (not (:optional-native-read? (expressions cell))))
      [callback cell])))


(defn- nullable-primary-reads
  [expressions index primary origin type]
  (loop [address origin readers (if (= primary origin) #{} #{primary}) approved {}]
    (let [{:keys [op source] :as expression} (get expressions address)]
      (if (and (= type (:type expression)) (not (contains? approved address))
               (or (= address primary) (not (contains? (:arguments index) address)))
               (exclusive? index address readers))
        (let [approved (assoc approved address type)]
          (if (= :read op) (recur source #{address} approved) approved))
        approved))))


(defn- primary-origin
  [analysis expressions index node primary]
  (let [{:keys [op source type]} (expressions primary)
        input (get-in node [:bindings primary])
        origin-type (:type (get expressions source))]
    (when (= type (:expected-type input))
      ;; Normal and cold native inputs can expose the same checked alias at
      ;; its exact domain or at Any. Both must reach it by the same sole read.
      (cond
        (and (or (= :any type) (and (= :any (get-in node [:signature :return])) (= type origin-type)))
             (= :read op) (= (first primary) (first source))
             (exclusive? index primary #{})
             (= {:kind :projection :scope (first source) :path (second source)} (:expression input))
             (= :projection (get-in input [:reference :mode]))
             (= source (get-in input [:reference :source]))
             (= origin-type (get-in input [:reference :actual-type]) (get-in node [:bindings source :expected-type]))
             (some #(and (= source (:address %)) (= origin-type (:expected-type %))
                         (= :field-read (:trigger %))) (:obligations analysis)))
        source

        (not= :any type) primary))))


(defn filter-primary-checks
  "A coalesce with a literal empty fallback can deliver a nullable list to
   filters whose callbacks validate the original flat item at entry. Every
   consumer must be such a filter, including uses through the primary's cells."
  [analysis expressions scopes closures]
  (let [index (delay (indexes expressions scopes closures))]
    (reduce-kv
      (fn [result scope {:keys [base-fn-id argument-paths]}]
        (if (= coalesce-id base-fn-id)
          (let [primary [scope (:value argument-paths)]
                fallback [scope (:default argument-paths)]
                node (get-in analysis [:scopes (second scope)])
                origin (primary-origin analysis expressions @index node primary)
                type (get-in expressions [origin :type])
                list-type (types/strip-null type)
                element (when (types/list-type? list-type) (types/list-elem list-type))
                producer-type (get-in node [:signature :return])
                sinks (get-in @index [:returns scope])]
            (if (and element (= [:union :null list-type] type)
                     (types/map-type? element) (= :any (types/map-val element))
                     (contains? #{:keyword :text} (types/map-key element))
                     (not= scope (:root-scope analysis)) (seq sinks)
                     (or (= list-type producer-type) (and (not= primary origin) (= :any producer-type)))
                     (= {:op :literal :value []} (select-keys (expressions fallback) [:op :value]))
                     (= {:kind :value :value []} (get-in node [:bindings fallback :expression]))
                     (domain/native? analysis scopes scope coalesce-id '{:value [:union :null a] :default b} '[:union a b] #{})
                     (every? #(= scope (domain/value-scope analysis expressions %)) sinks))
              (let [entries (mapv #(filter-entry-cell analysis expressions scopes closures @index % element producer-type) sinks)
                    start (if (= type (get-in expressions [primary :type])) primary origin)
                    reads (nullable-primary-reads expressions @index primary start type)]
                (if (and (every? some? entries) (contains? reads origin))
                  (-> result (update :entries into entries) (update :reads merge reads)
                      (update :reads into (for [item sinks] [item (get-in expressions [item :type])])))
                  result))
              result))
          result))
      {:entries {} :reads {}} scopes)))


(defn domains
  "Only paths exhausted by guarded native map callbacks can delegate checks.
   Filter outputs must reach another proved consumer; escaping filters reject.
   Expressions and their declared types remain unchanged."
  [analysis expressions scopes closures]
  (let [index (indexes expressions scopes closures)
        candidates (into {} (keep (fn [[address {:keys [type]}]]
                                    (when (and (types/list-type? (types/strip-null type)) (validatable? (types/list-elem (types/strip-null type))))
                                      [address type]))) expressions)
        uses (into {}
                   (for [[address type] candidates
                         :let [[scope] address
                               native? (contains? (:arguments index) address)
                               kind (when native? (consumer analysis expressions scopes closures address (types/list-elem (types/strip-null type))))
                               returns (when (= :filter kind) (get-in index [:returns scope]))
                               readers (get-in index [:reads address] #{})]]
                     [address {:terminal? (= :map kind)
                               :targets (into readers returns)
                               :safe? (and (not (contains? (:captures index) address))
                                           (not (container-escape? index address))
                                           (or (not native?) kind)
                                           (every? (fn [target]
                                                     (let [{:keys [op source default-source]} (expressions target)]
                                                       (or (and (= :read op) (= source address))
                                                           (and (= :supplied op) (= default-source address))))) readers)
                                           (or (not= :filter kind) (and (seq returns) (not= scope (:root-scope analysis)))))}]))
        approved (loop [approved #{}]
                   (let [expanded (into approved
                                        (keep (fn [[address {:keys [terminal? targets safe?]}]]
                                                (when (and safe? (or terminal? (seq targets))
                                                           (every? #(and (approved %) (= (candidates address) (candidates %))) targets))
                                                  address))) uses)]
                     (if (= expanded approved) approved (recur expanded))))]
    (select-keys candidates approved)))


(defn read-type
  [approved address expected]
  (when (and (contains? approved address) (= expected (get approved address)))
    (if (types/union-type? expected) [:union :null [:list :any]] [:list :any])))


(defrecord EveryBoundary
  [declared contract runtime])


(def ^:private every-id (ids/fn-id "core.hof" :every?))


(def ^:private every-args
  '{:pred [:union [:fn {:item a} :any #{} :unknown] [:set :any]]
    :coll [:union :null [:list a] [:set a]]})


(defn every-graph-predicate?
  [graph [scope path]]
  (let [source (get-in graph [:scopes (second scope) :signature-source])]
    (and (= path [(ids/slot-id every-id :pred)])
         (domain/native-source? source every-id every-args :bool #{}))))


(def ^:private effects-filter (ids/fn-id "web.crud" :_anon-dedc8cf580e5e1fc))
(def ^:private allowed-effects (ids/slot-id effects-filter :allowed-effects))


(defn effect-set-domain
  "The picker supplies the data arm of every?'s predicate union. Never admit
   a supplied callable through this field or change another predicate's ABI."
  [analysis scopes [scope path :as address] expected]
  (when (= [allowed-effects] path)
    (let [node (get-in analysis [:scopes (second scope)])
          native [scope [(ids/slot-id every-id :pred)]]
          reader (get-in node [:bindings native])]
      (when (and (= effects-filter (:fn-id node) (get-in scopes [scope :target-id]))
                 (domain/native? analysis scopes scope every-id every-args :bool #{})
                 (= address (get-in reader [:reference :source]))
                 (= expected (:expected-type reader))
                 (types/union-type? expected) (some #{[:set :any]} (types/union-members expected)))
        [:set [:union :keyword :null]]))))


(defn- collection-element
  [type]
  (cond
    (types/list-type? type) (types/list-elem type)
    (types/set-type? type) (second type)
    (types/union-type? type)
    (let [arms (disj (set (types/union-members type)) :null)
          list-arm (some #(when (types/list-type? %) %) arms)
          set-arm (some #(when (types/set-type? %) %) arms)]
      (when (and (= 2 (count arms)) list-arm set-arm (= (types/list-elem list-arm) (second set-arm)))
        (types/list-elem list-arm)))))


(defn- collection-shape
  [declared contract]
  (let [domain (if (= :any declared) contract declared)
        shape (let [items (types/strip-null domain)]
                (cond (types/list-type? items) [:list :any]
                      (types/set-type? items) [:set :any]
                      :else [:union [:list :any] [:set :any]]))]
    (if (and (types/union-type? domain) (some #{:null} (types/union-members domain)))
      (types/make-union [:null shape]) shape)))


(defn with-every-boundaries
  "The exact every? ABI returns only bool. Its checked callback input cells
   retain element checks at demand; the collection keeps its original class,
   declaration and memo type. No collection traversal is added."
  [analysis expressions scopes closures]
  (reduce-kv
    (fn [result scope {:keys [argument-paths] :as native}]
      (let [address [scope (:coll argument-paths)]
            declared (get-in expressions [address :type])
            contract (or (get-in analysis [:scopes (second scope) :bindings address :expected-type]) declared)
            element (collection-element contract)
            callback [scope (:pred argument-paths)]
            closure (get closures callback)
            ;; A compiled graph takes the Fn arm of the native Fn-or-set
            ;; predicate contract; data sets are not graph closures.
            callable (or (types/set-predicate-signature (:type closure)) (:type closure))
            checked-closures (assoc-in closures [callback :type] callable)]
        (if (and element (= #{} (types/fn-effects callable))
                 (or (= :any declared) (= element (collection-element declared)))
                 (domain/native? analysis scopes scope every-id every-args :bool #{})
                 (guarded-callback? analysis expressions checked-closures callback element true))
          (assoc result scope (assoc native ::every-boundary
                                     (->EveryBoundary declared contract (collection-shape declared contract))))
          result))) scopes scopes))


(defn every-read-type
  [scopes [scope path] type]
  (let [native (get scopes scope)
        receipt (::every-boundary native)]
    (when (and (some? type) (instance? EveryBoundary receipt) (= path (get-in native [:argument-paths :coll]))
               (some #{type} [(:declared receipt) (:contract receipt)]))
      (:runtime receipt))))
