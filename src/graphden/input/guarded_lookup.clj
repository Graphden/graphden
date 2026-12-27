(ns graphden.input.guarded-lookup
  "Narrow record lookups after a lazy nil guard."
  (:require
    [graphden.input.list-builder :as lists]
    [graphden.input.list-read-domain :as domain]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private cond-id (ids/fn-id "core.logic" :cond))
(def ^:private nil-id (ids/fn-id "core.logic" :nil?))
(def ^:private get-id (ids/fn-id "core.collections" :get))


(defn- child
  [{:keys [fn-id dependencies scopes]} path {:keys [address binding-id expression reference]}]
  (when (and (uuid? binding-id) (= :ref (:kind expression)) (= :value (:mode reference)))
    (let [target (conj path binding-id)
          edge {:from address :to [fn-id target] :binding-id binding-id :target-fn-id (:fn-id expression) :mode :value}]
      (when (and (= (:fn-id expression) (get-in scopes [target :fn-id]))
                 (= [edge] (mapv #(select-keys % (keys edge)) (filter #(= address (:from %)) dependencies))))
        target))))


(defn- literal?
  [binding value]
  (= [{:kind :value :value value} :literal]
     [(:expression binding) (get-in binding [:reference :mode])]))


(defn- selected-read
  [{:keys [fn-id scopes] :as graph} path implementations binding]
  (let [id-of #(get-in scopes [% :fn-id])
        implementation #(implementations (id-of %))
        port (fn [p key] (get-in scopes [p :bindings [[fn-id p] (get-in (implementation p) [:argument-paths key])]]))
        native? (fn [p id args returned effects]
                  (and (= id (first (get-in scopes [p :declaration-order])))
                       (domain/native-source? (implementation p) id args returned effects)))
        lookup (child graph path binding)
        coll (port lookup :coll)
        used (child graph lookup coll)
        key (get-in (port lookup :key) [:expression :value])
        row (get-in coll [:reference :actual-type])
        domain (first (remove #{:null} (types/union-members row)))]
    (when (and used (keyword? key) (literal? (port lookup :key) key)
               (literal? (port lookup :default) nil)
               (native? lookup get-id '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any} :any #{})
               (map? domain) (= #{:null domain} (set (types/union-members row)))
               (= (:expected-type binding) (get domain key)))
      (some
        (fn [length]
          (let [root (subvec path 0 length)]
            (when (and (= cond-id (:base-fn-id (implementation root)))
                       (native? root cond-id {:clauses [:list :any]} :any #{})
                       (= #{:clauses} (get-in (implementation root) [:root-entry :lazy-seq-args])))
              (let [clauses (port root :clauses)
                    builder (child graph root clauses)
                    generated (:generated-list (implementation builder))
                    operands (:operands generated)
                    {:keys [builder-id tail-id]} (when builder
                                                   (lists/origin (id-of root) (first (second (:address clauses))) (:binding-id clauses)))
                    before (take-while #(not= (:binding-id (port builder %)) (nth path (count builder) nil)) operands)]
                (when (and builder (= builder-id (id-of builder) (:base-fn-id (implementation builder)))
                           (= (id-of root) (:owner-id generated))
                           (= [tail-id] (get-in (implementation builder) [:argument-paths :tail]))
                           (literal? (port builder :tail) [])
                           (< (count before) (count operands))
                           (= builder (subvec path 0 (count builder))))
                  (some (fn [[test-name _]]
                          (let [test (child graph builder (port builder test-name))
                                guarded (child graph test (port test :value))]
                            (when (and guarded (= (id-of used) (id-of guarded))
                                       (native? test nil-id '{:value a} :bool #{})
                                       (= row (get-in (port test :value) [:reference :actual-type])))
                              [[fn-id guarded] [fn-id used]])))
                        (partition 2 before)))))))
        (reverse (range (count path)))))))


(defn install
  "Recognize a field lookup after a lazy conditional rejected a nil record.
   The runtime checks the field type and the compiler verifies both reads
   share one checked program with identical captures."
  [graph path implementations]
  (reduce-kv
    (fn [result address {:keys [expected-type reference] :as binding}]
      (if-let [pair (when (and (#{:uuid :int :text} expected-type)
                               ;; A polymorphic operand can acquire a concrete type from a sibling.
                               ;; Only a non-null declaration needs this guard.
                               (= expected-type (:dispatch-type binding))
                               (= :value (:mode reference))
                               (= #{:null expected-type} (set (types/union-members (:actual-type reference))))
                               (not (:guarded-read-type binding)))
                      (selected-read graph path implementations binding))]
        (-> result
            (assoc-in [:scopes path :bindings address :guarded-read-type] expected-type)
            (assoc-in [::required address] pair))
        result))
    graph (get-in graph [:scopes path :bindings])))
