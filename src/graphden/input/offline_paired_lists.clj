(ns graphden.input.offline-paired-lists
  "Recover the two independent map inputs of the table and CSV projections."
  (:require
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.list-builder :as builder]
    [graphden.input.migration :as migration]
    [graphden.input.offline-export-list-inputs :as lists]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private table (ids/fn-id "app.reprs" :tabulate-records))
(def ^:private cells (ids/fn-id "app.reprs" :_repr-rl-cells))
(def ^:private csv (ids/fn-id "core.strings" :rows->csv))
(def ^:private header (ids/fn-id "core.strings" :_csv-column-name))
(def ^:private cell (ids/fn-id "core.strings" :_csv-row-cell))
(def ^:private line (ids/fn-id "core.strings" :_csv-row-line))
(def ^:private usage (ids/fn-id "app.execution" :_usage-csv-text))
(def ^:private column (ids/slot-id (ids/fn-id "core.strings" :_csv-primary-cell) :column))
(def ^:private row (ids/slot-id (ids/fn-id "core.strings" :_csv-current-row) :row))
(def ^:private value-port (ids/slot-id cells :value))
(def ^:private address (juxt (juxt :fn-id :scope-path) :target-path))
(def ^:private stamps [:branch-id :change-id :change-revision :created-at :author-id :author-label])
(def ^:private public {table [:records :columns] csv [:columns :rows] cells [:value] cell [:row :column] header [:column]})


(def ^:private domains
  {table {:records [:list [:graphden.input/nominal (str (ids/fn-id "core.refinements" :keyword-map))]]
          :columns [:list :keyword]}
   csv {:columns [:list :any] :rows [:list :any]}})


(defn- prove!
  [ok]
  (when-not ok (throw (ex-info "Unproved paired list input" {:type ::unproved}))))


