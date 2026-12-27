(ns graphden.input.source-callback-cells
  "Persist exact original positional readers at their checked callback boundary."
  (:require
    [clojure.set :as set]
    [graphden.input.analysis :as analysis]
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]
    [graphden.input.source-callback-instances :as instances]
    [graphden.input.source-callback-readers :as readers]
    [graphden.input.source-format :as original]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.types.core :as types]))


(defn- unary-port
  [options {:keys [fn-id target-path]}]
  (let [{:keys [base-fn-id root-entry argument-paths generated-list record-constructor?]} (get-in options [:implementations fn-id])
        arguments (keep (fn [[name path]]
                          (let [schema (get-in root-entry [:args name])]
                            (when (and (= path target-path) (types/fn-type? schema)
                                       (= 1 (count (types/fn-args schema)))) name))) argument-paths)
        [argument & more] arguments]
    (when (and argument (empty? more) (not generated-list) (not record-constructor?)
               (string? (:namespace root-entry)) (keyword? (:name root-entry))
               (= base-fn-id (:fn-id root-entry) (ids/fn-id (:namespace root-entry) (:name root-entry)))
               (= target-path [(ids/slot-id base-fn-id argument)]))
      argument)))


(defn- primary-type
  [graph call {:keys [primary parameter]}]
  (let [address [[(:fn-id call) []] (:target-path call)]
        expected (get-in graph [:scopes [] :bindings address :expected-type])
        [scope path :as source] (:target primary)
        node (get-in graph [:scopes (second scope)])
        field (descriptor/find-node (:configured-contract node) path)
        domain (when (and (types/fn-type? expected) (= 1 (count (types/fn-args expected))))
                 (val (first (types/fn-args expected))))
        actual (when field (descriptor/read-type-at (:configured-contract node) path))]
    (when (and (= parameter (:parameter primary)) (= [] (:value-path primary))
               (= 1 (count path)) (not (:fields field))
               (nil? (get-in node [:bindings source])) (nil? (:default-source field))
               (not (contains? (get-in node [:signature-source :optional-native-readers]) (first path)))
               (or (not (contains? field :default)) (nil? (:default field)))
               domain (= domain actual))
      actual)))


(defn- projection
  [ctx graph owner source [[root path] [slot :as fields] :as address]]
  (let [[source-scope source-path] source
        id (migration/derived-id :forwarded-field owner path slot)
        field (descriptor/find-node (get-in graph [:scopes path :configured-contract]) fields)]
    (when (and (= owner root (first source-scope)) (seq path) (= [slot] fields) field
               (= slot (:id field)) (every? uuid? path) (every? uuid? (second source-scope))
               (nil? (get-in graph [:scopes path :bindings address]))
               (not (contains? (:bindings ctx) id)))
      (rows/normalize {:kind :input-binding :id id :fn-id owner :org-id (get-in ctx [:fns owner :org-id])
                       :scope-path path :target-path fields :expression-kind "projection" :value-present false
                       :projection-scope-path (second source-scope) :projection-path source-path}))))


