(ns graphden.input.absent-lookup
  "Identify a lookup that cannot run under an immutable native contains? guard."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.lookup-abi :as lookup-abi]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private natives
  (into {} (map (fn [[name module fields]]
                  (let [id (ids/fn-id module name)]
                    [name {:id id :module module :fields (into {} (map #(vector % [(ids/slot-id id %)])) fields)}])))
        [[:contains? "core.collections" [:coll :key]]
         [:if "core.logic" [:test :then :else]]]))


(defn- native-fields
  [graph implementations path name]
  (let [{:keys [id module fields]} (natives name)
        node (get-in graph [:scopes path])
        {:keys [base-fn-id root-entry argument-paths] :as source} (get implementations (:fn-id node))]
    (when (and (= base-fn-id (first (:declaration-order node))) (empty? (:metadata-proofs node))
               (if (= :lookup name)
                 (and (= :key (:lookup-mode root-entry)) (lookup-abi/collection-argument root-entry 'a)
                      (domain/native-source? source base-fn-id (:args root-entry) :any #{}))
                 (and (= id base-fn-id (:fn-id root-entry))
                      (= name (:name root-entry)) (= module (:namespace root-entry)) (= #{} (:effects root-entry))
                      (= fields argument-paths)
                      (if (= :if name)
                        (= '[{:test :any :then a :else b} [:union a b]] ((juxt :args :return) root-entry))
                        (lookup-abi/dictionary-reader-argument root-entry 'a)))))
      (update-vals argument-paths #(vector [(:fn-id graph) path] %)))))


(defn- binding-at
  [graph [[_ scope] _ :as address]]
  (get-in graph [:scopes scope :bindings address]))


(defn- literal-map
  [graph address]
  (loop [address address visited #{}]
    (when (and (= (:fn-id graph) (ffirst address)) (not (visited address)))
      (let [{:keys [binding-id expression reference]} (binding-at graph address)
            source (:source reference)]
        (case (:kind expression)
          :projection
          (when (and (= :projection (:mode reference)) (= source ((juxt :scope :path) expression))
                     (some #(and (= address (:from %)) (= source (:source %))) (:projections graph)))
            (recur source (conj visited address)))
          :value
          (when (and (uuid? binding-id) (= :literal (:mode reference)) (map? (:value expression))
                     (= #{:kind :value} (set (keys expression))))
            [address (:value expression)])
          nil)))))


(defn- missing-key
  [graph fields]
  (when fields
    (let [{:keys [expression reference]} (binding-at graph (:key fields))
          key (:value expression)
          [origin literal] (literal-map graph (:coll fields))]
      (when (and origin (keyword? key) (= {:kind :value :value key} expression)
                 (= :literal (:mode reference)) (not (contains? literal key)))
        [origin key]))))


(defn- use-path
  [graph [[owner path] _ :as address]]
  (when address
    (let [{:keys [binding-id expression reference]} (binding-at graph address)
          {:keys [kind fn-id]} expression
          target (conj path binding-id)]
      (when (and (= :ref kind) (uuid? fn-id) (uuid? binding-id) (= :value (:mode reference))
                 (= fn-id (get-in graph [:scopes target :fn-id]))
                 (some #(and (= address (:from %)) (= :value (:mode %)) (= fn-id (:target-fn-id %))
                             (= binding-id (:binding-id %)) (= [owner target] (:to %)))
                       (:dependencies graph)))
        target))))


(defn- prefix?
  [prefix path]
  (and (<= (count prefix) (count path)) (= prefix (subvec path 0 (count prefix)))))


(defn- confined-use?
  [graph branch path]
  (and (every? (fn [depth]
                 (let [parent (subvec path 0 depth)
                       binding-id (get path depth)
                       binding (some #(when (= binding-id (:binding-id %)) %)
                                     (vals (get-in graph [:scopes parent :bindings])))]
                   (= (conj parent binding-id) (use-path graph (:address binding)))))
               (range (count branch) (count path)))
       (not-any? (fn [{:keys [from source]}]
                   (and (prefix? branch (second (first source)))
                        (not (prefix? branch (second (first from))))))
                 (concat (:input-routes graph) (:projections graph)))))


(defn- guarded-lookup?
  [graph implementations path {:keys [address expected-type reference]}]
  (when (and (= :value (:mode reference)) (= :null (:actual-type reference))
             (or (= :text expected-type) (types/type-var? expected-type)))
    (let [child (use-path graph address)
          fields (native-fields graph implementations child :lookup)
          fallback (binding-at graph (:default fields))
          absent (missing-key graph fields)]
      (when (and absent (= {:kind :value :value nil} (:expression fallback))
                 (= :literal (get-in fallback [:reference :mode]))
                 (= :null (get-in graph [:scopes child :signature :return])))
        (some (fn [depth]
                (let [condition (native-fields graph implementations (subvec path 0 depth) :if)
                      branch (use-path graph (:then condition))]
                  (when (and branch (prefix? branch path))
                    (let [test (use-path graph (:test condition))]
                      (and (= absent (missing-key graph (native-fields graph implementations test :contains?)))
                           (confined-use? graph branch path))))))
              (range (count path)))))))


(defn install
  "A false contains? on the same literal map and key makes the lookup's text
   read unreachable. Keep the producer's null result and its ordinary ABI."
  [graph path implementations]
  (reduce-kv (fn [result address binding]
               (if (guarded-lookup? graph implementations path binding)
                 (assoc-in result [:scopes path :bindings address :guarded-read-type] :never)
                 result))
             graph (get-in graph [:scopes path :bindings])))


(defn- null-entry
  [graph implementations path]
  (when-let [fields (native-fields graph implementations path :lookup)]
    (let [[origin literal] (literal-map graph (:coll fields))
          key (binding-at graph (:key fields))
          fallback (binding-at graph (:default fields))
          field (get-in key [:expression :value])]
      (when (and origin (keyword? field) (contains? literal field) (nil? (get literal field))
                 (= {:kind :value :value field} (:expression key))
                 (= {:kind :value :value nil} (:expression fallback))
                 (= :literal (get-in key [:reference :mode]) (get-in fallback [:reference :mode])))
        [origin field]))))


(defn same-null-entry?
  "Both native reads must select the same explicit nil in a single literal map."
  [graph implementations path guarded tested]
  (when-let [entry (null-entry graph implementations guarded)]
    (and (= entry (null-entry graph implementations tested))
         (= :null (get-in graph [:scopes guarded :signature :return]))
         (confined-use? graph path path))))
