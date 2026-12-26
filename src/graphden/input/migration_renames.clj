(ns graphden.input.migration-renames
  "Identify legacy scalar renames whose identity and history agree with the
   parser's original empty binding and immutable slot link."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as record-types]
    [graphden.types.core :as types]))


(def ^:private stamp-fields [:branch-id :change-id :change-revision :created-at :deleted-at])


(defn- rename-binding?
  [type-id row]
  (and (not (:value-present row)) (or (nil? (:type-override-fn-id row)) (= type-id (:type-override-fn-id row)))
       (not-any? #(some? (get row %)) [:value :ref-fn-id
                                       :list-append :list-closed :terminal :required :resolver-fn-id
                                       :override-kind])))


(defn- ordered-positions?
  [birth binding positions]
  (and (every? (fn [row]
                 (and (nat-int? (:position row)) (uuid? (:change-id row))
                      (pos-int? (:change-revision row)) (nil? (:deleted-at row))
                      (instance? (class (:created-at birth)) (:created-at row))
                      (neg? (compare (:created-at binding) (:created-at row))))) positions)
       (every? (fn [[a b]]
                 (and (< (:change-revision a) (:change-revision b))
                      (neg? (compare (:created-at a) (:created-at b)))))
               (partition 2 1 (cons birth (sort-by :change-revision positions))))))