(defn- closure-preserved?
  [before after address targets]
  (and (= (set (keys (:closures before))) (set (keys (:closures after))))
       (every? (fn [[key old]]
                 (let [new (get-in after [:closures key])]
                   (if (= key address)
                     (and (= (dissoc old :external-captures) (dissoc new :external-captures))
                          (= (:external-captures new) (filterv #(not (targets (:target %))) (:external-captures old))))
                     (= old new)))) (:closures before))))


(defn- projections-retained?
  [after owner source writes]
  (every? (fn [{:keys [scope-path target-path id]}]
            (let [entry (get-in after [:scopes scope-path :bindings [[owner scope-path] target-path]])]
              (and (= id (:binding-id entry)) (= owner (:origin-fn-id entry))
                   (= :projection (get-in entry [:reference :mode]))
                   (= source (get-in entry [:reference :source]))
                   (= {:kind :projection :scope (first source) :path (second source)} (:expression entry))))) writes))


(defn- try-check
  [f]
  (try (f)
       (catch clojure.lang.ExceptionInfo e
         (when-not (#{"input" "types" "compile"} (some-> e ex-data :type namespace)) (throw e))
         nil)))


(defn- check-additions
  [frozen before call source writes added instance]
  (let [owner (:fn-id call) address [[owner []] (:target-path call)]
        rows (cond-> writes instance (conj (:row instance)))
        context (update (:context frozen) :bindings into (map (juxt :id identity)) rows)
        after (analysis/analyze-effective-input context owner (:options frozen))]
    (when (and (= :checked (:status after)) (= (:dependencies before) (:dependencies after))
               (= (set (keys (:scopes before))) (set (keys (:scopes after))))
               (if instance (instances/checks-retained? before after address instance)
                   (set/subset? (set (:obligations before)) (set (:obligations after))))
               (if instance
                 (let [new (get-in after [:closures address :callable-type])
                       old (get-in before [:closures address :callable-type])
                       domain (val (first (types/fn-args old)))]
                   (and (= new (assoc old 1 (update-vals (types/fn-args old) (constantly :any)) 2 :any))
                        (= domain (types/fn-ret old))
                        (closure-preserved? (assoc-in before [:closures address :callable-type] new) after address added)))
                 (closure-preserved? before after address added))
               (= (get-in before [:scopes [] :signature :return]) (get-in after [:scopes [] :signature :return]))
               (= (get-in before [:scopes [] :signature :effects]) (get-in after [:scopes [] :signature :effects]))
               (projections-retained? after owner source writes))
      (-> frozen (assoc :context context) (update :positional-projections (fnil into []) rows)))))


(defn- install-call
  [{:keys [context options] :as frozen} prepared roots call]
  (or (when-let [port (unary-port options call)]
        (let [owner (:fn-id call) before (analysis/analyze-effective-input context owner options)]
          (when-let [{:keys [primary targets] :as data} (readers/correspondence prepared roots context before call)]
            (when (primary-type before call data)
              (let [source (:target primary) added (disj targets source)
                    writes (mapv (partial projection context before owner source) (sort-by context/address-sort-key added))]
                (when (and (seq added) (every? some? writes) (= (count writes) (count (set (map :id writes)))))
                  (or (try-check #(check-additions frozen before call source writes added nil))
                      (when-let [instance (instances/instance prepared roots context before call port data)]
                        (try-check #(check-additions frozen before call source writes added instance))))))))))
      frozen))


(defn install
  "Append ordinary caller-owned rows only after original reader and checker
   replay. Referenced callback declarations and their named defaults are intact."
  ([frozen prepared roots] (install frozen prepared roots (constantly true)))
  ([frozen prepared roots selected?]
   (reduce (fn [current call] (or (try-check #(install-call current prepared roots call)) current))
           frozen
           (sort-by :id (filter #(and (= "ref" (:expression-kind %)) (= [] (:scope-path %)) (selected? (:fn-id %)))
                                (vals (get-in frozen [:context :bindings])))))))


(defn potential-owner?
  "Cheap source prefilter. Only a supplied ref on an authenticated native
   unary function port can need a positional product."
  [prepared source roots]
  (letfn [(ports
            [definition seen]
            (let [refs (or (:parents definition) (when-let [parent (:parent definition)] [parent]))]
              (mapcat (fn [ref]
                        (let [ref (parse/normalize-ref ref (:name->id prepared) (:namespace definition (:namespace source)))
                              id (get-in prepared [:name->id ref])
                              signature (get roots id)]
                          (cond
                            (contains? seen ref) []
                            signature (keep (fn [[arg schema]] (when (and (types/fn-type? schema) (= 1 (count (types/fn-args schema)))) arg)) (:args signature))
                            :else (when-let [parent (get-in prepared [:defs-by-name ref])] (ports parent (conj seen ref)))))) refs)))]
    (boolean
      (some (fn [definition]
              (some (fn [arg]
                      (let [value (get-in definition [:args arg])]
                        (or (keyword? value) (and (map? value) (contains? value :ref))
                            (some? (original/inline-binding-body value)))))
                    (ports definition #{})))
            (tree-seq #(or (vector? %) (and (map? %) (map? (:args %))))
                      #(if (vector? %) % (vals (:args %))) source)))))