(defn- readers
  [graph owner field]
  (let [marker (Object.)
        entries (surface/surface-entries owner graph)
        trace #(routes/forwarding-origin-index graph owner (surface/translate-arguments entries %))
        marked (trace {field marker})
        sites (into #{} (keep #(when (identical? marker (get-in % [:origin :value])) (:reader %))) (:reads marked))]
    (prove! (and (:complete? marked) (seq sites) (every? #(= field (:name %)) sites)))
    (doseq [args [{} {field nil}]
            :let [observed (trace args)
                  hits (filter (comp sites :reader) (:reads observed))]]
      (prove! (and (:complete? observed) (= sites (set (map :reader hits))) (= (count sites) (count hits))
                   (every? (fn [{:keys [origin]}]
                             (if (seq args)
                               (and (= :supplied (:kind origin)) (nil? (:value origin)))
                               (= :absent (:kind origin)))) hits))))
    sites))


(defn- archive
  [graph families]
  (let [ports (cond (not (families csv)) (select-keys public [table cells])
                    (not (families table)) (dissoc public table cells)
                    :else public)
        sites (into {} (for [[owner names] ports]
                         (do (prove! (= names (mapv :ext-name (surface/public-free-entries owner graph))))
                             [owner (into {} (for [k names] [k (readers graph owner k)]))])))
        frame (when (families csv) (eager/resolved-frame csv graph))]
    (prove! (and (= (select-keys {table {:records 1 :columns 1} csv {:columns 2 :rows 1}
                                  cells {:value 2} header {:column 3} cell {:row 3 :column 5}} (keys ports))
                    (update-vals sites #(update-vals % count)))
                 (or (not (families csv))
                     (and (= [:coll] (mapv :base-name (filter #(= :free (:kind %)) (:bindings frame))))
                          (= [(ids/slot-id (ids/fn-id "core.collections" :cons) :coll)] (mapv :slot-id (:env-bindings frame)))))))
    (doseq [[root family] families
            [k rs] (sites root)
            :let [field (ids/slot-id root k)]]
      (prove! (and (some #(= (:slot-id %) (get-in graph [:slot-map field :source-slot-id])) rs)
                   (every? #(and (= [(ids/fn-id "core.hof" :map)] (get-in graph [:fn-map (:fn-id %) :parent-ids]))
                                 (= (ids/slot-id (ids/fn-id "core.hof" :map) :coll)
                                    (get-in graph [:slot-map (:slot-id %) :source-slot-id]))) rs)))
      (doseq [owner (disj family root)
              :let [trace (routes/forwarding-origin-index graph owner {})
                    hits (filter (comp rs :reader) (:reads trace))]]
        (prove! (and (or (#{usage cells} owner) (empty? (surface/public-free-entries owner graph)))
                     (:complete? trace) (= rs (set (map :reader hits))) (= (count rs) (count hits))
                     (every? #(= [:writer (ids/binding-id owner field)]
                                 ((juxt :kind :binding-id) (:origin %))) hits)))))
    sites))


(defn- project
  [owner slot scope target]
  {:id (migration/derived-id :paired-list-argument owner scope target)
   :fn-id owner :scope-path scope :target-path [target] :expression-kind "projection"
   :value-present false :projection-scope-path [] :projection-path [slot]})


(defn- local-relays
  [index sites]
  (let [leaf (first (filter #(> (count (:uses %)) 1) (get-in sites [cells :value])))
        [call & inner] (:uses leaf)
        callee (get-in index [:by-id call :ref-fn-id])
        [existing & more] (filter #(= [(vec inner) [(:slot-id leaf)]] ((juxt :scope-path :target-path) %))
                                  (get-in index [:bindings callee]))
        users (filter #(= [row] (:target-path %)) (get-in index [:bindings line]))
        previous (filter #(= 5 (count (:scope-path %))) users)
        prefix (vec (take 2 (:scope-path (first previous))))
        source (first (:projection-path (first previous)))]
    (prove! (and (or (not (sites cells))
                     (and existing (empty? more) (= ["projection" [] [(:slot-id leaf)]]
                                                    ((juxt :expression-kind :projection-scope-path :projection-path) existing))))
                 (= 3 (count previous)) (= cell (get-in index [:by-id (peek prefix) :ref-fn-id]))
                 (= (set (map #(into prefix (:uses %)) (get-in sites [cell :row]))) (set (map :scope-path previous)))
                 (every? #(= ["projection" [] [source]] ((juxt :expression-kind :projection-scope-path :projection-path) %)) previous)))
    ;; Move the three generated reads onto the callback and supply their
    ;; shared row once from the original enclosing writer.
    {:moved (into {} (map (fn [r]
                            [(:id r) (assoc r :scope-path (subvec (:scope-path r) 2)
                                            :fn-id cell :projection-path [row])])) previous)
     :new (cons (project line source prefix row)
                (for [[id k slot] [[cells :value value-port] [cell :column column] [header :column column]]
                      {:keys [uses slot-id]} (sort-by :uses (get-in sites [id k]))]
                  (project id slot (if (= call (first uses)) [call] uses) slot-id)))}))


(defn- list-ports
  [index sites]
  (let [typed #(hash-map :id (migration/derived-id :paired-list-domain %1 %2) :parent-ids [] :constraint %2)
        entries (for [[root fields] domains :when (sites root) [k domain] fields
                      :let [slot (ids/slot-id root k)
                            stored (get-in index [:fields slot])
                            nullable (typed slot [:union :null domain])
                            field (assoc stored :id (migration/derived-id :paired-list-port slot)
                                         :type-fn-id (:id nullable) :required false)]]
                  (do (prove! (= [(name k) (ids/primitive-fn-id :sequence) true nil]
                                 (mapv stored [:name :type-fn-id :required :org-id])))
                      [slot {:field field :type nullable :position (java.util.List/.indexOf (public root) k)
                             :reads (mapcat #(lists/normalization root (:slot-id %) (:id field) (:uses %))
                                            (sort-by :uses (get-in sites [root k])))}]))
        narrow (when (sites table) (update-vals (domains table) #(typed table %)))]
    {:ports (into {} entries) :narrow narrow
     :value {:id value-port :name "value" :type-fn-id (get-in narrow [:records :id]) :required true}}))


(defn- archived-bindings!
  [source installed index targets]
  (let [rows (filter #(targets (:id %)) (:binding source))
        events (group-by :binding-id (filter #(targets (:binding-id %)) (:binding-version source)))
        copies (group-by :input-binding-id (filter #(targets (:input-binding-id %)) (:input-binding-version installed)))]
    (prove! (= (set (keys targets)) (set (map :id rows))))
    (doseq [{:keys [id fn-id slot-id list-append ref-fn-id value-present value]} rows
            :let [[event & more] (events id)
                  copy (first (copies id))
                  call (if list-append (:builder-id (builder/origin fn-id slot-id id)) ref-fn-id)
                  r (get-in index [:by-id id])]]
      (prove! (and event (empty? more) (nil? (:deleted-at event))
                   (= (:id event) (:id copy)) (= (mapv event stamps) (mapv copy stamps))
                   (migration/same-edn? [fn-id [] [slot-id] call value-present value]
                                        (mapv r [:fn-id :scope-path :target-path :ref-fn-id :value-present :value])))))))


(defn- transition-versions
  "Keep earlier installed rows intact. Replace only a row already born in
   this batch, otherwise append the new address at activation."
  [versions foreign changes stamp version]
  (let [early? #(neg? (compare (:created-at %) (:created-at stamp)))]
    (into (mapv (fn [event]
                  (if-let [replacement (changes (foreign event))]
                    (if (early? event) event (merge event (dissoc replacement :id :org-id :author-id :author-label)))
                    event)) versions)
          (keep (fn [event]
                  (when-let [replacement (changes (foreign event))]
                    (when (early? event)
                      (version foreign (dissoc replacement :org-id :author-id :author-label)))))) versions)))


(defn- list-support
  [index sites input {:keys [ports narrow value]}]
  (let [installed-table? (not (sites csv))
        record-type (get-in ports [(ids/slot-id table :records) :type :id])
        value-field (if installed-table? (assoc value :type-fn-id record-type :required false) value)
        fields (into (if (sites table) [value-field] []) (map :field) (vals ports))
        types (into (vec (vals narrow)) (map :type) (vals ports))
        {:keys [moved new]} (if installed-table?
                              {:moved {} :new (mapcat #(lists/normalization cells (:slot-id %) value-port (:uses %))
                                                      (sort-by :uses (get-in sites [cells :value])))}
                              (local-relays index sites))
        reads (into (vec new) (mapcat :reads) (vals ports))
        members (mapv (fn [[owner slot pos]]
                        (cond-> {:id (ids/fn-slot-id (input owner) slot) :fn-id (input owner) :slot-id slot :position pos}
                          installed-table? (assoc :input-default {:value nil})))
                      (cond-> (if installed-table? [] [[header column 3] [cell row 1] [cell column 2]])
                        (sites table) (conj [cells value-port (if installed-table? 4 3)])))]
    {:members members :reads reads :fields fields :types types :moved moved}))


(defn- rewrite
  [source plan index sites families stamp]
  (let [{:keys [ports narrow] :as layout} (list-ports index sites)
        installed-table? (not (sites csv))
        combined? (and (sites table) (sites csv))
        input #(get-in index [:fns % :input-type-fn-id])
        {:keys [members reads fields types moved]} (list-support index sites input layout)
        old-coll (ids/slot-id (ids/fn-id "core.collections" :cons) :coll)
        join-coll (ids/slot-id (ids/fn-id "core.strings" :str-join) :coll)
        env (ids/binding-id csv old-coll)
        originals (get-in index [:by-id env])
        adjust (fn [{:keys [slot-id] :as member}]
                 (if-let [{:keys [field position]} (ports slot-id)]
                   (assoc member :slot-id (:id field) :input-default {:value nil} :position (+ 2 position))
                   member))
        family (into #{} cat (vals families))
        installed (:additions plan)
        bound (filter #(ports (first (:target-path %))) (:input-binding installed))
        targets (into (if installed-table? {} {env (assoc originals :target-path [join-coll])})
                      (map (fn [{:keys [id target-path fn-id] :as r}]
                             (let [slot (first target-path)]
                               (prove! (and (family fn-id) (= id (ids/binding-id fn-id slot)) (empty? (:scope-path r))
                                            (= 1 (count target-path)) (nil? (:type-override-fn-id r))))
                               [id (cond-> (assoc r :target-path [(get-in ports [slot :field :id])])
                                     (and (= cells fn-id) (= slot (ids/slot-id table :columns)))
                                     (assoc :type-override-fn-id (get-in narrow [:columns :id])))]))) bound)
        changes (merge targets moved)
        existing (select-keys (:by-id index) (keys changes))
        patch (fn [id-key rows]
                (mapv (fn [r]
                        (if-let [dest (changes (id-key r))]
                          (merge r (select-keys dest [:fn-id :scope-path :target-path :projection-path :type-override-fn-id]))
                          r)) rows))
        updated (concat (vals changes) reads)
        origins (get-in plan [:mapping :binding-origins])
        remainder (apply dissoc origins (map address (vals existing)))
        version (fn [foreign r]
                  (assoc (merge (select-keys stamp stamps) r) foreign (:id r)
                         :id (migration/derived-id :paired-list-version foreign (:id r) (:id stamp))))
        additions {:fn types :slot fields :fn-slot members :input-binding reads
                   :fn-version (mapv #(version :fn-id (dissoc % :parent-ids)) types)
                   :fn-slot-version (mapv (partial version :fn-slot-id) members)
                   :input-binding-version (mapv (partial ordinary/projection-version stamp) reads)}
        locations (map address updated)
        inherited-members (filter #(ports (:slot-id %)) (:fn-slot installed))]
    (prove! (and (or installed-table? (= [csv [] [old-coll] "ref"] (mapv originals [:fn-id :scope-path :target-path :expression-kind])))
                 (= (cond installed-table? 8 (sites table) 14 :else 6) (count bound)) (= (* 2 (count family)) (count inherited-members))
                 (= (set (for [[root owners] families owner owners k (public root)]
                           [(input owner) (ids/slot-id root k)]))
                    (set (map (juxt :fn-id :slot-id) inherited-members)))
                 (not-any? :input-default inherited-members)
                 (not-any? #(some ports (:projection-path %)) (:input-binding installed))
                 (= (count changes) (count existing))
                 (not-any? (comp moved :id) (:binding source))
                 (every? #(= (when-not (moved (:id %)) (:id %)) (origins (address %))) (vals existing))
                 (= (count locations) (count (set locations))) (not-any? remainder locations)
                 (not-any? (comp (:fields index) :id) fields) (not-any? (comp (:fns index) :id) types)
                 (not-any? (comp (:by-id index) :id) reads)))
    (archived-bindings! source installed index targets)
    (doseq [[rows versions foreign] [[(vals existing) (:input-binding-version installed) :input-binding-id]
                                     [inherited-members (:fn-slot-version installed) :fn-slot-id]]
            :let [history (group-by foreign versions)]
            r rows
            :let [[v & extra] (history (:id r))]]
      (prove! (and v (empty? extra) (nil? (:deleted-at v))
                   (if combined?
                     (= (mapv stamp (take 3 stamps)) (mapv v (take 3 stamps)))
                     (and (revisions/single-root-event (:branch-id stamp) [v])
                          (= (class (:created-at stamp)) (class (:created-at v)))
                          (or (neg? (compare (:created-at v) (:created-at stamp)))
                              (= (mapv stamp stamps) (mapv v stamps)))))
                   (every? #(migration/same-edn? (r %) (v %)) (remove #{:id} (keys r))))))
    {:plan (-> plan
               (update-in [:additions :fn-slot] #(mapv adjust %))
               (update-in [:additions :fn-slot-version]
                          #(if combined? (mapv adjust %)
                               (transition-versions % :fn-slot-id (into {} (map (juxt :id adjust)) inherited-members)
                                                    stamp version)))
               (update-in [:additions :input-binding] (partial patch :id))
               (update-in [:additions :input-binding-version]
                          #(if combined? (patch :input-binding-id %)
                               (transition-versions % :input-binding-id changes stamp version)))
               (update :additions #(merge-with into % additions))
               (assoc-in [:mapping :binding-origins] (into remainder (map (juxt address :id)) updated)))
     :rows updated :env env}))


(defn- verify!
  [index trusted families rows]
  (let [storage (assoc index :bindings (:by-id index))]
    (doseq [r rows]
      (prove! (= r (select-keys (get-in index [:by-id (:id r)]) (keys r))))
      (inputs/validate-row! storage r))
    (doseq [owner (sort (disj (into (if (families csv) #{cell header} #{}) cat (vals families)) usage))
            :let [{:keys [analysis]} (compile/compile-stored (view/collect-frozen owner index) owner trusted)
                  fields (get-in analysis [:public-input :root :fields])
                  closures (vals (:closures analysis))]]
      (prove! (and (= :checked (:status analysis))
                   (= (get public owner []) (mapv :name fields))
                   (not-any? (comp seq :external-captures) closures)
                   (= (cond
                        (#{header cell} owner) {}
                        (contains? (families table) owner) {[:column] 1 [:row] 1}
                        :else {[:value] 1 [:column] 2 [:row] 1})
                      (frequencies (map :parameters closures))))))))


(defn replay
  "Restore both independent list readers and the CSV row and column captures.
   The usage report retains its separate unresolved statistics dependency."
  [source plan {:keys [graph latest cuts births] :as history} with-original trusted]
  (let [pending (into #{} (keep #(when (= :rename-projection-required (:code %)) (:id %))) (:exceptions plan))
        [branch & more] (:branch source)]
    (if (and history graph latest (pending table) (pending csv)
             branch (empty? more) (empty? (:branch-merge source)) (nil? (:base-branch-id branch)))
      (try
        (let [current (graph latest)
              families (into {} (for [root [table csv]]
                                  [root (into #{} (filter #(some #{root} (lookups/inheritance-chain* % current)))
                                              (keys (:fn-map current)))]))
              owners (into #{} cat (vals families))
              participants (into owners [header cell line])
              versions (filter #(participants (:fn-id %)) (:fn-version source))
              stamp (first (filter #(= table (:fn-id %)) versions))
              born (:change-revision stamp)
              selected (when born (subseq cuts >= born))]
          (prove! (and (= {table 5 csv 4} (update-vals families count)) ((families table) cells) ((families csv) usage)
                       (every? pending owners) (seq selected) (= latest (last selected))
                       (= participants (set (map :fn-id versions))) (= (count participants) (count versions))
                       (every? #(and (= born (births (:fn-id %))) (nil? (:deleted-at %))
                                     (= (mapv stamp (take 3 stamps)) (mapv % (take 3 stamps)))) versions)))
          (let [sites (with-original
                        #(let [expected (archive current families)]
                           (doseq [cut (butlast selected)] (prove! (= expected (archive (graph cut) families))))
                           expected))
                {candidate :plan :keys [rows env]} (rewrite source plan (ordinary/index-target source plan) sites families stamp)
                resolved (revisions/structured-target-at source candidate)
                fixed (disj owners usage)]
            (doseq [cut selected]
              (verify! (ordinary/index-target (resolved cut) {}) trusted families rows))
            (update candidate :exceptions
                    #(filterv (fn [{:keys [code id]}]
                                (not (or (and (= code :rename-projection-required) (fixed id))
                                         (and (= code :cross-reference-input) (= env id))))) %))))
        (catch clojure.lang.ExceptionInfo error
          (let [kind (:type (ex-data error))]
            (if (or (= ::unproved kind) (contains? #{"input" "types" "compile"} (some-> kind namespace)))
              plan
              (throw error)))))
      plan)))


(defn installed-csv
  "Reconstruct CSV independently when the table readers have a different
   history. The original collection writer anchors the first usable CSV."
  [{:keys [source graph target root histories installed original timeline]} plan trusted]
  (let [pending (into #{} (keep #(when (= :rename-projection-required (:code %)) (:id %))) (:exceptions plan))]
    (if (and (pending csv) timeline @timeline)
      (try
        (let [family (into #{} (filter #(some #{csv} (lookups/inheritance-chain* % graph))) (keys (:fn-map graph)))
              participants (into family [header cell line])
              families {csv family}
              env (ids/binding-id csv (ids/slot-id (ids/fn-id "core.collections" :cons) :coll))
              stamp (revisions/single-root-event root (get-in histories [:binding env]))
              {:keys [cuts reader-isolated?] at :graph} @timeline
              start (:created-at stamp)]
          (prove! (and (= 4 (count family)) (family usage) (every? pending family)
                       (:change-revision stamp) (contains? cuts start)
                       (every? #(and (reader-isolated? %) (installed %)
                                     (migration/same-edn? (installed %) (original %))) participants)))
          (let [sites (archive graph families)
                {candidate :plan :keys [rows]} (rewrite source plan target sites families stamp)
                index (some-> (revisions/structured-root source candidate root) (ordinary/index-target {}))
                fixed (disj family usage)]
            (doseq [cut (subseq cuts >= start)]
              (prove! (= sites (archive (at cut) families))))
            (prove! index)
            (verify! index trusted families rows)
            (update candidate :exceptions
                    #(filterv (fn [{:keys [code id]}]
                                (not (or (and (= code :rename-projection-required) (fixed id))
                                         (and (= code :cross-reference-input) (= env id))))) %))))
        (catch clojure.lang.ExceptionInfo error
          (let [kind (:type (ex-data error))]
            (if (or (= ::unproved kind) (= ::routes/unsupported kind)
                    (contains? #{"input" "types" "compile"} (some-> kind namespace)))
              plan
              (throw error)))))
      plan)))


(defn installed-table
  "Install row and column readers when both nested callbacks become available.
   Earlier members and call addresses remain visible before that revision."
  [{:keys [source graph target root installed original timeline] :as ctx} plan
   {:keys [trusted candidate install closure]}]
  (let [pending (into #{} (keep #(when (= :rename-projection-required (:code %)) (:id %))) (:exceptions plan))]
    (if (and (pending table) (pending cells) timeline @timeline)
      (try
        (let [family (into #{} (filter #(some #{table} (lookups/inheritance-chain* % graph))) (keys (:fn-map graph)))
              callbacks (mapv #(ids/fn-id "app.reprs" %) [:_tabulate-cell :_tabulate-row])
              frames (mapv candidate callbacks)
              scopes (mapv closure family)
              families {table family}]
          (prove! (and (= 5 (count family)) (family cells) (every? pending family)
                       (every? some? frames) (every? seq scopes)
                       (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) (into family callbacks))))
          (let [events (mapcat (comp vals :steps) frames)
                stamp (last (sort-by (juxt :created-at :id) events))
                cut (:created-at stamp)
                sites (archive graph families)
                active ((:graph @timeline) cut)]
            (prove! (and (revisions/single-root-event root [stamp]) (:change-revision stamp)
                         (= cut (last (revisions/closure-cuts ctx (into #{} cat scopes))))
                         (= sites (archive active families))))
            (let [base (install target plan frames [])
                  {result :plan :keys [rows]} (rewrite source base target sites families stamp)
                  index (some-> (revisions/structured-root source result root) (ordinary/index-target {}))]
              (prove! index)
              (verify! index trusted families rows)
              (update result :exceptions
                      #(filterv (fn [{:keys [code id]}]
                                  (not (and (= code :rename-projection-required) (family id)))) %)))))
        (catch clojure.lang.ExceptionInfo error
          (let [kind (:type (ex-data error))]
            (if (or (= ::unproved kind) (= ::routes/unsupported kind)
                    (contains? #{"input" "types" "compile"} (some-> kind namespace)))
              plan
              (throw error)))))
      plan)))
