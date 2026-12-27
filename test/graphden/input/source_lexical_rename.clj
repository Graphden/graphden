(ns graphden.input.source-lexical-rename
  "Recover a value reader in the immediate referenced child of a renamed parent."
  (:require
    [graphden.input.nullable-operands :as nullable]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.types.reference :as reference]))


(def nullable-text (ids/fn-id "core.refinements" :nullable-text))


(defn- only
  [xs]
  (when (= 1 (count xs)) (first xs)))


(defn- literal?
  [v]
  (or (and (map? v) (contains? v :value) (every? #{:value :literal?} (keys v)))
      (string? v) (number? v) (boolean? v)))


(defn- complete-with-literals?
  [definition implementation free]
  (and (keyword? free) (contains? (:args implementation) free)
       (= (set (keys (:args definition))) (set (keys (:args implementation))))
       (every? literal? (vals (dissoc (:args definition) free)))))


(defn- rows-of
  [context definition]
  (group-by :kind (parse/parse-prepared-module (assoc context :fn-defs [definition]))))


(defn- original-metadata?
  [owner target pin row]
  (= {:kind :binding :id (ids/binding-id owner target) :fn-id owner :slot-id target
      :type-override-fn-id pin :value-present false}
     (into {} (remove (comp nil? val)) row)))


(defn- reader-slot?
  [context receiver implementation port slot]
  (let [records (rows-of context receiver)
        field (only (:slot records))
        member (only (:fn-slot records))]
    (and (= slot (:id field) (:slot-id member)) (= (:fn-id receiver) (:fn-id member))
         (= (ids/fn-slot-id (:fn-id receiver) slot) (:id member))
         (= (ids/slot-id (:fn-id implementation) port) (:source-slot-id field))
         (= nullable-text (:type-fn-id field)))))


(defn- value-reference?
  [{:keys [fn-id args return-type] :as outer} port receiver]
  (let [types (update-vals args :type)
        expected (get types port)
        paths (into {} (map #(vector % [(ids/slot-id fn-id %)])) (keys args))
        abi {:base-fn-id fn-id :argument-paths paths
             :root-entry (assoc (select-keys outer [:fn-id :namespace :name])
                                :args types :return return-type :effects (or (:effects outer) #{}))}]
    (and (some? expected)
         (or (= :value (:mode (reference/classify expected {:return (:return-type receiver)})))
             (nullable/evaluates-reference? abi (get paths port) expected)))))


(defn- pinned-reader
  [{:keys [name->id defs-by-name] :as context} parent receiver field alias-name type]
  (let [native (get defs-by-name (:parent receiver))
        outer (get defs-by-name (:parent parent))
        [port input] (only (filter (fn [[_ v]] (and (map? v) (= field (:as v)))) (:args receiver)))
        use-name (only (keep (fn [[k v]] (when (= (:fn-id receiver) (get name->id v)) k)) (:args parent)))
        target (when (:fn-id receiver) (ids/slot-id (:fn-id receiver) field))
        expected (get-in outer [:args use-name :type])]
    (when (and parent receiver native outer
               (every? #(and (nil? (:parents %)) (nil? (:lambda-params %))) [parent receiver native outer])
               (nil? (:parent outer)) (nil? (:parent native)) (some? (:return-type native)) (some? expected)
               (value-reference? outer use-name native)
               (= {:as field :type type} input) (= nullable-text (get name->id type) (get name->id (get-in native [:args port :type])))
               (complete-with-literals? parent outer use-name) (complete-with-literals? receiver native port)
               (not-any? (set (keys (:args outer))) [field alias-name])
               (reader-slot? context receiver native port target))
      (let [rows (rows-of context parent)
            use-row (only (filter :ref-fn-id (:binding rows)))
            callee (:fn-id receiver)
            id (:fn-id parent)
            slot (ids/slot-id (:fn-id outer) use-name)]
        (when (and (empty? (:slot rows)) (= [(:fn-id outer)] (:parent-ids (some #(when (= id (:id %)) %) (:fn rows))))
                   (= {:kind :binding :id (ids/binding-id id slot) :fn-id id :slot-id slot :ref-fn-id callee :value-present false}
                      (into {} (remove (comp nil? val)) use-row)))
          {:port use-name :use (:id use-row) :slot slot :reader callee :field target})))))


(defn certificate
  "Identify one unoccupied, typed renamed input from the original child, parent
   reference, owning membership and metadata-only binding. The optional alias
   supplies nil to the nullable native reader when omitted."
  [{:keys [defs-by-name] :as context} definition owner records field spec target alias-id slot type]
  (let [id (:id owner)
        parent (get defs-by-name (:parent definition))
        receiver (get defs-by-name target)
        pin (get defs-by-name type)
        alias-name (:as spec)
        original (only (:binding records))]
    (when (and (= nullable-text (:fn-id pin)) (= [:null :text] (:union pin))
               (not-any? #(contains? pin %) [:parent :parents :map :type :refine :list])
               (= #{field} (set (keys (:args definition)))) (nil? (:parents definition)) (nil? (:lambda-params definition))
               (= #{:type :as} (set (keys spec))) (= alias-id (:id slot)) (false? (:required slot))
               (nil? (:description slot)) (= [(:fn-id parent)] (:parent-ids owner)) (not= field alias-name)
               (= nullable-text (:type-fn-id slot)) (original-metadata? id (:source-slot-id slot) nullable-text original))
      (when-let [{use-id :use input :slot captured :field :keys [port reader]} (pinned-reader context parent receiver field alias-name type)]
        (when (= captured (:source-slot-id slot))
          {:snapshot-id (ids/binding-id id use-id) :source-path [:args field] :public-path [port field] :lexical-rename true
           :configuration {:type (:type spec)} :source-names [alias-name] :address [[id [use-id]] [captured]]
           :field-owner reader :owner-parents [(:fn-id parent)]
           :row {:kind :input-binding :id (:id original) :fn-id id :scope-path [use-id] :target-path [captured]
                 :expression-kind "projection" :projection-scope-path [] :projection-path [alias-id]
                 :type-override-fn-id nullable-text :value-present false}
           :edges [{:from [[id []] [input]] :name port :binding-id use-id :origin-fn-id (:fn-id parent) :target-fn-id reader}]})))))
