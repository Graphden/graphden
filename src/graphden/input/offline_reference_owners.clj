(ns graphden.input.offline-reference-owners
  "Restore the version-aware reference readers' captured owner indexes."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-borrowed-types :as borrowed]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-verified-aliases :as verified]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]))


(defn- crud
  [name]
  (ids/fn-id "web.crud" name))


(def ^:private index-owners
  (into #{} (map crud) [:ref-owner-bindings :ref-owner-list-items :resolver-owner-bindings]))


(defn- written-frame
  [graph [allocation slot target edge :as frame]]
  (let [row (lookups/closest-binding-for-slot allocation slot graph)]
    (if (= [target edge] ((juxt :ref-fn-id :id) row))
      (assoc frame 0 (:fn-id row))
      frame)))


(defn- readers
  [approved? graph owner writer]
  (let [{:keys [complete? readers-by-origin]} (routes/reference-reader-index graph owner writer {})
        captured (into #{} (comp (filter (fn [[origin]] (= (:id writer) (:binding-id origin))))
                                 (mapcat val)
                                 (map #(update % :callbacks (partial mapv (partial written-frame graph)))))
                       readers-by-origin)]
    (when (and complete? (seq captured) (every? #(approved? graph %) captured))
      captured)))


(defn- predicate-domain
  [{:keys [fns fields members]} predicate field]
  (let [descriptor (:input-type-fn-id (fns predicate))
        declaration (:constraint (fns descriptor))
        proposal (some #(when (= field (:field-id %)) %) (receipt/entries declaration))
        member (some #(when (= (:membership-id proposal) (:id %)) %) (members descriptor))]
    (when (and (= [:map :uuid :any] (:type proposal))
               (= (ids/primitive-fn-id :jsonb) (:type-id proposal) (:type-fn-id (fields field)))
               (= [descriptor field (:position proposal)] ((juxt :fn-id :slot-id :position) member)))
      {:type (:type proposal) :physical (:type-id proposal)})))


(defn- existing-owner-member
  [source {:keys [fns fields members by-id]} field]
  (let [owner (crud :_ref-owner-item-owner-live)
        input (:input-type-fn-id (fns owner))
        id (ids/binding-id owner field)
        original (some #(when (= id (:id %)) %) (:binding source))
        row (by-id id)
        member-id (ids/fn-slot-id input field)]
    (when (and (= [owner field (crud :_ref-owner-item-owner-fn-index)]
                  ((juxt :fn-id :slot-id :ref-fn-id) original))
               (= [owner [] [field] "ref" (:ref-fn-id original)]
                  ((juxt :fn-id :scope-path :target-path :expression-kind :ref-fn-id) row))
               (= "owner-index" (:name (fields field))))
      (some #(when (= [member-id input field] ((juxt :id :fn-id :slot-id) %)) %) (members input)))))


(defn replay
  "Recover the original index writer and its predicate reads across heirs."
  [source plan history trusted]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        writers (filterv #(and (pending (:id %)) (index-owners (:fn-id %)) (uuid? (:ref-fn-id %))) (:binding source))
        base (ordinary/index-target source plan)
        approved? (ordinary/unary-capture-reader)
        claims (ordinary/inherited-capture-claims source base history (partial readers approved?) writers)]
    (or (when (and (= index-owners (set (map :owner claims))) (every? some? claims))
          (let [domains (into {} (keep (fn [{:keys [member reads]}]
                                         (let [field (:slot-id member)
                                               predicates (into #{} (map #(get-in base [:by-id (peek (:scope-path %)) :ref-fn-id])) reads)]
                                           (when (= 1 (count predicates))
                                             (when-let [domain (predicate-domain base (first predicates) field)]
                                               [field domain])))))
                              claims)
                known (some #(existing-owner-member source base %) (keys domains))
                ids (into (if known #{(:id known)} #{}) (map (comp :id :member)) claims)]
            (when (and known (every? #(contains? domains (get-in % [:member :slot-id])) claims))
              (when-let [declared (ordinary/install-group source plan claims (constantly true))]
                (let [typed (borrowed/attach declared (filter #(ids (:id %)) (get-in declared [:additions :fn-slot])) domains)
                      target (ordinary/index-target source typed)]
                  (when (ordinary/verifies-inherited-values? base claims trusted target) typed))))))
        plan)))


(defn- stable-readers
  [{:keys [graph latest cuts]} stamp observe]
  (when (pos-int? (:change-revision stamp))
    (let [reader-rows (observe (graph latest))]
      (when (and (seq reader-rows)
                 (every? #(= reader-rows (observe (graph %))) (subseq cuts >= (:change-revision stamp) < latest)))
        reader-rows))))


(defn- read-address
  [list-uses {:keys [uses slot-id]}]
  (scoped/replay-address list-uses [uses [slot-id]]))


(defn- query-projection
  [kind owner source-field [scope path]]
  {:id (migration/derived-id kind owner scope path)
   :fn-id owner :scope-path scope :target-path path
   :expression-kind "projection" :value-present false
   :projection-path [source-field] :projection-scope-path []})


(defn- query-source
  [source plan {:keys [graph latest] :as history}]
  (let [[branch & siblings] (:branch source)]
    (when (and graph latest (uuid? (:id branch)) (empty? siblings) (nil? (:base-branch-id branch))
               (empty? (:branch-merge source)))
      (let [index (ordinary/index-target source plan)
            lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))]
        {:index index :history history :original (graph latest)
         :list-uses (scoped/list-uses source (:by-id index) lists (:id branch))
         :stamps {:branch (:id branch) :writers (group-by :binding-id (:binding-version source))
                  :functions (group-by :fn-id (:fn-version source))}}))))


(defn- target-readers
  [graph owner]
  (when (= #{:target-fn-id} (:accepted (surface/surface-names owner graph)))
    (let [reader-rows (set (:readers (routes/supplied-reader-ownership graph owner :target-fn-id)))
          absent (set (:readers (routes/absent-reader-ownership graph owner)))]
      (when (every? absent reader-rows) reader-rows))))


(defn- target-relays
  [{:keys [index list-uses history stamps]} owner root-read-addresses field]
  (let [positions (reduce (fn [out [scope path :as address]]
                            (reduce (fn [out size]
                                      (let [prefix (subvec scope 0 size)
                                            suffix (subvec scope size)
                                            callee (get-in index [:by-id (peek prefix) :ref-fn-id])]
                                        (if callee
                                          (update out [prefix callee] (fnil assoc {}) [suffix path] address)
                                          out)))
                                    out (range 1 (count scope))))
                          {} root-read-addresses)]
    (reduce-kv
      (fn [relays [prefix callee] reader-rows]
        (let [declaration (get-in index [:fns callee :input-type-fn-id])
              slots (get-in index [:members declaration])]
          (if (and (not= owner callee) (some #(= field (:slot-id %)) slots))
            (let [[stamp & later] (get-in stamps [:functions callee])
                  original (when (and (empty? later) (= (:branch stamps) (:branch-id stamp)) (nil? (:deleted-at stamp)))
                             (stable-readers history stamp #(target-readers % callee)))
                  expected (into #{} (map (partial read-address list-uses)) original)
                  existing (into #{} (keep (fn [{:keys [scope-path target-path] :as row}]
                                             (when (and (= ["projection" [] [field] false]
                                                           ((juxt :expression-kind :projection-scope-path :projection-path :value-present) row))
                                                        (not-any? some? (map row [:type-override-fn-id :resolver-fn-id :required :terminal])))
                                               [scope-path target-path])))
                                 (get-in index [:bindings callee]))]
              (if (and (seq original) (= (set (keys reader-rows)) expected existing))
                (reduce (fn [out address] (update out address (fnil conj []) [prefix [field]]))
                        relays (vals reader-rows))
                relays))
            relays)))
      {} positions)))


(defn- target-claim
  [{:keys [index list-uses history stamps] :as data} graph owner]
  (let [[stamp & later] (get-in stamps [:functions owner])
        descriptor (get-in index [:fns owner :input-type-fn-id])
        members (get-in index [:members descriptor])
        entries (filterv #(= :target-fn-id (:ext-name %)) (surface/surface-entries owner graph))
        where-field (:slot-id (first entries))
        children (get-in graph [:children-by-fn owner])
        target-field? #(= "target-fn-id" (get-in index [:fields (:slot-id %) :name]))
        [child-member & more] (into [] (comp (map #(get-in index [:fns % :input-type-fn-id]))
                                             (mapcat #(get-in index [:members %]))
                                             (filter target-field?)) children)
        field (:slot-id child-member)
        original-type (get-in index [:fields where-field :type-fn-id])
        physical (ids/primitive-fn-id :any)]
    (when (and stamp (empty? later) (= (:branch stamps) (:branch-id stamp)) (nil? (:deleted-at stamp))
               (uuid? descriptor) (= 1 (count entries)) (uuid? field) (empty? more)
               (= "target-fn-id" (get-in index [:fields where-field :name]))
               (= [:union :null :uuid] (get-in index [:fns original-type :constraint]))
               (= physical (get-in index [:fields field :type-fn-id]))
               (false? (get-in index [:fields field :required])) (nil? (:input-default child-member))
               (not-any? target-field? members))
      (when-let [reader-rows (stable-readers history stamp #(target-readers % owner))]
        (let [addresses (into #{} (map (partial read-address list-uses)) reader-rows)
              relay (target-relays data owner addresses where-field)
              destinations (into #{} (map (fn [address]
                                            (or (first (sort-by (comp count first) (relay address))) address)))
                                 addresses)]
          {:owner owner :stamp stamp :name "target-fn-id"
           :child-member child-member :physical physical
           :member {:id (ids/fn-slot-id descriptor field) :fn-id descriptor :slot-id field
                    :input-default {:value nil}}
           :position (inc (reduce max -1 (keep :position members)))
           :reads (mapv (partial query-projection :archived-reference-query-target owner field)
                        (sort destinations))})))))


(defn- default-target-members
  [index plan claims]
  (let [children (mapv :child-member claims)
        versions (group-by :fn-slot-id (get-in plan [:additions :fn-slot-version]))
        members (into {} (map (juxt :id identity)) (get-in plan [:additions :fn-slot]))
        physical-fields (into {} (map (fn [{:keys [physical member]}]
                                        [(:slot-id member) {:type [:union :null :uuid] :physical physical}]))
                              claims)
        child-ids (set (map :id children))
        typed-ids (into child-ids (map (comp :id :member)) claims)
        stamp-keys [:branch-id :change-id :change-revision]
        copy-keys [:fn-id :slot-id :position :input-default]
        default-nil (fn [key rows]
                      (mapv #(if (child-ids (key %)) (assoc % :input-default {:value nil}) %) rows))]
    (when (every? (fn [{:keys [child-member stamp]}]
                    (let [id (:id child-member)
                          [version & later] (versions id)
                          input (:fn-id child-member)
                          existing (receipt/entries (get-in index [:fns input :constraint]))]
                      (and (= child-member (members id)) version (empty? later) (nil? (:deleted-at version))
                           (= (mapv stamp stamp-keys) (mapv version stamp-keys))
                           (= (mapv child-member copy-keys) (mapv version copy-keys))
                           (not-any? #(= (:slot-id child-member) (:field-id %)) existing))))
                  claims)
      (borrowed/attach
        (-> plan
            (update-in [:additions :fn-slot] (partial default-nil :id))
            (update-in [:additions :fn-slot-version] (partial default-nil :fn-slot-id)))
        (filter #(typed-ids (:id %)) (vals members)) physical-fields))))


(defn- owner-id-query-read
  [{:keys [index list-uses history stamps]} original owner]
  (let [field (ids/slot-id (crud :_owner-fn-ids-empty?) :owner-fn-ids)
        edge (get-in original [:binding-by-fn-slot [owner field]])
        stamp (ordinary/archived-writer-stamp stamps edge)
        observe (fn [graph]
                  (let [current (get-in graph [:binding-by-fn-slot [owner field]])
                        {:keys [complete? readers-by-origin]} (routes/reference-reader-index graph owner current {})]
                    (when (and (= (:id edge) (:id current)) complete?)
                      (into #{} (comp (filter (fn [[origin]] (= (:id edge) (:binding-id origin))))
                                      (mapcat val)
                                      (filter (fn [{:keys [slot-id callbacks]}]
                                                (and (empty? callbacks) (not= field slot-id)
                                                     (= "owner-fn-ids" (get-in index [:fields slot-id :name]))))))
                            readers-by-origin))))]
    (when-let [[reader & others] (seq (stable-readers history stamp observe))]
      (when (empty? others)
        [stamp (query-projection :archived-reference-query-owner-ids owner field (read-address list-uses reader))]))))


(defn replay-query-owner-ids
  "Pass the original calculated owner IDs to the version-aware identity query."
  [source plan history]
  (or (when-let [{:keys [index original] :as data} (query-source source plan history)]
        (let [reads (mapv (partial owner-id-query-read data original)
                          (map crud [:_ref-owner-bind-owner-index :_resolver-owner-bind-owner-index
                                     :_ref-owner-item-owner-fn-index]))]
          (when (every? some? reads)
            (reduce (fn [out [stamp row]]
                      (let [added (ordinary/append-archived-projection out index stamp row)]
                        (if (identical? added out) (reduced nil) added)))
                    plan reads))))
      plan))


(defn- checked-target?
  [index trusted owner]
  (try
    (let [{:keys [analysis]} (compile/compile-stored (view/collect-frozen owner index) owner trusted)]
      (= [[:target-fn-id false [:union :null :uuid]]]
         (mapv (juxt :name :required :type) (get-in analysis [:public-input :root :fields]))))
    (catch clojure.lang.ExceptionInfo error
      (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
        false
        (throw error)))))


(defn replay-query-targets
  "Recover the original optional target for all three versioned reverse queries."
  [source plan history trusted]
  (or (when-let [{:keys [index original] :as data} (query-source source plan history)]
        (let [claims (mapv (partial target-claim data original) (sort index-owners))]
          (when (every? some? claims)
            (when-let [declared (ordinary/install-group source plan claims (constantly true))]
              (when-let [typed (default-target-members index declared claims)]
                (when (every? (partial checked-target? (ordinary/index-target source typed) trusted) index-owners)
                  typed))))))
      plan))


(defn- inherited-target
  [{:keys [index original stamps history list-uses]} owner]
  (let [[parent & more] (get-in original [:fn-map owner :parent-ids])
        [input-alias & others] (seq (verified/aliases original owner))
        field (:slot-id input-alias)
        source (get-in index [:fields field :source-slot-id])
        row (get-in original [:binding-by-fn-slot [owner source]])
        emitted (get-in index [:by-id (:id row)])
        stamp (when row (ordinary/archived-writer-stamp stamps row))]
    (when (and (index-owners parent) (empty? more) (empty? others) (= owner (:fn-id input-alias))
               (empty? (get-in original [:children-by-fn owner])) stamp
               (= "target-fn-id" (get-in index [:fields source :name]))
               (= "fn-id" (get-in index [:fields field :name]))
               (= (:type-override-fn-id row) (get-in index [:fields field :type-fn-id]) (:type-override-fn-id emitted))
               (= [owner [] [source] false nil nil]
                  (mapv emitted [:fn-id :scope-path :target-path :value-present :ref-fn-id :expression-kind])))
      (let [observed (stable-readers history stamp
                                     (fn [g]
                                       (let [sites (target-readers g owner)]
                                         (when (and (= sites (target-readers g parent))
                                                    (= #{input-alias} (verified/aliases g owner))
                                                    (= [parent] (get-in g [:fn-map owner :parent-ids])))
                                           sites))))
            installed (into #{} (for [r (get-in index [:bindings parent])
                                      :when (and (= "projection" (:expression-kind r)) (= [] (:projection-scope-path r))
                                                 (= [source] (:projection-path r)))]
                                  [(:scope-path r) (:target-path r)]))]
        (when (and (seq observed)
                   (= installed (into #{} (map #(paths/alias-source index (read-address list-uses %))) observed)))
          {:owner owner :writer (:id row) :stamp stamp :membership (:id input-alias)
           :projection (query-projection :archived-query-alias owner source [[] [field]])})))))


(defn replay-inherited-targets
  "An inherited reverse query can retain its original public target name
   even when a child declares another local name for that same input."
  [source plan {:keys [cuts] :as history} with-original trusted]
  (let [pending (group-by :code (:exceptions plan))
        owners (into #{} (map :id) (:rename-projection-required pending))
        writers (into #{} (map :id) (:cross-reference-input pending))
        ids (sort (into #{} (keep #(when (and (writers (:id %)) (owners (:fn-id %))) (:fn-id %))) (:binding source)))]
    (or
      (when (seq ids)
        (try
          (when-let [{:keys [index] :as data} (query-source source plan history)]
            (let [claims (with-original #(into [] (keep (partial inherited-target data)) ids))
                  candidate (reduce (fn [p {:keys [stamp projection]}]
                                      (ordinary/append-archived-projection p index stamp projection)) plan claims)]
              (when (seq claims)
                (let [after (revisions/structured-target-at source candidate)
                      solved (into #{} (mapcat (fn [{:keys [owner writer]}]
                                                 [[:rename-projection-required owner] [:cross-reference-input writer]])) claims)]
                  (when (and (every? #(contains? cuts (get-in % [:stamp :change-revision])) claims)
                             (every? (fn [cut]
                                       (let [active (filter #(<= (get-in % [:stamp :change-revision]) cut) claims)]
                                         (or (empty? active)
                                             (let [idx (ordinary/index-target (after cut) {})]
                                               (every? (fn [{:keys [owner projection]}]
                                                         (and (= projection (dissoc (get-in idx [:by-id (:id projection)]) :author-id :author-label))
                                                              (checked-target? idx trusted owner))) active)))))
                                     cuts))
                    (-> candidate
                        (update-in [:mapping :proved-rename-memberships] (fnil into #{}) (map :membership claims))
                        (update :exceptions #(filterv (fn [e] (not (solved ((juxt :code :id) e)))) %))))))))
          (catch clojure.lang.ExceptionInfo error
            (when-not (or (= ::paths/unsupported (:type (ex-data error)))
                          (= "graphden.input.source-env-routes" (some-> error ex-data :type namespace)))
              (throw error)))))
      plan)))
