(ns graphden.input.offline-borrowed-types
  "Reuse the precise type of an original public field where a proven capture
   introduces that same field as an implicit input."
  (:require
    [graphden.input.migration :as migration]
    [graphden.packages.records.field-history :as history]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]))


(defn- membership-birth
  [row versions branch]
  (let [field-keys [:fn-id :slot-id :position :input-default]]
    (when (and (seq versions)
               (every? #(and (= branch (:branch-id %)) (uuid? (:change-id %))
                             (pos-int? (:change-revision %)) (nil? (:deleted-at %))
                             (= (mapv row field-keys) (mapv % field-keys))) versions))
      (apply min (map :change-revision versions)))))


(defn- field-proof
  [domains members input-id histories branch {:keys [field-id type-id membership-id position type]}]
  (let [{:keys [canonical? membership row] :as domain} (get domains field-id)
        copy (members membership-id)
        owner (:fn-id membership)
        revision (history/resolve-token type)
        default (:input-default copy)
        revised? (and revision (:restore-from-original? revision)
                      (= field-id (:id revision) (history/revision-id row))
                      (= (:before revision) (:type domain)) (= (:before-id revision) type-id)
                      (= (:before-required revision) (:required row))
                      (false? (get revision :after-required (:required row)))
                      (= {:value nil} default) (:default-nil? revision)
                      (nil? (:input-default membership)))
        erased? (and (= type (:type domain)) (= (ids/primitive-fn-id :any) type-id) (nil? default))]
    (when (and canonical? (= type-id (:type-id domain)) (or erased? revised?)
               (uuid? (:source-slot-id row)) (= field-id (:slot-id copy))
               (= position (:position copy) (:position membership))
               (= input-id (:id (migration/input-type-record {:id owner})))
               (= membership-id (migration/derived-id :membership owner (:id membership))))
      (when-let [birth (membership-birth membership (histories (:id membership)) branch)]
        [field-id (cond-> {:type type :birth birth}
                    revised? (assoc :physical type-id :input-default default))]))))


