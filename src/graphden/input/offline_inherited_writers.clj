(ns graphden.input.offline-inherited-writers
  "Replay an inherited optional input and the original writer that occupies it."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-forwarded-defaults :as forwarded]
    [graphden.input.offline-native-links :as links]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(defn- only
  [[one & more]]
  (when (empty? more) one))


(defn- inherited-edit
  [{:keys [target memberships member-events origins histories root projected]} owner parent members row]
  (let [[field] (:target-path row)
        port (when field (forwarded/optional-field-id field))
        member (only (filter #(= field (:slot-id %)) members))
        origin (memberships (:id member))
        copy (when origin (migration/derived-id :membership parent (:id origin)))
        inherited (revisions/single-root-event root (member-events copy))
        edge (:id row)
        writer (revisions/historical-event root (get-in histories [:binding edge]))
        event (revisions/historical-event root (projected edge))]
    (when (and member (= parent (:fn-id origin)) (= port (:slot-id inherited))
               (= {:value nil} (:input-default inherited))
               (false? (get-in target [:fields port :required]))
               (= [] (:scope-path row)) (= [field] (:target-path row))
               (#{"value" "ref"} (:expression-kind row))
               writer event (migration/same-edn? (migration/path-binding {} writer true) event)
               (= edge (origins [[owner []] [field]])) (not (origins [[owner []] [port]])))
      {:defaults {(:id member) {:slot-id port :input-default {:value nil}}}
       :edits {edge {:target-path [port]}}})))


(defn shadowed-copy?
  "The native membership is younger than the alias. Only the unused
   generated copy is redundant. Keep the physical membership on its owner."
  [{:keys [target memberships]} index owner parent members row]
  (let [physical (:slot-id row)
        local (only (filter #(= physical (get-in target [:fields (:slot-id %) :source-slot-id])) members))
        base (only (get-in target [:fns parent :parent-ids]))]
    (and base local (= base (:fn-id (memberships (:id row))))
         (= parent (:fn-id (memberships (:id local))))
         (links/inherited-writer? @index owner parent (:slot-id local) physical))))


(defn- reader?
  [graph owner members readers {:keys [ext-name captured?]}]
  (let [slot (ids/slot-id owner ext-name)
        member (only (filter #(= slot (:slot-id %)) members))
        reader (only (filter #(= [slot] (:projection-path %)) readers))
        site (only (:readers (routes/supplied-reader-ownership graph owner ext-name)))]
    (and (not captured?) member reader site
         (= (:id member) (ids/fn-slot-id (:fn-id member) slot))
         (empty? (:callbacks site)) (nil? (:item-id site))
         (= owner (:fn-id reader)) (= "projection" (:expression-kind reader))
         (= [] (:projection-scope-path reader))
         (= (:scope-path reader) (:uses site))
         (= (:target-path reader) [(:slot-id site)]))))


(defn annotated-input
  "Keep a declared alias and its type-only annotation when a later native
   installation adds a duplicate membership to the child's input."
  [{:keys [target stock] :as ctx} index owner]
  (let [parent (only (get-in target [:fns owner :parent-ids]))
        input (get-in target [:fns owner :input-type-fn-id])
        local (get-in target [:members input])
        approved (get-in stock [:members input])
        shadow (only (remove (comp (set (map :id approved)) :id) local))
        writer (only (get-in target [:bindings owner]))
        field (first (:target-path writer))]
    (when (and parent shadow field (nil? (:expression-kind writer))
               (= [field] (:target-path writer)) (= [] (:scope-path writer))
               (= (:slot-id shadow) (get-in target [:fields field :source-slot-id]))
               (shadowed-copy? ctx index owner parent local shadow))
      {:owner owner :input input :shadow shadow :members [] :routes []})))


(defn proposal
  "Match newly exposed inputs one-to-one with the original free argument
   reads. Derive their addresses and require the approved names and domains."
  [{:keys [target stock graph] :as ctx} index owner]
  (let [parent (only (get-in target [:fns owner :parent-ids]))
        input (get-in target [:fns owner :input-type-fn-id])
        local (get-in target [:members input])
        writers (get-in target [:bindings owner])
        edit (when parent (only (keep #(inherited-edit ctx owner parent local %) writers)))]
    (when edit
      (let [approved (get-in stock [:members input])
            missing (remove (comp (set (map :id approved)) :id) local)
            members (remove (comp (set (map :id local)) :id) approved)
            readers (remove (comp (:by-id target) :id) (get-in stock [:bindings owner]))
            fields (select-keys (:fields stock) (map :slot-id members))
            entries (surface/public-free-entries owner graph)]
        (when (and (seq entries) (= (count entries) (count members) (count readers) (count fields))
                   (every? #(and (simple-keyword? (:ext-name %))
                                 (= (:ext-name %) (keyword (:name (fields (ids/slot-id owner (:ext-name %))))))
                                 (reader? graph owner members readers %)) entries)
                   (every? #(and (= (ids/primitive-fn-id :any) (:type-fn-id %))
                                 (false? (:required %)) (not (get-in target [:fields (:id %)]))) (vals fields))
                   (or (empty? missing) (and (only missing) (shadowed-copy? ctx index owner parent local (first missing)))))
          (assoc edit :owner owner :input input :members members :routes readers :slots fields
                 :shadow (first missing)))))))


(defn remove-copies
  "Drop generated memberships that never represented an independent input."
  [plan frames]
  (let [ids (set (keep (comp :id :shadow) frames))]
    (-> plan
        (update-in [:additions :fn-slot] #(filterv (complement (comp ids :id)) %))
        (update-in [:additions :fn-slot-version] #(filterv (complement (comp ids :fn-slot-id)) %))
        (update-in [:mapping :memberships] #(apply dissoc % ids)))))


(defn- inherited-label
  [{:keys [target graph origins timeline root histories projected]} {:keys [fn-id target-path id] :as row}]
  (let [parent (only (get-in target [:fns fn-id :parent-ids]))
        label (only (filter #(and (:public-root %) (= target-path (:target-path %)))
                            (get-in target [:bindings parent])))
        path (:scope-path label)
        field (get-in target [:fields (only target-path)])
        name-key (some-> field :name keyword)
        entry (only (surface/public-free-entries fn-id graph))
        source (revisions/historical-event root (get-in histories [:binding id]))
        stamp (revisions/historical-event root (projected id))
        prior (when label (revisions/historical-event root (projected (:id label))))]
    (when (and parent label (= 1 (count path)) (= [] (:scope-path row))
               (= (:name field) (:public-name label)) (simple-keyword? name-key)
               (= name-key (:ext-name entry)) (= [(:slot-id entry)] target-path)
               (not-any? some? (map row [:description :expression-kind :value :ref-fn-id :type-override-fn-id
                                         :resolver-fn-id :terminal :required :public-name]))
               (false? (:value-present row)) source stamp prior
               (migration/same-edn? (migration/path-binding {} source true) stamp)
               (= (class (:created-at prior)) (class (:created-at stamp)))
               (not (pos? (compare (:created-at prior) (:created-at stamp))))
               (= id (origins [[fn-id []] target-path])) (not (origins [[fn-id path] target-path]))
               (every? (:reader-isolated? @timeline) [parent fn-id]))
      (let [site (only (:readers (routes/supplied-reader-ownership graph fn-id name-key)))
            edge (get-in target [:by-id (first path)])]
        (when (and (= "ref" (:expression-kind edge)) (= (:ref-fn-id edge) (:fn-id site))
                   (= [path [] nil (first target-path)] (mapv site [:uses :callbacks :item-id :slot-id])))
          {:owner fn-id :edits {id (select-keys label [:scope-path :public-name :public-root])}})))))


(defn installed-labels
  "Keep an empty child annotation on the inherited reader it originally
   exposed. Its identity and original version stay with that reader."
  [{:keys [target] :as ctx} plan {:keys [add-frame analyze install]}]
  (let [propose (fn [{:keys [id code] :as issue}]
                  (let [row (get-in target [:by-id id])]
                    (when (and (= :cross-reference-input code) row (nil? (:expression-kind row))
                               (= [row] (get-in target [:bindings (:fn-id row)])))
                      (when-let [{:keys [owner] :as frame} (inherited-label ctx row)]
                        (let [a (analyze (add-frame target frame) owner)
                              edit (get-in frame [:edits id])
                              path [(keyword (:public-name edit))]
                              port (get-in a [:public-input :routes path])]
                          (when (and (= 1 (count (get-in a [:public-input :root :fields])))
                                     (:whole-bindable? port)
                                     (= [[owner (:scope-path edit)] (:target-path row)] (:address port)))
                            [issue frame]))))))
        pairs (keep propose (:exceptions plan))]
    (if (seq pairs) (install target plan (map second pairs) (map first pairs)) plan)))
