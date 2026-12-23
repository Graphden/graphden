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
            installed (set (for [r (get-in index [:bindings parent])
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


(defn- installed-step
  [{:keys [root projected target origins]} id]
  (let [row (get-in target [:by-id id])
        stamp (revisions/historical-event root (projected id))
        fields [:fn-id :scope-path :target-path :expression-kind :value :ref-fn-id :projection-path :projection-scope-path]]
    (paths/prove! (and row stamp (= id (origins [[(:fn-id row) (:scope-path row)] (:target-path row)]))
                       (migration/same-edn? (mapv row fields) (mapv stamp fields))))
    stamp))


(defn- declared-target
  [target owner field]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        members (get-in target [:members input])]
    (paths/prove! (and input (not-any? #(= field (:slot-id %)) members)))
    {:fn-id input :slot-id field :id (ids/fn-slot-id input field)
     :position (inc (reduce max -1 (keep :position members))) :input-default {:value nil}}))


(defn- query-site
  "The original where constructor used assoc-empty with a fixed key. Its
   native value port accepted the same argument as the equality predicate.
   Keep the standalone typed helper intact and bind this use at the query."
  [{:keys [target] :as ctx} field [edge slot]]
  (let [row (get-in target [:by-id edge])
        query (:fn-id row)
        builder (:ref-fn-id row)
        parent (ids/fn-id "core.collections" :assoc-empty)
        base (ids/fn-id "core.collections" :assoc)
        storage (ids/fn-id "storage.pg" :storage-query-identities)
        value (ids/slot-id base :value)
        parts (get-in target [:bindings builder])
        key-row (paths/one (filter :value-present parts))
        projection (paths/one (filter :projection-path parts))
        label (paths/one (filter #(= [edge] (:scope-path %)) (get-in target [:bindings query])))
        stamp (installed-step ctx edge)
        key-stamp (installed-step ctx (:id key-row))
        alias-stamp (installed-step ctx (:id projection))
        member (declared-target target query field)
        constant (assoc key-row :id (migration/derived-id :query-where-key edge (:id key-row))
                        :fn-id query :scope-path [edge])]
    (paths/prove!
      (and (= [storage] (get-in target [:fns query :parent-ids]))
           (= [(ids/slot-id storage :where)] (:target-path row)) (= [] (:scope-path row))
           (= [parent] (get-in target [:fns builder :parent-ids]))
           (= [base] (get-in target [:fns parent :parent-ids]))
           (= 2 (count parts))
           (= [(ids/slot-id base :key)] (:target-path key-row))
           (= "value" (:expression-kind key-row)) (keyword? (:value key-row))
           (= [value] (:target-path projection)) (= "projection" (:expression-kind projection))
           (= [] (:scope-path projection) (:scope-path key-row) (:projection-scope-path projection))
           (= [slot] (:projection-path projection) (:target-path label))
           (= "target-fn-id" (:public-name label) (get-in target [:fields slot :name]))
           (:public-root label) (nil? (:expression-kind label))
           (= (ids/fn-id "core.refinements" :nullable-uuid)
              (:type-override-fn-id projection) (get-in target [:fields slot :type-fn-id]))
           (= (ids/primitive-fn-id :any) (get-in target [:fields value :type-fn-id]))
           (= (:created-at stamp) (:created-at alias-stamp) (:created-at key-stamp))
           (not (get-in target [:by-id (:id constant)]))))
    {:edge edge :slot slot :field field :label (:id label) :builder builder
     :frame {:owner query :input (:fn-id member) :members [member] :events [stamp]
             :steps {edge stamp} :routes [constant]
             :edits {edge {:ref-fn-id parent}
                     (:id label) {:expression-kind "projection" :public-name nil :public-root nil
                                  :target-path [value] :projection-scope-path [] :projection-path [field]}}}}))


(defn- query-address
  [sites [via path :as address]]
  (if-let [{:keys [slot field]} (sites (peek via))]
    (do (paths/prove! (= [slot] path))
        [(pop via) [field]])
    address))


(defn- query-edit
  [sites {:keys [scope-path target-path projection-scope-path projection-path]}]
  (let [[scope target] (query-address sites [scope-path target-path])
        [prefix source] (query-address sites [projection-scope-path projection-path])]
    (cond-> {}
      (not= scope scope-path) (assoc :scope-path scope :target-path target)
      (not= prefix projection-scope-path) (assoc :projection-scope-path prefix :projection-path source))))


(defn- installed-query-reads
  [{:keys [graph list-paths target timeline] :as ctx} changes owner]
  (let [read-at (fn [g] (set (map (partial read-address @list-paths) (target-readers g owner))))
        reads (read-at graph)
        physical #(get-in target [:fields (first (second %)) :type-fn-id])
        untyped? #(= (ids/primitive-fn-id :any) (physical %))
        field (paths/one (set (map (comp first second) (filter untyped? reads))))
        pairs (set (map (fn [[via [slot]]] [(peek via) slot]) (remove untyped? reads)))
        steps (into {} (map (fn [id] [id (installed-step ctx id)])) (set (mapcat first reads)))
        stamp (last (sort-by (juxt :created-at :id) (vals steps)))
        {:keys [cuts graph]} @timeline
        start (:created-at stamp)
        prior (first (rsubseq cuts < start))]
    (paths/prove! (and (seq pairs) (= "target-fn-id" (get-in target [:fields field :name]))
                       (false? (get-in target [:fields field :required]))
                       (cuts start) prior (empty? (read-at (graph prior)))
                       (every? #(= reads (read-at (graph %))) (conj (subseq changes >= start) start))))
    {:owner owner :reads reads :pairs pairs :stamp stamp :field field}))


(defn- index-frame
  [{:keys [target]} sites frames {:keys [owner field reads stamp]}]
  (let [frame (frames owner)
        member (declared-target target owner field)
        position (inc (reduce max (:position member) (keep :position (:members frame))))
        routes (mapv (partial query-projection :installed-reference-target owner field)
                     (sort (map (partial query-address sites) reads)))]
    (paths/prove! (and frame (seq (:routes frame)) (empty? (:edits frame))
                       (= (count routes) (count (set (map :scope-path routes))))
                       (not-any? #(get-in target [:by-id (:id %)]) routes)))
    (-> frame
        (update :members conj (assoc member :position position))
        (update :routes into routes)
        (assoc-in [:births field] stamp)
        (update :adapter-stamps merge (zipmap (map :id routes) (repeat stamp))))))


(defn installed-queries
  "Recover the complete family of reverse indexes. Redirect both ends of
   existing sibling projections, including archived list operands."
  [{:keys [target graph original installed timeline] :as ctx} frames closure]
  (try
    (let [owners (get-in graph [:children-by-fn (crud :owner-live-fn-index)])
          claims (mapv (partial installed-query-reads ctx (revisions/closure-cuts ctx closure)) (sort owners))
          pairs (set (for [{:keys [field pairs]} claims pair pairs] [field pair]))
          sites (into {} (map (fn [[field pair]] [(first pair) (query-site ctx field pair)])) pairs)
          labels (set (map :label (vals sites)))
          updates (for [{:keys [id fn-id] :as row} (vals (:by-id target))
                        :when (and (not (labels id))
                                   (or (sites (peek (:scope-path row))) (sites (peek (:projection-scope-path row)))))]
                    (do (installed-step ctx id) [fn-id id (query-edit sites row)]))
          edits (for [[owner rows] (sort-by key (group-by first updates))]
                  {:owner owner :edits (into {} (map (fn [[_ id edit]] [id edit])) rows)})
          affected (into (set owners) (concat (map first updates) (map :builder (vals sites))
                                              (map #(get-in % [:frame :owner]) (vals sites))))
          indexes (mapv (partial index-frame ctx sites frames) claims)]
      (paths/prove! (and (seq indexes) (= (count sites) (count pairs))
                         (every? #(and ((:root-only? @timeline) %) (installed %)
                                       (migration/same-edn? (installed %) (original %))) affected)))
      {:owners (set owners) :affected affected
       :support (into (into indexes edits) (map (comp :frame sites)) (sort (keys sites)))})
    (catch clojure.lang.ExceptionInfo error
      (when-not (= ::paths/unsupported (:type (ex-data error))) (throw error)))))


(def installed-filters
  "Reverse-reference filters, including the intermediate live binding filter."
  (conj index-owners (crud :_ref-owner-item-owner-live)))


(defn- filter-address
  "Stop at the first public target on this route. A repeated query under
   an index must receive one argument through the index, not per leaf."
  [{:keys [by-id members fns]} filters field [via path :as original]]
  (or (some (fn [n]
              (let [callee (:ref-fn-id (by-id (nth via n)))
                    input (:input-type-fn-id (fns callee))]
                (when (or (= field (filters callee))
                          (some #(and (= field (:slot-id %)) (= {:value nil} (:input-default %))) (members input)))
                  [(subvec via 0 (inc n)) [field]])))
            (range (count via)))
      (do (paths/prove! (= [field] path)) original)))


(defn- installed-filter
  [{:keys [target]} filters frames {:keys [owner field reads stamp]}]
  (let [{:keys [members routes constraint] :as frame} (frames owner)
        index (paths/one (remove #(= field (:slot-id %)) members))
        member (assoc (declared-target target owner field) :position (inc (:position index)))
        borrowed (filter #(= field (:field-id %)) (receipt/entries constraint))
        retained (filterv #(not= [field] (:projection-path %)) routes)
        destinations (set (map (partial filter-address target filters field) reads))
        target-routes (mapv (partial query-projection :installed-reference-filter owner field) (sort destinations))]
    (paths/prove!
      (and (seq target-routes) (= [(ids/fn-id "core.hof" :filter)] (get-in target [:fns owner :parent-ids]))
           (= 2 (count constraint))
           (if (index-owners owner)
             (and (= [member] (filter #(= field (:slot-id %)) members))
                  (= [[:union :null :uuid]] (map :type borrowed))
                  (= [(:id member)] (map :membership-id borrowed)))
             (and (= 1 (count members)) (empty? borrowed)))
           (every? #(= [(:slot-id index)] (:projection-path %)) retained)
           (not-any? #(get-in target [:by-id (:id %)]) target-routes)))
    ;; Retain the checked index type. The installed query passes the raw
    ;; argument to assoc-empty, so it has no borrowed UUID declaration.
    (-> frame
        (assoc :members [index member] :routes (into retained target-routes))
        (update-in [:constraint 1] #(filterv (fn [entry] (not= (str field) (first entry))) %))
        (assoc-in [:births field] stamp)
        (update :adapter-stamps merge (zipmap (map :id target-routes) (repeat stamp))))))


(defn installed-filter-frames
  "Collect the archived target readers again after installing the index
   inputs. All four filters must agree with the installed declarations."
  [{:keys [timeline installed original] :as ctx} frames closure]
  (try
    (let [cuts (revisions/closure-cuts ctx closure)
          claims (mapv (partial installed-query-reads ctx cuts) (sort installed-filters))
          filters (into {} (map (juxt :owner :field)) claims)]
      (paths/prove! (every? #(and ((:root-only? @timeline) %) (installed %)
                                  (migration/same-edn? (installed %) (original %))) installed-filters))
      (mapv (partial installed-filter ctx filters frames) claims))
    (catch clojure.lang.ExceptionInfo error
      (when-not (= ::paths/unsupported (:type (ex-data error))) (throw error)))))


(defn- parsed-target?
  [list-paths g owner writer field]
  (let [supplied (:readers (routes/supplied-reader-ownership g owner :parsed))
        absent (set (:readers (routes/absent-reader-ownership g owner)))]
    (and (= [:parsed] (:names (surface/surface-names owner g)))
         (= [[[writer] [field]]] (mapv (partial read-address list-paths) supplied))
         (every? absent supplied))))


(defn- getter-frame
  [{:keys [target stock list-paths timeline] :as ctx} cuts owner]
  (let [getter (crud :_delete-target-id)
        field (ids/slot-id getter :parsed)
        writer (paths/one (get-in target [:bindings owner]))
        stamp (installed-step ctx (:id writer))
        start (:created-at stamp)
        parent (paths/one (get-in target [:fns owner :parent-ids]))
        port (paths/one (:target-path writer))
        member (declared-target target owner port)
        input (assoc (declared-target target owner field) :position (inc (:position member)) :input-default nil)
        approved (get-in stock [:members (:fn-id member)])
        route (query-projection :reference-getter owner field [[(:id writer)] [field]])
        {:keys [graph]} @timeline]
    (paths/prove!
      (and (index-owners parent) (= getter (:ref-fn-id writer)) (= "ref" (:expression-kind writer))
           (= [] (:scope-path writer)) (= "target-fn-id" (get-in target [:fields port :name]))
           (= (ids/primitive-fn-id :any) (get-in target [:fields field :type-fn-id]))
           (some #(= member (select-keys % (keys member))) approved)
           (not (get-in target [:by-id (:id route)]))
           (cuts start)
           (every? #(parsed-target? @list-paths (graph %) owner (:id writer) field) (subseq cuts >= start))))
    {:owner owner :members [member input] :routes [route]
     :births {port stamp field stamp} :adapter-stamps {(:id route) stamp}}))


(defn getter-frames
  "Keep the local target declaration from its own writer generation.
   The inherited list readers can arrive in a later generation."
  [{:keys [timeline installed original] :as ctx} owners closure]
  (try
    (let [cuts (revisions/closure-cuts ctx closure)
          known (conj owners (crud :_delete-target-id))]
      (paths/prove! (every? #(and ((:root-only? @timeline) %) (installed %)
                                  (migration/same-edn? (installed %) (original %))) known))
      (mapv (partial getter-frame ctx cuts) (sort owners)))
    (catch clojure.lang.ExceptionInfo error
      (when-not (= ::paths/unsupported (:type (ex-data error))) (throw error)))))


(defn- same-inherited-reads?
  [{:keys [timeline] :as ctx} closure owner parent start birth]
  (let [cuts (revisions/closure-cuts ctx closure)]
    (and (cuts start) (cuts birth)
         (every? (fn [cut]
                   (let [graph ((:graph @timeline) cut)
                         sites (target-readers graph owner)]
                     (and (= [parent] (get-in graph [:fn-map owner :parent-ids]))
                          (= sites (target-readers graph parent))
                          (= (not (neg? (compare cut birth))) (boolean (seq sites))))))
                 (subseq cuts >= start)))))


(defn installed-target
  "An inherited filter can acquire its target after the child annotation.
   Use the actual target birth, retaining both original membership histories."
  [{:keys [target stock installed original member-events memberships root projected origins histories] :as ctx}
   owner writer isolated]
  (let [[parent & other] (get-in target [:fns owner :parent-ids])]
    (when (and (index-owners parent) (empty? other)
               (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) [owner parent]))
      (let [input (get-in target [:fns owner :input-type-fn-id])
            [annotation & more] (get-in target [:bindings owner])
            [source] (:target-path annotation)
            [route & extra] (remove (comp (:by-id target) :id) (get-in stock [:bindings owner]))
            [field] (:target-path route)
            member (fn [id slot]
                     (let [[m & others] (filter #(= slot (:slot-id %))
                                                (get-in target [:members (get-in target [:fns id :input-type-fn-id])]))]
                       (when (empty? others) m)))
            local-member (member owner field)
            inherited (member parent source)
            stamp #(revisions/single-root-event root (member-events (:id %)))
            event (stamp inherited)
            prior (stamp local-member)
            written (revisions/single-root-event root (get-in histories [:binding writer]))
            version (revisions/single-root-event root (projected writer))]
        (when (and input event prior written version (empty? more) (empty? extra)
                   (= owner (:fn-id (memberships (:id local-member))))
                   (= writer (:id annotation) (origins [[owner []] [source]]))
                   (= [owner [] [source] false nil nil]
                      (mapv annotation [:fn-id :scope-path :target-path :value-present :ref-fn-id :expression-kind]))
                   (= (:type-override-fn-id annotation) (get-in target [:fields field :type-fn-id])
                      (ids/fn-id "core.refinements" :nullable-uuid))
                   (= source (get-in target [:fields field :source-slot-id]))
                   (= [owner [] [field] "projection" [] [source]]
                      (mapv route [:fn-id :scope-path :target-path :expression-kind :projection-scope-path :projection-path]))
                   (not (origins [[owner []] [field]])) (not (projected (:id route)))
                   (migration/same-edn? (migration/path-binding {} written true) version)
                   (not (pos? (compare (:created-at prior) (:created-at written))))
                   (not (pos? (compare (:created-at written) (:created-at event)))))
          (when-let [closure (isolated owner)]
            (when (same-inherited-reads? ctx closure owner parent (:created-at written) (:created-at event))
              {:owner owner :writer writer :stamp event :projection route
               :membership (:id (memberships (:id local-member)))})))))))


(defn install-targets
  [ctx plan claims resolve-plan trusted]
  (let [trial (reduce (fn [result {:keys [stamp projection]}]
                        (ordinary/append-archived-projection result (:target ctx) stamp projection)) plan claims)]
    (when-let [{:keys [target]} (resolve-plan trial)]
      (when (every? (fn [{:keys [owner projection]}]
                      (and (= projection (dissoc (get-in target [:by-id (:id projection)]) :author-id :author-label))
                           (checked-target? target trusted owner))) claims)
        (let [solved (into #{} (mapcat (fn [{:keys [owner writer]}]
                                         [[:rename-projection-required owner] [:cross-reference-input writer]])) claims)]
          (-> trial
              (update-in [:mapping :proved-rename-memberships] (fnil into #{}) (map :membership claims))
              (update :exceptions #(filterv (fn [e] (not (solved ((juxt :code :id) e)))) %))))))))
