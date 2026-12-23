(ns graphden.input.offline-forwarded-defaults
  "Keep the original omitted nil value at forwarded lookup inputs."
  (:require
    [graphden.input.callback-storage :as callbacks]
    [graphden.input.migration :as migration]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]))


(def ^:private declarations
  [[(ids/fn-id "app.execution" :get-execution) :id :nullable-uuid true]
   [(ids/fn-id "web.crud" :free-arg-entries) :fn-id :nullable-uuid true]
   [(ids/fn-id "app.registry" :_hub-base) :hub-url :nullable-text false]])


(def ^:private nullable-types
  (into #{(ids/primitive-fn-id :any)}
        (map #(ids/fn-id "core.refinements" %)) [:nullable-text :nullable-uuid :nullable-bool :nullable-int]))


(defn nullable-alias?
  "Only the published nullable domains can receive archived alias defaults."
  [{:keys [source-slot-id type-fn-id]}]
  (and source-slot-id (contains? nullable-types type-fn-id)))


(defn optional-field-id
  [field]
  (migration/derived-id :archived-optional-forwarded-input field))


(def ^:private fields-by-owner
  (into {} (map (fn [[owner name]] [owner (ids/slot-id owner name)])) declarations))


(defn established?
  "Check that an archived nullable input which allowed omission retains it."
  [index owner]
  (if-let [field (fields-by-owner owner)]
    (let [input (get-in index [:fns owner :input-type-fn-id])
          fields #{field (optional-field-id field)}]
      (some #(and (fields (:slot-id %)) (= {:value nil} (:input-default %)))
            (get-in index [:members input])))
    true))


(defn- declaration
  [{:keys [fields fns]} [owner name type required]]
  (let [field (ids/slot-id owner name)
        row (fields field)
        expected [(clojure.core/name name) (ids/fn-id "core.refinements" type) required nil]]
    (when (and (= expected ((juxt :name :type-fn-id :required :org-id) row))
               (= (migration/derived-id :input-type owner) (get-in fns [owner :input-type-fn-id]))
               (not-any? #(= field (:source-slot-id %)) (vals fields)))
      (let [optional (if required (optional-field-id field) field)]
        (when (or (not required) (nil? (fields optional)))
          [field (assoc row :id optional :required false)])))))


(defn- verified-members?
  [source plan index members]
  (let [origins (get-in plan [:mapping :memberships])
        old-members (into {} (map (juxt :id identity)) (:fn-slot source))
        old-versions (group-by :fn-slot-id (:fn-slot-version source))
        new-versions (group-by :fn-slot-id (get-in plan [:additions :fn-slot-version]))
        module-owners (get-in plan [:mapping :input-types])
        stamp (juxt :branch-id :change-id :change-revision :deleted-at)
        shape (juxt :slot-id :fn-id :position :org-id :input-default)]
    (every?
      (fn [{:keys [id fn-id slot-id input-default] :as row}]
        (let [old (old-members (:id (origins id)))
              owner (module-owners fn-id)
              history (old-versions (:id old))
              copies (new-versions id)
              override (receipt/entries (get-in index [:fns fn-id :constraint]))]
          (and old owner (nil? input-default) (nil? (:input-default old)) (= slot-id (:slot-id old))
               (= id (migration/derived-id :membership owner (:id old)))
               (seq history) (= (frequencies (map stamp history)) (frequencies (map stamp copies)))
               (every? #(= (shape row) (shape %)) copies)
               (not-any? #(= slot-id (:field-id %)) override))))
      members)))


(defn- retarget-packed
  [source plan index replacements]
  (let [view (assoc index :bindings (:by-id index))
        changed (into {}
                      (keep (fn [{:keys [id] :as row}]
                              (let [updated (callbacks/retarget-fallbacks view row replacements)]
                                (when (not= row updated)
                                  [id (when (and (nil? (:org-id row))
                                                 (= (:constraint row) (get-in index [:fns id :constraint])))
                                        (:constraint updated))]))))
                      (get-in plan [:changes :fn]))]
    (if (empty? changed)
      plan
      (let [originals (group-by :fn-id (:fn-version source))
            versions (group-by :fn-id (get-in plan [:changes :fn-version]))
            stamp (juxt :id :fn-id :branch-id :change-id :change-revision :deleted-at)
            verified? (fn [[owner constraint]]
                        (let [[original & more] (originals owner)
                              [version & later] (versions owner)]
                          (and constraint original version (empty? more) (empty? later)
                               (nil? (:deleted-at original)) (nil? (:constraint original))
                               (= (:branch-id original) (get-in source [:branch 0 :id]))
                               (= (stamp original) (stamp version))
                               (= (:constraint version) (get-in index [:fns owner :constraint])))))
            attach (fn [key rows]
                     (mapv (fn [row]
                             (if-let [constraint (changed (key row))]
                               (assoc row :constraint constraint)
                               row)) rows))]
        (when (every? verified? changed)
          (-> plan
              (update-in [:changes :fn] (partial attach :id))
              (update-in [:changes :fn-version] (partial attach :fn-id))))))))


(defn install-defaults
  "Retarget copied memberships and their scoped references as one change.
   Return nil when an original membership or version cannot be authenticated."
  [source plan index fields]
  (let [origins (get-in plan [:mapping :memberships])
        members (filterv (fn [{:keys [id slot-id]}]
                           (when-let [field (fields slot-id)]
                             (or (not= slot-id (:id field)) (contains? origins id))))
                         (get-in plan [:additions :fn-slot]))
        member-ids (into #{} (map :id) members)]
    (when (and (seq fields) (= (set (keys fields)) (set (map :slot-id members)))
               (verified-members? source plan index members))
      (let [replacements (into {} (keep (fn [[old {:keys [id]}]] (when (not= old id) [old id]))) fields)
            retarget #(mapv (fn [id] (get replacements id id)) %)
            member (fn [row id]
                     (if (member-ids (id row))
                       (assoc row :slot-id (:id (fields (:slot-id row))) :input-default {:value nil})
                       row))
            binding (fn [row]
                      (cond-> row
                        (some replacements (:target-path row)) (update :target-path retarget)
                        (some replacements (:projection-path row)) (update :projection-path retarget)))]
        (when (every? (fn [[old new]]
                        (and (true? (get-in index [:fields old :required]))
                             (= new (optional-field-id old))
                             (= (fields old) (assoc (get-in index [:fields old]) :id new :required false))))
                      replacements)
          (some-> (retarget-packed source plan index replacements)
                  (update-in [:additions :slot] into (map fields (keys replacements)))
                  (update-in [:additions :fn-slot] #(mapv (fn [row] (member row :id)) %))
                  (update-in [:additions :fn-slot-version] #(mapv (fn [row] (member row :fn-slot-id)) %))
                  (update-in [:additions :input-binding] #(mapv binding %))
                  (update-in [:additions :input-binding-version] #(mapv binding %))
                  (update-in [:mapping :binding-origins]
                             #(into {} (map (fn [[[scope path] id]] [[scope (retarget path)] id])) %))))))))


(defn replay
  "Add exact defaults to the copied memberships and keep immutable slots."
  [source plan index]
  (let [pending (into #{} (keep #(when (= :rename-projection-required (:code %)) (:id %))) (:exceptions plan))
        candidates (filter (fn [[owner]] (and (pending owner) (not (established? index owner)))) declarations)
        fields (into {} (keep (partial declaration index)) candidates)]
    (if-let [candidate (install-defaults source plan index fields)]
      {:owners (into #{} (keep (fn [[owner field]] (when (fields field) owner))) fields-by-owner)
       :plan candidate}
      {:owners #{} :plan plan})))


(defn- installed-fields
  [{:keys [target stock]} owner]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        desired (into {} (map (juxt :id identity)) (get-in stock [:members input]))]
    (into {}
          (keep (fn [{:keys [id slot-id]}]
                  (let [approved (desired id)
                        replacement (optional-field-id slot-id)
                        source (get-in target [:fields slot-id])
                        field (get-in stock [:fields replacement])]
                    (when (and (= replacement (:slot-id approved))
                               (= {:value nil} (:input-default approved))
                               (nullable-alias? source) (true? (:required source)) (nil? (:org-id source))
                               (not (get-in target [:fields replacement]))
                               (= field (assoc source :required false :id replacement)))
                      [slot-id field]))))
          (get-in target [:members input]))))


(defn families
  "Only replay a forwarded group when all its original members are present.
   A caller and its writer may use different IDs for the same public names."
  [{:keys [target] :as ctx} pending]
  (let [groups (group-by (fn [[_ fields]] (set (map :name (vals fields))))
                         (for [owner pending :let [fields (installed-fields ctx owner)] :when (seq fields)]
                           [owner fields]))]
    (for [[_ entries] groups
          :let [owners (set (map first entries))
                fields (into {} (mapcat second) entries)
                inputs (set (map #(get-in target [:fns % :input-type-fn-id]) owners))]
          :when (and (next entries)
                     (every? (fn [[id ports]] (or (owners id) (inputs id) (not-any? (comp fields :slot-id) ports))) (:members target))
                     (every? (fn [{:keys [fn-id target-path projection-path]}]
                               (or (owners fn-id) (not-any? fields (concat target-path projection-path))))
                             (vals (:by-id target))))]
      {:owners owners :fields fields})))


(defn- same-port?
  [{:keys [target memberships]} owner local shadow]
  (let [source (:slot-id shadow)
        [port & more] (filter #(= source (get-in target [:fields (:slot-id %) :source-slot-id])) local)
        domain #(select-keys (get-in target [:fields (:slot-id %)]) [:name :required :type-fn-id])]
    (and port (empty? more) (= owner (:fn-id (memberships (:id port))))
         (= [(:fn-id (memberships (:id shadow)))] (get-in target [:fns owner :parent-ids]))
         (= (domain shadow) (domain port))
         (not-any? #(= [source] (:target-path %)) (get-in target [:bindings owner])))))


(defn installed-input
  "Retain the installed positions when they form a permutation of the
   approved positions. Newly exposed fields must be fresh local inputs."
  [{:keys [stock target] :as ctx} owner]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        local (get-in target [:members input])
        approved (get-in stock [:members input])
        [shadow & more] (remove (comp (set (map :id approved)) :id) local)
        positions (into {} (map (juxt :id :position)) local)
        pinned (mapv #(cond-> % (positions (:id %)) (assoc :position (positions (:id %)))) approved)
        added (remove (comp positions :id) approved)
        slots (into {} (keep (fn [{:keys [slot-id]}]
                               (when-not (get-in target [:fields slot-id])
                                 [slot-id (get-in stock [:fields slot-id])]))) added)]
    (when (and (empty? more) (or (nil? shadow) (same-port? ctx owner local shadow))
               (= (frequencies (map :position approved)) (frequencies (map :position pinned)))
               (every? (fn [[slot {:keys [name type-fn-id required org-id]}]]
                         (and (string? name) (nil? org-id) (false? required)
                              (= slot (ids/slot-id owner (keyword name))) (= type-fn-id (ids/primitive-fn-id :any))))
                       slots))
      {:owner owner :input input :shadow shadow :pinned pinned :slots slots})))
