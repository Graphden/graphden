(ns graphden.input.callback-input
  "Delegate list element checks to exhaustive native HOF callback input cells."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(def ^:private signatures
  {:map ['{:func [:fn {:item a} b :any :unknown] :coll [:list a]} '[:list b]]
   :filter ['{:pred [:fn {:item a} :bool #{} :unknown] :coll [:list a]} '[:list a]]})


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


(defn- guarded-callback?
  [analysis expressions closures address element]
  (let [{:keys [parameters parameter-surface call-sites external-addresses capture-sources type scope]} (get closures address)
        parameter (first parameters)
        nodes (get-in parameter-surface [:root :fields])
        node (first nodes)
        leaves (when node (remove :fields (tree-seq :fields :fields node)))
        expression (get expressions address)]
    (and (= 1 (count parameters))
         (= 1 (count (types/fn-args type)))
         (= [element] (vec (vals (types/fn-args type))))
         (= :closure (:op expression)) (= scope (:scope expression))
         (= (:target-id expression) (get-in analysis [:scopes (second scope) :fn-id]))
         (empty? external-addresses) (empty? capture-sources)
         (seq call-sites) (every? #(inside-callback? scope (:address %)) call-sites)
         (if parameter-surface
           (and (= 1 (count nodes)) (= parameter (:name node))
                (guarded-node? expressions node element)
                (= (frequencies (map :address leaves)) (frequencies (map :address call-sites))))
           (and (not (types/record-type? element)) (validatable? element)
                (every? #(= parameter (:name %)) call-sites)
                (every? (fn [{:keys [address]}]
                          (let [cell (get expressions address)]
                            (and (= :supplied (:op cell)) (= element (:type cell))
                                 (not (:optional-native-read? cell))))) call-sites))))))


(defn- consumer
  [analysis expressions scopes closures [scope path] record]
  (some (fn [[name [args returned]]]
          (let [id (ids/fn-id "core.hof" name)
                paths (get-in scopes [scope :argument-paths])
                callback [scope (get paths (if (= :map name) :func :pred))]]
            (when (and (= path (:coll paths))
                       (domain/native? analysis scopes scope id args returned #{})
                       (= :closure (get-in expressions [callback :op]))
                       (guarded-callback? analysis expressions closures callback record))
              name))) signatures))


(defn- indexes
  [expressions scopes closures]
  {:reads (reduce-kv (fn [m address {:keys [source default-source]}]
                       (cond-> m source (update source (fnil conj #{}) address)
                               default-source (update default-source (fnil conj #{}) address))) {} expressions)
   :parents (reduce-kv (fn [m address {:keys [op fields]}]
                         (if (= :record op)
                           (reduce #(update %1 (second %2) (fnil conj #{}) address) m fields) m)) {} expressions)
   :arguments (into #{} (mapcat (fn [[scope {:keys [argument-paths]}]]
                                  (map #(vector scope %) (vals argument-paths)))) scopes)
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


(defn domains
  "Only paths exhausted by guarded native map callbacks can delegate checks.
   Filter outputs must reach another proved consumer; escaping filters reject.
   Expressions and their declared types remain unchanged."
  [analysis expressions scopes closures]
  (let [index (indexes expressions scopes closures)
        candidates (into {} (keep (fn [[address {:keys [type]}]]
                                    (when (and (types/list-type? type) (validatable? (types/list-elem type)))
                                      [address type]))) expressions)
        uses (into {}
                   (for [[address type] candidates
                         :let [[scope] address
                               native? (contains? (:arguments index) address)
                               kind (when native? (consumer analysis expressions scopes closures address (types/list-elem type)))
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
                                           (or (not (= :filter kind)) (and (seq returns) (not= scope (:root-scope analysis)))))}]))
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
    [:list :any]))


(defrecord EveryBoundary
  [declared contract runtime])


(def ^:private every-id (ids/fn-id "core.hof" :every?))


(def ^:private every-args
  '{:pred [:union [:fn {:item a} :any #{} :unknown] [:set :any]]
    :coll [:union [:list a] [:set a]]})


(defn- collection-element
  [type]
  (cond
    (types/list-type? type) (types/list-elem type)
    (types/set-type? type) (second type)
    (types/union-type? type)
    (let [arms (types/union-members type)
          list-arm (some #(when (types/list-type? %) %) arms)
          set-arm (some #(when (types/set-type? %) %) arms)]
      (when (and (= 2 (count arms)) list-arm set-arm (= (types/list-elem list-arm) (second set-arm)))
        (types/list-elem list-arm)))))


(defn- collection-shape
  [type]
  (cond (types/list-type? type) [:list :any]
        (types/set-type? type) [:set :any]
        :else [:union [:list :any] [:set :any]]))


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
                 (guarded-callback? analysis expressions checked-closures callback element))
          (assoc result scope (assoc native ::every-boundary
                                     (->EveryBoundary declared contract (collection-shape declared))))
          result))) scopes scopes))


(defn every-read-type
  [scopes [scope path] type]
  (let [native (get scopes scope)
        receipt (::every-boundary native)]
    (when (and (some? type) (instance? EveryBoundary receipt) (= path (get-in native [:argument-paths :coll]))
               (some #{type} [(:declared receipt) (:contract receipt)]))
      (:runtime receipt))))