(defn verified
  "Find stable, precisely typed source memberships and their first revision."
  [source plan domains]
  (let [[branch & other-branches] (:branch source)]
    (when (and (seq domains) (uuid? (:id branch)) (empty? other-branches)
               (nil? (:base-branch-id branch)) (empty? (:branch-merge source)))
      (let [histories (group-by :fn-slot-id (:fn-slot-version source))
            versions (group-by :fn-id (get-in plan [:additions :fn-version]))
            slots (group-by :fn-id (get-in plan [:additions :fn-slot]))]
        (into {}
              (mapcat (fn [{:keys [id constraint]}]
                        (when (and (receipt/receipt? constraint) (seq (versions id))
                                   (every? #(= constraint (:constraint %)) (versions id)))
                          (let [members (into {} (map (juxt :id identity)) (slots id))]
                            (keep (partial field-proof domains members id histories (:id branch))
                                  (receipt/entries constraint))))))
              (get-in plan [:additions :fn]))))))


(def ^:private identity-fn (ids/fn-id "core.logic" :const))
(def ^:private identity-port (ids/slot-id identity-fn :value))
(def ^:private sequence-id (ids/primitive-fn-id :sequence))
(def ^:private erased-id (ids/primitive-fn-id :any))


(defn- same-birth?
  [stamp versions row columns]
  (let [[version & later] versions]
    (and version (empty? later) (nil? (:deleted-at version))
         (not-any? version [:merge-edge-id :merge-source-version-id :merge-selected-version-id])
         (= stamp (mapv version [:branch-id :change-id :change-revision]))
         (migration/same-edn? (mapv row columns) (mapv version columns)))))


(defn- earlier-identity?
  "The native identity and its sole member can predate revision numbers.
   Compare each actual timestamp with the writer, never invent a revision."
  [native-stamp native member writer]
  (let [cut (:created-at writer)]
    (and (nil? (second native-stamp)) (nil? (last native-stamp))
         (inst? cut)
         (every? (fn [event]
                   (let [at (:created-at event)]
                     (and (uuid? (:id event)) (= (class cut) (class at)) (neg? (compare at cut)))))
                 [native member]))))


(defn- nullable-list-proof
  "A unary binding copies its optional list parameter through a direct const
   alias. Its shared cell can contain nil before the nested consumer reads it."
  [{:keys [branch functions fn-versions bindings-by-owner binding-versions memberships
           member-versions descriptor-versions emitted]} domains bindings {:keys [writer additions]}]
  (let [{owner :fn-id callee :ref-fn-id slot :slot-id :as source} (bindings writer)
        {:keys [canonical? type row membership]} (domains slot)
        [input-alias & extra] (bindings-by-owner callee)
        [member & others] (memberships callee)
        original (functions callee)
        native (functions identity-fn)
        native-history (fn-versions identity-fn)
        native-stamp (when-let [event (first native-history)] (mapv event [:branch-id :change-id :change-revision]))
        [native-member & extra-native] (memberships identity-fn)
        parent (functions owner)
        [hidden] (:fn-slot additions)
        ;; The initializer can read the original argument before the shared
        ;; value exists. Its own scoped port stays distinct from consumers.
        argument-id (migration/derived-id :lexical-read writer [writer] [slot])
        {arguments true consumers false} (group-by #(= argument-id (:id %)) (:input-binding additions))
        stamp (when-let [version (first (binding-versions writer))]
                (mapv version [:branch-id :change-id :change-revision]))
        call (emitted writer)
        port (emitted (:id input-alias))
        columns [:fn-id :slot-id :ref-fn-id :value-present :value :type-override-fn-id
                 :resolver-fn-id :required :terminal :list-append :list-closed]
        fn-columns [:lambda-params :return-type-fn-id :base-fn-id :element-fn-id :constraint :expects-effects]]
    (when (and canonical? (string? (:name row)) (= [:list :any] type) (= identity-port (:source-slot-id row))
               (= sequence-id (:type-fn-id row)) (false? (:required row))
               (= slot (:id row) (ids/slot-id callee (:name row)))
               (contains? #{[(keyword (:name row))] [(:name row)]} (:lambda-params parent))
               (= [identity-fn] (:parent-ids original)) (nil? (:lambda-params original))
               (not-any? original [:return-type-fn-id :base-fn-id :element-fn-id :constraint])
               (or (nil? (:expects-effects original)) (= [] (:expects-effects original)))
               (apply = (map :org-id [source row original parent input-alias member]))
               (not-any? source [:type-override-fn-id :resolver-fn-id :value-present :value :required :terminal :list-append :list-closed])
               (= writer (ids/binding-id owner slot)) (empty? extra) (empty? others) (= membership member)
               member input-alias
               (= [callee slot nil] (mapv member [:fn-id :slot-id :input-default]))
               (= (:id member) (ids/fn-slot-id callee slot))
               (= (:id input-alias) (ids/binding-id callee identity-port))
               (= [callee identity-port sequence-id] (mapv input-alias [:fn-id :slot-id :type-override-fn-id]))
               (not-any? input-alias [:ref-fn-id :resolver-fn-id :value-present :value :required :terminal :list-append :list-closed])
               call port
               (not-any? call [:type-override-fn-id :resolver-fn-id :terminal :value-present])
               (not-any? port [:resolver-fn-id :terminal :value-present])
               (= [owner [] [slot] "ref" callee] (mapv call [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
               (= [callee [] [identity-port] "projection" [] [slot] sequence-id]
                  (mapv port [:fn-id :scope-path :target-path :expression-kind :projection-scope-path :projection-path :type-override-fn-id]))
               (= (migration/derived-id :lexical-field writer) (:slot-id hidden))
               (= (:id (migration/input-type-record {:id owner})) (:fn-id hidden))
               (or (empty? arguments)
                   (and (= 1 (count arguments))
                        (= {:id argument-id :fn-id owner :scope-path [writer] :target-path [slot]
                            :expression-kind "projection" :projection-scope-path [] :projection-path [slot]
                            :value-present false}
                           (dissoc (first arguments) :org-id))
                        (= (:org-id source) (:org-id (first arguments)))))
               (seq consumers)
               (every? #(and (= [owner "projection" [slot] [] [(:slot-id hidden)]]
                                (mapv % [:fn-id :expression-kind :target-path :projection-scope-path :projection-path]))
                             (= callee (:ref-fn-id (emitted (peek (:scope-path %))))))
                       consumers)
               (= branch (first stamp)) (uuid? (second stamp)) (pos-int? (last stamp))
               (same-birth? stamp (binding-versions writer) source columns)
               (same-birth? stamp (binding-versions (:id input-alias)) input-alias columns)
               (same-birth? stamp (member-versions (:id member)) member [:fn-id :slot-id :position :input-default])
               (same-birth? stamp (fn-versions callee) original fn-columns)
               (same-birth? stamp (fn-versions owner) parent fn-columns)
               (same-birth? stamp (descriptor-versions (:fn-id hidden)) {} [])
               (= "const" (:name native)) (empty? (:parent-ids native)) (empty? (bindings-by-owner identity-fn))
               (= erased-id (:return-type-fn-id native)) (nil? (:base-fn-id native)) (nil? (:lambda-params native))
               (nil? (:expects-effects native)) (empty? extra-native) (= identity-port (:slot-id native-member))
               (= (:id native-member) (ids/fn-slot-id identity-fn identity-port)) (nil? (:input-default native-member))
               (= branch (first native-stamp))
               (or (and (uuid? (second native-stamp)) (pos-int? (last native-stamp))
                        (<= (last native-stamp) (last stamp)))
                   (earlier-identity? native-stamp (first native-history)
                                      (first (member-versions (:id native-member)))
                                      (first (binding-versions writer))))
               (same-birth? native-stamp native-history native fn-columns)
               (same-birth? native-stamp (member-versions (:id native-member))
                            native-member [:fn-id :slot-id :position :input-default]))
      {:type [:union :null type] :physical erased-id})))


(defn nullable-shared-lists
  "Recover the nullable list domain of hidden cells backed by archived optional identity aliases."
  [source plan domains bindings versions generated]
  (let [candidate? #(let [slot (:slot-id (bindings (:writer %))) d (get domains slot)]
                      (and (= [:list :any] (:type d)) (= identity-port (get-in d [:row :source-slot-id]))))
        candidates (filter candidate? generated)
        [branch & more] (filter #(nil? (:base-branch-id %)) (:branch source))]
    (when (and (seq candidates) (uuid? (:id branch)) (empty? more) (empty? (:branch-merge source))
               (every? #(or (= branch %) (= (:id branch) (:base-branch-id %))) (:branch source))
               (not-any? #(= identity-fn (:fn-id %)) (:binding-version source))
               (every? #(or (not= identity-fn (:fn-id %))
                            (= (:fn-slot-id %) (ids/fn-slot-id identity-fn identity-port)))
                       (:fn-slot-version source)))
      (let [context {:branch (:id branch) :functions (into {} (map (juxt :id identity)) (:fn source))
                     :fn-versions (group-by :fn-id (:fn-version source))
                     :bindings-by-owner (group-by :fn-id (:binding source)) :binding-versions versions
                     :memberships (group-by :fn-id (:fn-slot source)) :member-versions (group-by :fn-slot-id (:fn-slot-version source))
                     :descriptor-versions (group-by :fn-id (get-in plan [:additions :fn-version]))
                     :emitted (into {} (map (juxt :id identity)) (get-in plan [:additions :input-binding]))}]
        (into {} (keep (fn [item]
                         (when-let [proof (nullable-list-proof context domains bindings item)]
                           [(get-in item [:additions :slot 0 :id]) proof]))) candidates)))))


(defn attach
  "Stamp each borrowed input's exact membership, physical FK and copied type
   into the current input descriptor and its snapshots."
  [plan members proofs]
  (let [entries (group-by :fn-id (filter #(contains? proofs (:slot-id %)) members))]
    (if (empty? entries)
      plan
      (let [records (update-vals entries
                                 (fn [rows]
                                   (mapv (fn [{:keys [id slot-id position]}]
                                           (let [{:keys [physical type]} (proofs slot-id)]
                                             [(str slot-id) (str (or physical (ids/primitive-fn-id :any))) (str id)
                                              position type]))
                                         (sort-by :position rows))))
            revise (fn [id-key rows]
                     (mapv (fn [row]
                             (if-let [added (records (id-key row))]
                               (update row :constraint #(update (or % [receipt/tag []]) 1 into added))
                               row)) rows))]
        (-> plan
            (update-in [:additions :fn] (partial revise :id))
            (update-in [:additions :fn-version] (partial revise :fn-id)))))))


(defn- dictionary-proof
  [{:keys [bindings by-id members fns fields]} owner writer]
  (let [field (migration/derived-id :lexical-field (:id writer))
        input (:input-type-fn-id (fns owner))
        [member & others] (filter #(= field (:slot-id %)) (members input))
        producer (:ref-fn-id writer)
        [value & extra] (bindings producer)
        [input-read & more] (filter #(= [field] (:projection-path %)) (bindings owner))
        target (:ref-fn-id (by-id (peek (:scope-path input-read))))
        record (:input-type-fn-id (fns target))
        slot (first (:target-path input-read))
        physical (ids/primitive-fn-id :jsonb)]
    (when (and member (empty? others) (empty? more) (empty? extra)
               (= (:id member) (migration/derived-id :lexical-member (:id writer)))
               (= ["ref" [] [field] nil] (mapv writer [:expression-kind :scope-path :target-path :type-override-fn-id]))
               (= [identity-fn] (:parent-ids (fns producer)))
               (= erased-id (:return-type-fn-id (fns producer)))
               (= ["ref" [] [identity-port]] (mapv value [:expression-kind :scope-path :target-path]))
               (= [(ids/fn-id "core.collections" :zipmap)] (:parent-ids (fns (:ref-fn-id value))))
               (= physical (:type-fn-id (fields field)) (:type-fn-id (fields slot)))
               (= ["projection" [] [slot]] (mapv input-read [:expression-kind :projection-scope-path :target-path]))
               (nil? (:constraint (fns input)))
               (some (fn [{:keys [field-id type-id membership-id position type]}]
                       (and (= [slot physical [:map :text :any]] [field-id type-id type])
                            (some #(= [membership-id slot position] (mapv % [:id :slot-id :position])) (members record))))
                     (receipt/entries (:constraint (fns record)))))
      [field {:physical physical :type [:map :text :any]}])))


(defn closed-dictionaries
  "A closed const over zipmap retains its sole consumer's checked key domain.
   Only the generated lexical member changes. Keep the physical JSON type."
  [index owner]
  (into {} (keep #(when (:ref-fn-id %) (dictionary-proof index owner %))) (get-in index [:bindings owner])))