(defn- position-history-issue
  "The ordinary writer stamps same-transaction inserts at separate instants.
   Position changes preserve the live alias on its root branch or a direct
   fork. Merge windows use independent wall-clock cutoffs."
  [{:keys [branches merge-branches]} memberships [binding & more]]
  (let [birth-keys [:branch-id :change-id :change-revision :author-id :author-label]
        grouped (group-by #(= (select-keys binding birth-keys) (select-keys % birth-keys)) memberships)
        [birth & extra] (get grouped true)
        positions (group-by :branch-id (get grouped false))
        root (:branch-id binding)
        touched (conj (set (keys positions)) root)]
    (cond
      (not (and binding birth (empty? more) (empty? extra) (uuid? (:change-id birth))
                (pos-int? (:change-revision birth)) (nat-int? (:position birth))
                (nil? (:deleted-at birth)) (nil? (:deleted-at binding))
                (inst? (:created-at birth)) (instance? (class (:created-at birth)) (:created-at binding))))
      :rename-atomic-origin-required
      (not (and (uuid? root) (contains? branches root) (nil? (get branches root))
                (every? #(or (= root %) (= root (get branches %))) touched)))
      :rename-branch-origin-required
      (some merge-branches touched) :rename-merge-cutoff-required
      (not-every? (partial ordered-positions? birth binding) (vals positions)) :rename-position-history-required)))


(defn- unrevisioned-rename?
  "An alias can precede its binding on the root or on a direct fork.
   A branch-local definition needs no root copy. An output annotation
   added after the projection cannot move its input. Preserve that edit
   separately and require the input and implementation to stay fixed."
  [{:keys [branches merge-branches fn-versions]} [member & more-members] [writer & more-writers]]
  (let [versions (fn-versions (:fn-id writer))
        branch (:branch-id writer)
        parent (branches branch)
        created (:created-at writer)
        shape (juxt :parent-ids :base-fn-id :input-type-fn-id :element-fn-id
                    :lambda-params :constraint :expects-effects)
        valid? #(and (uuid? (:id %)) (= branch (:branch-id %))
                     (instance? (class created) (:created-at %))
                     (not-any? % [:deleted-at :merge-edge-id :merge-source-version-id :merge-selected-version-id]))]
    (and (seq versions) (empty? more-members) (empty? more-writers)
         (uuid? branch) (contains? branches branch) (empty? merge-branches)
         (or (nil? parent) (and (uuid? parent) (contains? branches parent) (nil? (branches parent))))
         (nat-int? (:position member)) (inst? created)
         (every? valid? (conj versions member writer))
         (= (count versions) (count (set (map :created-at versions))))
         (let [[owner & later] (sort-by :created-at versions)
               births [owner member writer]]
           (and (not-any? :change-revision births)
                (apply = (map :change-id births))
                (or (nil? (:change-id owner)) (uuid? (:change-id owner)))
                (apply = (map (juxt :author-id :author-label) births))
                (neg? (compare (:created-at owner) (:created-at member)))
                (neg? (compare (:created-at member) created))
                (every? #(and (pos? (compare (:created-at %) created))
                              (= (shape owner) (shape %))
                              (or (= (:return-type-fn-id owner) (:return-type-fn-id %))
                                  (uuid? (:return-type-fn-id %)))) later))))))


(defn- staged-owner?
  "A later edit can publish the sole alias as a parameter or retire
   its result annotation before the first projection. Require the exact
   input type pin at that edit. Neither change may affect later calls."
  [{:keys [fields by-owner]} [birth edit & later :as owners] memberships writer]
  (let [shape (juxt :name :parent-ids :base-fn-id :input-type-fn-id :element-fn-id
                    :constraint :expects-effects :return-type-fn-id :lambda-params)
        owner (:fn-id writer)
        [member & more] (get by-owner owner)
        field (get fields (:slot-id member))
        pin (:type-override-fn-id writer)]
    (or (apply = (map shape owners))
        (and edit (empty? later) member (empty? more)
             (uuid? pin) (= pin (:type-fn-id field)) (= (:slot-id writer) (:source-slot-id field))
             (every? #(= (:id member) (:fn-slot-id %)) memberships)
             (neg? (compare (:created-at edit) (:created-at writer)))
             (nil? (:lambda-params birth))
             (or (and (pos-int? (:change-revision birth)) (pos-int? (:change-revision edit))
                      (= (:change-id birth) (:change-id (first memberships)))
                      (= 1 (count memberships)) (zero? (:position (first memberships)))
                      (= [(:name field)] (:lambda-params edit))
                      (= (shape (dissoc edit :lambda-params)) (shape birth)))
                 (and (not-any? :change-id owners) (= pin (:return-type-fn-id birth))
                      (nil? (:return-type-fn-id edit))
                      (= (shape (dissoc birth :return-type-fn-id)) (shape edit))))))))


(defn- staged-rename?
  "A root alias may be declared before a later edit introduces its
   projection, or change position after it. Keep each event at its own
   stamp. Require every membership and writer to follow its owner edit."
  [{:keys [branches merge-branches fn-versions] :as topology} memberships [writer & more]]
  (let [versions (fn-versions (:fn-id writer))
        root (:branch-id writer)
        events (concat versions memberships [writer])
        stamp (juxt :change-id :change-revision :author-id :author-label)
        valid? #(and (= root (:branch-id %)) (uuid? (:id %)) (inst? (:created-at %))
                     (not-any? % [:deleted-at :merge-edge-id :merge-source-version-id :merge-selected-version-id])
                     (or (and (nil? (:change-id %)) (nil? (:change-revision %)))
                         (and (uuid? (:change-id %)) (pos-int? (:change-revision %)))))]
    (when (and writer (empty? more) (seq memberships) (next versions)
               (uuid? root) (contains? branches root) (nil? (branches root)) (empty? merge-branches)
               (every? valid? events) (apply = (map (comp class :created-at) events))
               (= (count events) (count (set (map :id events))) (count (set (map :created-at events))))
               (every? (comp nat-int? :position) memberships))
      (let [owners (sort-by :created-at versions)
            fields (sort-by :created-at memberships)
            ordered? #(neg? (compare (:created-at %1) (:created-at %2)))
            prior (fn [event] (last (take-while #(ordered? % event) owners)))]
        (and (staged-owner? topology owners fields writer)
             (ordered? (first owners) (first fields))
             (ordered? (first fields) writer)
             (every? (fn [[a b]]
                       (or (nil? (:change-revision a))
                           (and (:change-revision b) (not= (:change-id a) (:change-id b))
                                (< (:change-revision a) (:change-revision b)))))
                     (partition 2 1 owners))
             (every? #(= (stamp %) (stamp (prior %))) (conj (vec fields) writer))
             (= (count fields) (count (set (map prior fields)))))))))


(defn- history-issue
  [type-id membership binding membership-versions binding-versions topology]
  (let [memberships (get membership-versions (:id membership))
        bindings (get binding-versions (:id binding))]
    (cond
      (not (every? #(= (select-keys membership [:fn-id :slot-id]) (select-keys % [:fn-id :slot-id])) memberships))
      :historical-membership-move
      (not (every? #(and (rename-binding? type-id %) (= (select-keys binding [:fn-id :slot-id :type-override-fn-id])
                                                        (select-keys % [:fn-id :slot-id :type-override-fn-id]))) bindings))
      :rename-binding-history-changed
      (= (frequencies (map #(select-keys % stamp-fields) memberships))
         (frequencies (map #(select-keys % stamp-fields) bindings))) nil
      (unrevisioned-rename? topology memberships bindings) nil
      (staged-rename? topology memberships bindings) nil
      :else (position-history-issue topology memberships bindings))))


(defn- nominal-data-type
  [fns fields by-owner versions]
  (let [type-versions (group-by :fn-id versions)
        lookups {:fn-by-id fns :slot-by-id fields :slots-by-fn by-owner}
        shape-fields [:constraint :base-fn-id :element-fn-id :return-type-fn-id :input-type-fn-id]]
    (memoize
      (fn [id]
        (let [row (fns id)
              role (record-types/type-row-role row (seq (by-owner id)))
              standalone-collection? (and (= :primitive role)
                                          (nil? (:input-type-fn-id row))
                                          (vector? (:constraint row))
                                          (#{:map :tuple} (first (:constraint row))))]
          (when (and row
                     (or (#{:refinement :list :union :variant :record} role) standalone-collection?)
                     (every? #(= (select-keys row shape-fields) (select-keys % shape-fields))
                             (type-versions id)))
            (try
              (let [shape (record-types/stored-type-ref id lookups)]
                (when (and (types/well-formed? shape)
                           (not (types/type-any? #(or (#{:fn :fn-ref} %) (types/fn-type? %)
                                                      (types/marker-type? %)
                                                      (and standalone-collection? (types/type-var? %))) shape)))
                  shape))
              (catch clojure.lang.ExceptionInfo _ false))))))))


(defn- paired-chain-origin
  [topology versions parent-binding child-binding]
  (let [[parent & parent-tail] (get versions (:id parent-binding))
        [child & child-tail] (get versions (:id child-binding))
        root (:branch-id child)]
    (when (and parent child (empty? parent-tail) (empty? child-tail)
               (= root (:branch-id parent))
               (contains? (:branches topology) root) (nil? (get-in topology [:branches root]))
               (not ((:merge-branches topology) root))
               (nil? (:deleted-at parent)) (nil? (:deleted-at child))
               (pos-int? (:change-revision parent)) (pos-int? (:change-revision child))
               (<= (:change-revision parent) (:change-revision child))
               (inst? (:created-at parent)) (instance? (class (:created-at parent)) (:created-at child))
               (not (pos? (compare (:created-at parent) (:created-at child)))))
      (:id parent-binding))))


(defn- checked-chains
  [candidates]
  (letfn [(certified?
            [id ancestor-ids]
            (when-let [{:keys [predecessor exception]} (candidates id)]
              (and (nil? exception) (not (ancestor-ids id))
                   (or (nil? predecessor)
                       (let [[parent input-alias] predecessor]
                         (and (= input-alias (get-in candidates [parent :alias-id]))
                              (certified? parent (conj ancestor-ids id))))))))]
    (into {}
          (keep (fn [[id row]]
                  (when (or (:exception row) (certified? id #{}))
                    [id (dissoc row :predecessor)])))
          candidates)))


(defn- unary-binder
  "Only independent, unconstrained input and result variables may change names."
  [{:keys [id constraint]}]
  (when (and (types/fn-type? constraint) (= 3 (count constraint)))
    (let [[[name arg] & more] (seq (types/fn-args constraint))
          ret (types/fn-ret constraint)]
      (when (and (empty? more) (simple-keyword? name) (simple-symbol? arg) (simple-symbol? ret)
                 (not= arg ret) (= id (record-types/resolve-type-ref constraint {})))
        name))))


(defn- historical-callable-pin?
  "The initial anonymous type and its replacement differ only in binder
   names. Require the exact original batch, then one later pin on the root."
  [{:keys [fns branches merge-branches]} pin birth history type-id stable-fn?]
  (let [root (:branch-id birth)
        at (:created-at birth)
        old (:type-override-fn-id pin)
        fields (juxt :fn-id :slot-id :type-override-fn-id)
        valid? #(and (uuid? (:id %)) (= root (:branch-id %))
                     (instance? (class at) (:created-at %))
                     (not-any? % [:deleted-at :change-id :change-revision :merge-edge-id
                                  :merge-source-version-id :merge-selected-version-id]))]
    (when (and (= 2 (count history)) (inst? at) (uuid? root) (contains? branches root)
               (nil? (branches root)) (empty? merge-branches) (every? valid? (cons birth history))
               (uuid? old) (not= old type-id) (stable-fn? old) (stable-fn? type-id))
      (let [[start end] (sort-by :created-at history)
            binder (unary-binder (fns old))]
        (and binder (= binder (unary-binder (fns type-id)))
             (= at (:created-at start)) (neg? (compare at (:created-at end)))
             (= 3 (count (set (map :id [birth start end]))))
             (= (fields pin) (fields start)) (= (fields (assoc pin :type-override-fn-id type-id)) (fields end))
             (= (:id pin) (:binding-id start) (:binding-id end))
             (rename-binding? old pin) (rename-binding? old start) (rename-binding? type-id end))))))


(defn- inherited-native-source
  "Classify an unshadowed native field reached through composed parents."
  [{:keys [fns by-owner bindings binding-versions versions-by-slot fn-versions fields] :as lineage} owner destination type-id origin]
  (let [ancestor-ids (rest (lookups/inheritance-chain owner fns))
        [root & other-roots] (filter #(empty? (:parent-ids (fns %))) ancestor-ids)
        [pin & other-pins] (mapcat #(bindings [% destination]) ancestor-ids)
        history (mapcat #(versions-by-slot [% destination]) ancestor-ids)
        stable-fn? (fn [id]
                     (let [rows (fn-versions id)
                           shape [:name :return-type-fn-id :input-type-fn-id :constraint
                                  :base-fn-id :element-fn-id :lambda-params :expects-effects]]
                       (and (seq rows) (every? #(and (nil? (:deleted-at %))
                                                     (= (mapv (fns id) shape) (mapv % shape))) rows))))]
    (when (and root (empty? other-roots)
               (nil? (:source-slot-id (fields destination)))
               (= [root] (filterv #(some (fn [m] (= destination (:slot-id m))) (by-owner %)) ancestor-ids))
               (not-any? (fn [ancestor]
                           (some #(= destination (:source-slot-id (fields (:slot-id %)))) (by-owner ancestor)))
                         ancestor-ids)
               (every? stable-fn? (cons owner ancestor-ids)))
      (if-not pin
        (when (empty? history) :unbound)
        (let [[birth & other-births] (binding-versions (:id origin))
              [version & later] (binding-versions (:id pin))
              pin-keys [:fn-id :slot-id :type-override-fn-id]]
          (when (and (empty? other-pins) (= (:id pin) (ids/binding-id (:fn-id pin) destination))
                     (= (ids/primitive-fn-id :any) (:type-fn-id (fields destination)))
                     (nil? (:type-override-fn-id origin))
                     birth (empty? other-births)
                     (or (and (= [version] (vec history)) (= type-id (:type-override-fn-id pin))
                              (rename-binding? type-id pin) (pos-int? (:change-revision birth))
                              version (empty? later) (nil? (:deleted-at version))
                              (= (:branch-id birth) (:branch-id version))
                              (pos-int? (:change-revision version)) (<= (:change-revision version) (:change-revision birth))
                              (rename-binding? type-id version) (= (mapv pin pin-keys) (mapv version pin-keys))
                              (stable-fn? type-id) (types/fn-type? (:constraint (fns type-id))))
                         (historical-callable-pin? lineage pin birth history type-id stable-fn?)))
            :callable-pin))))))


(defn- inherited-refinement-predecessor
  "Keep the checked alias chain through composition when the new nominal
   type names the previous field's domain without imposing a constraint."
  [{:keys [fns fields by-owner bindings binding-versions versions-by-slot fn-versions]} topology
   owner origin destination operand type-id]
  (let [ancestor-ids (rest (lookups/inheritance-chain owner fns))
        [declaring & other-members] (filter #(some (fn [member] (= destination (:slot-id member)))
                                                   (by-owner %)) ancestor-ids)
        [prior & other-writers] (mapcat #(bindings [% operand]) ancestor-ids)
        [origin-version] (binding-versions (:id origin))
        existed? (fn [id]
                   (let [rows (fn-versions id)]
                     (and (seq rows)
                          (every? #(and (= (:branch-id origin-version) (:branch-id %))
                                        (nil? (:deleted-at %)) (pos-int? (:change-revision %))) rows)
                          (some #(<= (:change-revision %) (:change-revision origin-version)) rows))))]
    (when (and declaring (empty? other-members) prior (empty? other-writers)
               (= declaring (:fn-id prior)) (pos-int? (:change-revision origin-version))
               (every? existed? (into [owner type-id] ancestor-ids))
               (not-any? (fn [ancestor]
                           (or (seq (bindings [ancestor destination]))
                               (seq (versions-by-slot [ancestor destination]))
                               (some #(= destination (:source-slot-id (fields (:slot-id %))))
                                     (by-owner ancestor)))) ancestor-ids)
               (= (vec (get binding-versions (:id prior)))
                  (vec (mapcat #(versions-by-slot [% operand]) ancestor-ids))))
      (paired-chain-origin topology binding-versions prior origin))))


(defn- erased-native-map-rename?
  [parent source type-id origin nominal-data]
  ;; The stored JSONB field represents the shipped dissoc signature's
  ;; polymorphic [:map a :any] operand.
  (let [removal (ids/fn-id "core.collections" :dissoc)]
    (and (= removal parent)
         (= (:id source) (ids/slot-id removal :map))
         (= (:type-fn-id source) (ids/primitive-fn-id :jsonb))
         (= type-id (:type-override-fn-id origin))
         (= [:map :keyword :any] (nominal-data type-id)))))


(defn- editor-origin
  "The editor copied requiredness from the native slot. Older editor
   writes could create the empty binding before publishing its new name.
   Preserve that interval and start the projection at membership birth."
  [{:keys [branches merge-branches fn-versions by-owner]} owner membership origin members writers]
  (let [id (:id owner)
        [definition & edits] (fn-versions id)
        [member & moves] members
        [writer & changes] writers
        branch (:branch-id member)
        root (get branches branch)
        events [definition writer member]]
    (when (and (= [membership] (by-owner id)) (= 0 (:position membership))
               (nil? (:input-default membership)) (nil? (:type-override-fn-id origin))
               (nil? (:lambda-params owner)) (nil? (:base-fn-id owner)))
      (cond
        (and (nil? definition) (empty? members) (empty? writers)) {}
        (and definition member writer (empty? edits) (empty? moves) (empty? changes)
             (uuid? branch) (contains? branches branch)
             (or (nil? root) (and (contains? branches root) (nil? (branches root))))
             (not-any? merge-branches [branch root])
             (= (:id origin) (:binding-id writer)) (= (:id membership) (:fn-slot-id member))
             (= id (:fn-id definition) (:fn-id writer) (:fn-id member))
             (= (:slot-id membership) (:slot-id member)) (= 0 (:position member))
             (nil? (:input-default member)) (= (:slot-id origin) (:slot-id writer))
             (rename-binding? nil writer)
             (every? #(and (uuid? (:id %)) (= branch (:branch-id %))
                           (inst? (:created-at %))
                           (not-any? % [:change-id :change-revision :deleted-at :merge-edge-id
                                        :merge-source-version-id :merge-selected-version-id])) events)
             (apply = (map (juxt :author-id :author-label) events))
             (apply = (map (comp class :created-at) events))
             (neg? (compare (:created-at definition) (:created-at writer)))
             (neg? (compare (:created-at writer) (:created-at member))))
        {:projection-birth member}))))


(defn- refined-record-pins
  "A branch-local lookup can repeatedly narrow the same record input.
   The public alias and the native argument must carry the same pin at
   every cut, including edits that restore the original record."
  [{:keys [branches merge-branches fn-versions by-owner]} nominal-data
   membership binding members versions]
  (let [owner (:fn-id binding)
        field-id (:slot-id membership)
        base (:type-override-fn-id binding)
        shape (nominal-data base)
        [birth & more] (fn-versions owner)
        [member & others] members
        branch (:branch-id member)
        valid? (fn [row]
                 (and (= branch (:branch-id row)) (uuid? (:id row)) (inst? (:created-at row))
                      (not-any? row [:change-id :change-revision :deleted-at :merge-edge-id
                                     :merge-source-version-id :merge-selected-version-id])))
        fits? (fn [{:keys [type-override-fn-id] :as row}]
                (let [narrow (nominal-data type-override-fn-id)]
                  (and (valid? row) (= owner (:fn-id row)) (= (:slot-id binding) (:slot-id row))
                       (= (:id binding) (:binding-id row)) (rename-binding? type-override-fn-id row)
                       (map? narrow) (= (set (keys shape)) (set (keys narrow)))
                       (types/subtype? narrow shape)
                       (not (neg? (compare (:created-at row) (:created-at member)))))))]
    (when (and (map? shape) (seq shape) (branches branch) (not (merge-branches branch))
               birth (empty? more) (valid? birth) member (empty? others) (valid? member)
               (= owner (:fn-id member)) (= field-id (:slot-id member))
               (= [membership] (by-owner owner))
               (not (pos? (compare (:created-at birth) (:created-at member))))
               (< 1 (count (set (map :type-override-fn-id versions))))
               (= (count versions) (count (set (map :created-at versions))))
               (every? fits? versions)
               (= base (:type-override-fn-id (first (sort-by :created-at versions)))))
      {:pin-history versions :pin-source binding})))


(defn- lookup-pins
  [{:keys [bindings versions-by-slot]} topology nominal-data membership origin members versions]
  (let [owner (:fn-id origin)
        field (:slot-id membership)
        lookup (ids/fn-id "core.collections" :get)]
    (when (and (= (:slot-id origin) (ids/slot-id lookup :coll))
               (not (bindings [owner field])) (not (versions-by-slot [owner field])))
      (refined-record-pins topology nominal-data membership origin members versions))))


(defn evidence
  "Certify expression-free renames with stable native-field history. A rename
   can continue a checked alias or its nominal refinement, pin an erased
   field, or inherit one callable pin through parents sharing a native field."
  [{:keys [slot binding fn-slot fn-version binding-version fn-slot-version branch branch-merge]}
   fns by-owner & [erased-aliases]]
  (let [fields (into {} (map (juxt :id identity)) slot)
        bindings (group-by (juxt :fn-id :slot-id) binding)
        binding-versions (group-by :binding-id binding-version)
        membership-versions (group-by :fn-slot-id fn-slot-version)
        topology {:fields fields :by-owner by-owner :fn-versions (group-by :fn-id fn-version)
                  :branches (into {} (map (juxt :id :base-branch-id)) branch)
                  :merge-branches (into #{} (mapcat (juxt :source-branch-id :target-branch-id)) branch-merge)}
        lineage {:branches (:branches topology) :merge-branches (:merge-branches topology)
                 :fns fns :by-owner by-owner :bindings bindings :fields fields
                 :versions-by-slot (group-by (juxt :fn-id :slot-id) binding-version)
                 :binding-versions binding-versions :fn-versions (:fn-versions topology)}
        any-id (ids/primitive-fn-id :any)
        primitives (into {} (map #(vector (ids/primitive-fn-id %) %)) [:any :text :bool :int :numeric :keyword :uuid :null :jsonb])
        nominal-data (nominal-data-type fns fields by-owner fn-version)]
    (checked-chains
      (into {}
            (keep (fn [{owner :fn-id alias-id :slot-id member-id :id :as membership}]
                    (let [{destination :source-slot-id type-id :type-fn-id name :name :as field} (get fields alias-id)
                          source (get fields destination)
                          owner-row (get fns owner)
                          [parent & others] (:parent-ids owner-row)
                          [origin & duplicate] (get bindings [owner destination])
                          native-parent? (empty? (:parent-ids (get fns parent)))
                          editor (when (and (true? (:required field)) (true? (:required source))
                                            native-parent? (empty? others) (get-in fns [parent :return-type-fn-id])
                                            (= type-id (:type-fn-id source)) (primitives type-id)
                                            (nil? (:source-slot-id source)) (nil? (:description field)))
                                   (editor-origin topology owner-row membership origin
                                                  (membership-versions member-id) (binding-versions (:id origin))))
                          ;; Fresh installs can stamp the new binding pin while
                          ;; retaining the published predecessor on the slot.
                          {:keys [physical binding-id binding-physical]} (get erased-aliases alias-id)
                          published-pin? (and native-parent? (uuid? binding-physical)
                                              (= any-id (:type-fn-id source))
                                              (= physical type-id)
                                              (= binding-id (:id origin))
                                              (= binding-physical (:type-override-fn-id origin)))
                          pin-type (if published-pin? binding-physical type-id)
                          inherited (when (and (or (seq others) (not native-parent?))
                                               (uuid? destination) (uuid? (:id origin)))
                                      (inherited-native-source lineage owner destination type-id origin))
                          callable-pin? (= :callable-pin inherited)
                          [prior & prior-tail] (get bindings [parent (:source-slot-id source)])
                          predecessor (when (and (not native-parent?) (:source-slot-id source) (empty? prior-tail))
                                        (paired-chain-origin topology binding-versions prior origin))
                          operand (:source-slot-id source)
                          refinement (fns type-id)
                          refined-predecessor (when (and (uuid? operand) (uuid? (:id origin)) (empty? others)
                                                         (= type-id (:type-override-fn-id origin))
                                                         (uuid? (:type-fn-id source))
                                                         (= (:base-fn-id refinement) (:type-fn-id source))
                                                         (nil? (:constraint refinement)) (nominal-data type-id))
                                                (inherited-refinement-predecessor lineage topology
                                                                                  owner origin destination operand type-id))]
                      (when (and (uuid? destination) (string? name) (uuid? parent) (or (empty? others) inherited)
                                 (not= (:name source) name)
                                 (or inherited (and native-parent? (nil? (:source-slot-id source))) predecessor refined-predecessor)
                                 (or callable-pin? (primitives type-id) (nominal-data type-id) (contains? erased-aliases alias-id))
                                 (or callable-pin? (= type-id (:type-fn-id source))
                                     refined-predecessor
                                     (and (uuid? type-id) (= type-id (get-in erased-aliases [alias-id :callable-pin])))
                                     (and (= any-id (:type-fn-id source))
                                          (= pin-type (:type-override-fn-id origin)))
                                     (and native-parent?
                                          (erased-native-map-rename? parent source type-id origin nominal-data))
                                     (and native-parent? (= type-id (:type-override-fn-id origin))
                                          (let [domain (or (primitives type-id) (nominal-data type-id))
                                                native (nominal-data (:type-fn-id source))]
                                            (and domain (types/union-type? native)
                                                 (= #{:null domain} (set (types/union-members native)))))))
                                 (or editor (false? (:required field))) (= alias-id (ids/slot-id owner name))
                                 (= member-id (ids/fn-slot-id owner alias-id))
                                 (= (:org-id owner-row) (:org-id origin) (:org-id membership) (:org-id field))
                                 (or inherited refined-predecessor (and (empty? (get bindings [parent destination]))
                                                                        (= 1 (count (filter #(= destination (:slot-id %)) (get by-owner parent))))))
                                 (= 1 (count (filter #(= destination (get-in fields [(:slot-id %) :source-slot-id]))
                                                     (get by-owner owner))))
                                 (uuid? (:id origin)) (empty? duplicate)
                                 (rename-binding? pin-type origin))
                        [(:id origin)
                         (let [code (when-not editor
                                      (history-issue pin-type membership origin membership-versions binding-versions topology))
                               pins (when (and (= :rename-binding-history-changed code)
                                               (= parent (ids/fn-id "core.collections" :get))
                                               (= type-id pin-type (:type-override-fn-id origin)))
                                      (lookup-pins lineage topology nominal-data membership origin
                                                   (membership-versions member-id) (binding-versions (:id origin))))]
                           (if (and code (not pins))
                             {:exception {:code code :entity :binding :id (:id origin)}}
                             (assoc (or pins editor) :alias-id alias-id :membership-id member-id
                                    :predecessor (when-let [prior (or refined-predecessor predecessor)] [prior destination]))))]))))
            fn-slot))))
