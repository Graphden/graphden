(ns graphden.input.inheritance
  "Compose declared input identities and authored bindings across parents.
   No referenced free-input lifting or persistent descriptor mutation occurs."
  (:require
    [graphden.input.context :as context]
    [graphden.input.core :as input]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.native-schema :as native]
    [graphden.input.rows :as rows]
    [graphden.types.core :as types]))


(defn declaration-order
  "Stable ancestor-first declaration IDs, with shared ancestors visited once."
  [ctx root]
  (let [visited (volatile! #{})
        ordered (volatile! [])]
    (letfn [(visit
              [id path]
              (when (or (contains? path id) (>= (count path) 128))
                (context/reject! :cyclic-inheritance {:fn-id id}))
              (when-not (contains? @visited id)
                (let [row (or (get-in ctx [:fns id])
                              (context/reject! :missing-parent {:fn-id id}))]
                  (doseq [parent (:parent-ids row)] (visit parent (conj path id))))
                (vswap! visited conj id)
                (vswap! ordered conj id)))]
      (visit root #{})
      @ordered)))


(defn declaration
  "Resolve the fields supplied by one callable or record parent."
  [ctx fn-id]
  (let [row (get-in ctx [:fns fn-id])]
    (if (:input-type-fn-id row)
      (native/input-contract ctx (descriptor/resolve-contract ctx fn-id))
      ;; Record type parents supply their declared fields. This preserves
      ;; the existing record auto-builder/type-parent boundary without
      ;; inventing a second input type row for the same record.
      (if (and (not (:return-type-fn-id row)) (empty? (:parent-ids row))
               (or (contains? (:members ctx) fn-id) (descriptor/empty-record-row? row)))
        (input/input-contract (descriptor/resolve-descriptor ctx fn-id))
        (context/reject! :missing-input-contract {:fn-id fn-id})))))


(defn- add-field
  [{:keys [by-id by-name] :as acc} field]
  (let [id (:id field) name (:name field)]
    (when (and (contains? by-name name) (not= id (get by-name name)))
      (context/reject! :ambiguous-input-name {:field-id id}))
    (if-let [prior (get by-id id)]
      (do
        (when-not (= prior field)
          (context/reject! :inherited-field-conflict {:field-id id}))
        acc)
      (-> acc (assoc-in [:by-id id] field) (assoc-in [:by-name name] id)
          (update :fields conj field)))))


(defn- preserve-wrappers
  [declared body]
  (cond
    (types/refine-type? declared)
    [:refine (preserve-wrappers (types/refine-base declared) body) (types/refine-constraint declared)]
    (types/marker-type? declared)
    [(types/marker-tag declared) (preserve-wrappers (types/marker-inner declared) body)]
    (types/record-type? declared) body
    :else (context/reject! :ambiguous-record-input {})))


(defn with-binding-index
  "Index the immutable binding map once for all reference scopes in a graph."
  [ctx]
  (let [bindings (:bindings ctx)]
    (assoc ctx ::binding-index {:source bindings :by-owner (delay (group-by :fn-id (vals bindings)))})))


(defn- visible-bindings
  [{:keys [bindings] {:keys [source by-owner]} ::binding-index} order]
  (if (and by-owner (identical? source bindings))
    (mapcat @by-owner order)
    (let [visible (set order)]
      (filter #(contains? visible (:fn-id %)) (vals bindings)))))


(defn- plain-scoped-projection?
  [row]
  (and (= "projection" (:expression-kind row)) (seq (:scope-path row))
       (= 1 (count (:target-path row)) (count (:projection-path row)))
       (= [] (:projection-scope-path row))
       (not-any? some? (map row [:type-override-fn-id :required :description :terminal :public-name]))))


(defn- declares-input?
  [ctx owner slot]
  (let [input-id (get-in ctx [:fns owner :input-type-fn-id])]
    (some #(= slot (:slot-id %)) (get-in ctx [:members input-id]))))


(defn- open-projection-source?
  [ctx owner field visible]
  (let [lineage (set (declaration-order ctx owner))]
    (not-any? (fn [row]
                (and (lineage (:fn-id row)) (empty? (:scope-path row))
                     (or (empty? (:target-path row)) (= [field] (rows/uuid-path (:target-path row))))
                     (or (rows/occupied? row) (rows/default-source? row) (:terminal row))))
              visible)))


(defn- overridden-projection
  [ctx fields visible [left right & others]]
  (when (and right (empty? others))
    (let [[parent child] (if (= [(:fn-id right)] (get-in ctx [:fns (:fn-id left) :parent-ids]))
                           [right left] [left right])
          [old new] (mapv (comp first :projection-path rows/normalize) [parent child])
          owner (:fn-id parent)
          descendant (:fn-id child)]
      (when (and (= [owner] (get-in ctx [:fns descendant :parent-ids]))
                 (not= old new) (get fields old) (get fields new)
                 (= (:type (fields old)) (:type (fields new)))
                 (declares-input? ctx owner old)
                 (open-projection-source? ctx owner old visible)
                 (declares-input? ctx descendant new) (not (declares-input? ctx owner new)))
        (:id parent)))))


(defn- effective-bindings
  [ctx order fields]
  (let [visible (visible-bindings ctx order)
        projections (filter plain-scoped-projection? visible)]
    (if (or (empty? (next order)) (some #(next (get-in ctx [:fns % :parent-ids])) order)
            (empty? (next (distinct (map :fn-id projections)))))
      visible
      (let [by-id (into {} (map (juxt :id identity)) fields)
            by-address (group-by (fn [row] (mapv #(rows/uuid-path (row %)) [:scope-path :target-path])) projections)
            hidden (into #{} (keep (partial overridden-projection ctx by-id visible)) (vals by-address))]
        (remove (comp hidden :id) visible)))))


(defn- visible-fields
  "Use the native argument's position for a verified local replacement.
   Keep the local identity, type and requiredness. Repeated occurrences
   still go through add-field's conflict checks."
  [ctx owner contracts]
  (let [hidden (into (native/hidden-input-fields ctx owner) (vals (get-in ctx [:source-native-field-links owner])))
        fields (mapcat :fields contracts)]
    (if (seq hidden)
      (let [by-id (into {} (map (juxt :id identity)) fields)
            links (merge (get-in ctx [:source-native-field-links owner]) (get-in ctx [::native/input-links owner]))
            replacements (into {} (keep (fn [[local physical]]
                                          (let [port (by-id local)]
                                            (when (and port (= (:name port) (:name (by-id physical))))
                                              [physical port])))) links)]
        (keep #(if (hidden (:id %)) (replacements (:id %)) %) fields))
      fields)))


(defn declared-view
  "Returns the derived declared contract and origin-preserving authored rows
   visible through parent identity. A diamond visits a declaration once.
   Row :origin-fn-id retains ownership; :fn-id is rebased only in this analysis
   view. The returned rows must never be used as a migration/write payload."
  [ctx fn-id]
  (context/call-with-types
    ctx
    (fn []
      (let [order (declaration-order ctx fn-id)
            contracts (mapv #(declaration ctx %) order)
            fields (:fields (reduce add-field {:by-id {} :by-name {} :fields []}
                                    (visible-fields ctx fn-id contracts)))
            fields (native/separate-borrowed-binders ctx order fields)
            structural (into {} (map (juxt :name :type)) fields)
            rich (reduce #(preserve-wrappers %2 %1) structural (distinct (map :type contracts)))
            bindings (into []
                           (map #(assoc % :origin-fn-id (:fn-id %) :fn-id fn-id))
                           (sort-by (comp str :id) (effective-bindings ctx order fields)))]
        {:contract (input/input-contract {:type rich :fields fields
                                          :declaration-type-ids (mapv :type-id contracts)})
         :declaration-order order :bindings bindings}))))
