(ns graphden.input.offline-registry-import
  "Keep the imported owned-definition report in its archived request frame."
  (:require
    [graphden.input.compile :as compile]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-readers :as public-readers]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]))


(def ^:private registry (partial ids/fn-id "app.registry"))
(def ^:private report (registry :_imp-owned-names))
(def ^:private fork-report (registry :_fork-owned-names))
(def ^:private definitions (registry :_imp-defs))
(def ^:private route (registry :api-import-graph))
(def ^:private owned-names (ids/fn-id "core.system" :platform-owned-def-names))
(def ^:private lookup (ids/fn-id "core.collections" :get))
(def ^:private default-path [(ids/slot-id lookup :default)])


(defn- only
  [[value & others]]
  (when (empty? others) value))


(defn- archived-writer
  [graph]
  (let [readers (public-readers/ownership graph report)
        reader (first (get readers :fn-defs))
        [writer-id] (:uses reader)
        writer (only (filter #(= writer-id (:id %)) (vals (:binding-by-fn-slot graph))))]
    (when (and (= [owned-names] (get-in graph [:fn-map report :parent-ids])
                  (get-in graph [:fn-map fork-report :parent-ids]))
               (= #{:fn-defs} (set (keys readers))) (= 1 (count (get readers :fn-defs)))
               (= [definitions (ids/slot-id definitions :fn-defs) []]
                  ((juxt :fn-id :slot-id :callbacks) reader))
               (= 1 (count (:uses reader))) (= [report definitions] ((juxt :fn-id :ref-fn-id) writer)))
      writer)))


(defn- restore-reader
  [source plan index writer stamp]
  (let [field (:slot-id writer)
        input (get-in index [:fns report :input-type-fn-id])
        members (get-in index [:members input])
        stored (get-in index [:by-id (:id writer)])
        donor (only (filter (fn [row]
                              (= [[field] "projection" [] [field] false]
                                 ((juxt :target-path :expression-kind :projection-scope-path :projection-path :value-present) row)))
                            (get-in index [:bindings fork-report])))]
    (when (and (uuid? input) (seq (:scope-path donor))
               (= [report [] [field] "ref" definitions false]
                  ((juxt :fn-id :scope-path :target-path :expression-kind :ref-fn-id :value-present) stored))
               (= "fn-defs" (get-in index [:fields field :name]))
               (not-any? #(= "fn-defs" (get-in index [:fields (:slot-id %) :name])) members))
      (let [member {:id (ids/fn-slot-id input field) :fn-id input :slot-id field}
            row (assoc donor :fn-id report :id (migration/derived-id :archived-import-owned-reader (:id writer)))]
        (ordinary/install-group source plan [{:owner report :stamp stamp :member member
                                              :position (inc (reduce max -1 (keep :position members)))
                                              :reads [row]}] some?)))))


(defn- restore-default
  [plan index original stamp trusted owner]
  (let [{:keys [analysis]} (compile/analyze-stored (view/collect-frozen owner index) owner trusted)
        capture (only (mapcat :external-captures (vals (:closures analysis))))
        [[root scope] path :as address] (:target capture)
        node (get-in analysis [:scopes scope])
        getter (:fn-id node)
        key-path (ids/slot-id lookup :key)
        source (:signature-source node)
        reference (get-in original [:binding-by-fn-slot [getter key-path]])]
    (when (and (= :checked (:status analysis)) (= root owner) (= path default-path)
               (= :get (get-in source [:root-entry :name]))
               (domain/native-source? source lookup '{:coll [:union :null [:list :any] [:map a :any] [:set :any]]
                                                      :key :any :default :any} :any #{})
               (= [lookup] (get-in original [:fn-map getter :parent-ids]))
               (= [true :name] ((juxt :value-present :value) reference))
               (nil? (get-in original [:binding-by-fn-slot [getter (first default-path)]]))
               (not (contains? (:bindings node) address)))
      (let [row {:id (migration/derived-id :archived-import-native-nil owner scope path)
                 :fn-id owner :scope-path scope :target-path path
                 :expression-kind "value" :value-present true :value nil}
            candidate (ordinary/append-archived-projection plan index stamp row)]
        (when-not (identical? plan candidate) candidate)))))


(defn- closed?
  [index owner names trusted]
  (let [{:keys [analysis]} (compile/compile-stored (view/collect-frozen owner index) owner trusted)]
    (and (= :checked (:status analysis))
         (= names (mapv :name (get-in analysis [:public-input :root :fields])))
         (not-any? (comp seq :external-captures val) (:closures analysis)))))


(defn replay
  "Restore the skipped-owner report with the unchanged native lookup default."
  [source plan {:keys [graph latest cuts births]} with-original trusted]
  (or (when (and graph (= (births report) (births fork-report)) (pos-int? (births report)))
        (try
          (let [original (graph latest)
                writer (with-original #(archived-writer original))
                stamp (ordinary/archived-writer-stamp
                        {:branch (get-in source [:branch 0 :id])
                         :functions (group-by :fn-id (:fn-version source))
                         :writers (group-by :binding-id (:binding-version source))} writer)
                index (ordinary/index-target source plan)
                active (subseq cuts >= (births report))]
            (when (and stamp (= (births report) (:change-revision stamp))
                       (with-original #(every? (fn [cut] (= writer (archived-writer (graph cut)))) active)))
              (when-let [reader (restore-reader source plan index writer stamp)]
                (let [intermediate (ordinary/index-target ((revisions/structured-target-at source reader) latest) {})]
                  (when-let [candidate (restore-default reader intermediate original stamp trusted report)]
                    (let [at (revisions/structured-target-at source candidate)]
                      (when (every? (fn [cut]
                                      (let [index (ordinary/index-target (at cut) {})]
                                        (and (closed? index report [:fn-defs] trusted)
                                             (closed? index route [] trusted)))) active)
                        candidate)))))))
          (catch clojure.lang.ExceptionInfo error
            (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
              (throw error)))))
      plan))


;; The historical native receives only the filtered definitions. Installing the
;; new ABI also moves the two request frames that inherited its list field.
(def ^:private adopted (registry :_imp-adopted))
(def ^:private original-adoption (registry :adopt-bundle-identities!))
(def ^:private verified-adoption (registry :_adopt-verified-bundle-identities!))
(def ^:private frames #{(registry :_import-applied) (registry :_sync-pull-applied)})
(def ^:private routes [route (registry :api-sync-pull)])
(def ^:private arguments [:branch-id :fn-defs :source-fn-defs])
(def ^:private expected-refs [(registry :_imp-branch-id) (registry :_imp-wanted)])
(def ^:private old-fields (mapv #(ids/slot-id original-adoption %) (butlast arguments)))
(def ^:private new-fields (mapv #(ids/slot-id verified-adoption %) arguments))
(def ^:private moves (zipmap old-fields new-fields))
(def ^:private source-link (ids/binding-id adopted (peek new-fields)))
(def ^:private input-id (partial migration/derived-id :input-type))
(def ^:private reader-inputs (set (map input-id (conj frames adopted))))
(def ^:private address (juxt (juxt :fn-id :scope-path) :target-path))
(def ^:private stamps [:branch-id :change-id :change-revision :created-at :author-id :author-label])


(defn- exactly-one
  [rows field id]
  (only (filter #(= id (field %)) rows)))


(defn- source-evidence
  [source]
  (let [row (exactly-one (:fn source) :id adopted)
        version (exactly-one (:fn-version source) :fn-id adopted)
        [branch & others] (:branch source)
        writers (filterv #(= adopted (:fn-id %)) (:binding source))
        originals (into {} (map (juxt :slot-id identity)) writers)
        proof {:branch (:id branch)
               :functions {adopted [version]}
               :writers (group-by :binding-id (filter (comp (set (map :id writers)) :binding-id)
                                                      (:binding-version source)))}]
    (when (and (empty? others) (uuid? (:id branch)) (nil? (:base-branch-id branch))
               (empty? (:branch-merge source)) (= [original-adoption] (:parent-ids row))
               (= "_imp-adopted" (:name row) (:name version)) (uuid? (:id version))
               (not (contains? version :parent-ids)) (nil? (:org-id row))
               (= 2 (count writers))
               (= expected-refs (mapv (comp :ref-fn-id originals) old-fields))
               (every? #(and (false? (:value-present %))
                             (not-any? some? (map % [:value :type-override-fn-id :resolver-fn-id
                                                     :terminal :required :list-append :list-closed]))
                             (ordinary/archived-writer-stamp proof %)) writers))
      {:owner row :version version :writers (mapv originals old-fields)})))


(defn verified-parent
  "Authorize the one identity-level parent change for apply and restore.
   The source and its sole version are independently compared to the plan.
   Parent IDs live in the identity junction, never on a version row."
  [source plan]
  (when-let [receipt (get-in plan [:mapping :registry-adoption])]
    (let [{:keys [owner version]} (source-evidence source)
          target (exactly-one (get-in plan [:changes :fn]) :id adopted)
          event (exactly-one (get-in plan [:changes :fn-version]) :fn-id adopted)]
      (when-not (and owner version (= receipt (:id version))
                     (= (assoc owner :parent-ids [verified-adoption] :input-type-fn-id (input-id adopted)) target)
                     (= (assoc version :input-type-fn-id (input-id adopted)) event))
        (throw (ex-info "Unverified Registry parent change" {:type :input/invalid-artifact})))
      adopted)))


(defn- native-signature?
  [trusted id fields]
  (let [{:keys [signature impl]} (trusted id)
        local-definitions [:list [:map :keyword :any]]
        args (select-keys {:branch-id :uuid :fn-defs local-definitions :source-fn-defs local-definitions} fields)
        abi (into {} (map (fn [field]
                            [field {:field-id (ids/slot-id id field) :required true
                                    :type-id (ids/primitive-fn-id (if (= field :branch-id) :uuid :sequence))}]))
                  fields)]
    (and (fn? impl) (= id (:fn-id signature)) (= "app.registry" (:namespace signature))
         (= id (registry (:name signature))) (:taint-propagate? signature)
         (= args (:args signature)) (= [:list :text] (:return signature)) (= #{:db} (:effects signature))
         (= abi (get-in signature [:physical-abi :arguments]))
         (= (ids/primitive-fn-id :sequence) (get-in signature [:physical-abi :return-type-id])))))


(defn- stamp-row
  [stamp fk row]
  (assoc (merge (select-keys stamp stamps) row) fk (:id row)
         :id (migration/derived-id :verified-import-version fk (:id row) (:id stamp))))


(defn- declarations
  [base stamp]
  (let [native {:id verified-adoption :name "_adopt-verified-bundle-identities!"
                :namespace-id (:namespace-id base) :parent-ids []
                :input-type-fn-id (input-id verified-adoption) :return-type-fn-id (ids/primitive-fn-id :sequence)}
        slots (mapv (fn [id field]
                      {:id id :name (name field) :required true
                       :type-fn-id (ids/primitive-fn-id (if (= field :branch-id) :uuid :sequence))})
                    new-fields arguments)
        member (fn [owner i field]
                 {:id (ids/fn-slot-id owner field) :fn-id owner :position i :slot-id field})
        members (conj (mapv (partial member (input-id verified-adoption)) (range) new-fields)
                      (member (input-id adopted) 2 (peek new-fields)))
        functions [native (migration/input-type-record native)]]
    {:fn functions
     :fn-version (mapv #(stamp-row stamp :fn-id (dissoc % :namespace-id :org-id :parent-ids)) functions)
     :slot slots :fn-slot members :fn-slot-version (mapv (partial stamp-row stamp :fn-slot-id) members)}))


(defn- source-projection
  "Follow the existing filtered list's reader back to the same unfiltered
   frame, retaining the occurrence prefix and the exact caller source."
  [index {:keys [fn-id scope-path target-path projection-path projection-scope-path expression-kind] :as row}]
  (when (and (frames fn-id) (= "projection" expression-kind) (= [] projection-scope-path)
             (= [(second old-fields)] projection-path) (= [(ids/slot-id definitions :fn-defs)] target-path)
             (<= 4 (count scope-path)))
    (let [[edge wanted bridge raw] (take-last 4 scope-path)
          chain (mapv (:by-id index) [edge wanted bridge raw])
          targets (mapv :ref-fn-id chain)]
      (when (and (= adopted (first targets)) (= (ids/binding-id adopted (second old-fields)) wanted)
                 (= (second expected-refs) (second targets)) (= definitions (peek targets))
                 (every? #(and (= "ref" (:expression-kind %)) (= [] (:scope-path %))) chain)
                 (= (butlast targets) (map :fn-id (rest chain))))
        (-> (select-keys row [:fn-id :target-path :expression-kind :value-present :projection-scope-path])
            (assoc :id (migration/derived-id :verified-import-reader (:id row))
                   :scope-path (conj (subvec scope-path 0 (- (count scope-path) 3)) source-link)
                   :projection-path [(second new-fields)]))))))


(defn- move-binding
  [row]
  (if (or (frames (:fn-id row)) (= adopted (:fn-id row)))
    (let [shift (fn [path] (if-let [field (and (= 1 (count path)) (moves (first path)))] [field] path))]
      (cond-> (update row :target-path shift)
        (:projection-path row) (update :projection-path shift)))
    row))


(defn- move-member
  [{:keys [fn-id slot-id] :as member}]
  (if (and (reader-inputs fn-id) (moves slot-id))
    (assoc member :slot-id (moves slot-id))
    member))


(defn- rewrite
  [plan evidence changes additions]
  (let [origins (get-in plan [:mapping :binding-origins])
        updated (mapv move-binding changes)
        new (into updated (:input-binding additions))
        remaining (apply dissoc origins (map address changes))
        complete (into remaining (map (juxt address :id)) new)]
    (when (and (every? #(= (:id %) (origins (address %))) changes)
               (= (+ (count remaining) (count new)) (count complete)))
      (-> plan
          (update-in [:changes :fn] #(mapv (fn [row]
                                             (cond-> row (= adopted (:id row))
                                                     (assoc :parent-ids [verified-adoption]))) %))
          (update-in [:additions :fn-slot] #(mapv move-member %))
          (update-in [:additions :fn-slot-version] #(mapv move-member %))
          (update-in [:additions :input-binding] #(mapv move-binding %))
          (update-in [:additions :input-binding-version] #(mapv move-binding %))
          (update :additions #(merge-with into % additions))
          (assoc-in [:mapping :binding-origins] complete)
          (assoc-in [:mapping :input-types (input-id verified-adoption)] verified-adoption)
          (assoc-in [:mapping :registry-adoption] (get-in evidence [:version :id]))))))


(defn- generation?
  [row versions fk]
  (let [event (only (versions (:id row)))
        data #(into {} (remove (comp nil? val)) (apply dissoc % :id fk stamps))]
    (and (uuid? (:id event)) (nil? (:deleted-at event))
         (= (:id row) (fk event))
         (migration/same-edn? (data row) (data event)))))


(defn- same-memberships?
  [index plan]
  (let [members (filterv #(moves (:slot-id %)) (mapcat (:members index) reader-inputs))
        versions (group-by :fn-slot-id (get-in plan [:additions :fn-slot-version]))]
    (and (= {[(input-id adopted) (first old-fields) 0] 1
             [(input-id adopted) (second old-fields) 1] 1
             [(input-id (registry :_import-applied)) (second old-fields) 3] 1
             [(input-id (registry :_sync-pull-applied)) (second old-fields) 3] 1}
            (frequencies (map (juxt :fn-id :slot-id :position) members)))
         (every? #(generation? % versions :fn-slot-id) members))))


(defn- binding-witnesses?
  [source changes versions evidence]
  (let [raw (into {} (map (juxt :id identity)) (filter #(or (frames (:fn-id %)) (= adopted (:fn-id %))) (:binding source)))
        stamp (select-keys (:version evidence) (take 3 stamps))
        ref? (fn [row]
               (let [origin (raw (:id row))]
                 (and origin (= [] (:scope-path row)) (= "ref" (:expression-kind row))
                      (= (:fn-id origin) (:fn-id row)) (= [(:slot-id origin)] (:target-path row))
                      (= (:ref-fn-id origin) (:ref-fn-id row)))))
        projection? (fn [row]
                      (and (frames (:fn-id row)) (= "projection" (:expression-kind row))
                           (= [] (:projection-scope-path row)) (= [(second old-fields)] (:projection-path row))
                           (= [(ids/slot-id definitions :fn-defs)] (:target-path row))))]
    (every? #(and (generation? % versions :input-binding-id)
                  (= stamp (select-keys (first (versions (:id %))) (take 3 stamps)))
                  (false? (:value-present %)) (or (ref? %) (projection? %)))
            changes)))


(defn- verified-plan
  [source plan trusted evidence]
  (let [index (ordinary/index-target source plan)
        base (get-in index [:fns original-adoption])
        stamp (exactly-one (:fn-version source) :fn-id original-adoption)
        rows (mapcat (:bindings index) (sort (conj frames adopted)))
        changes (filterv #(not= % (move-binding %)) rows)
        projections (sort-by first (keep #(when-let [p (source-projection index %)] [(:id %) p]) changes))
        versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
        source-row {:id source-link :fn-id adopted :scope-path [] :target-path [(peek new-fields)]
                    :expression-kind "ref" :value-present false :ref-fn-id definitions}
        additions (assoc (declarations base stamp)
                         :input-binding (into [source-row] (map second) projections)
                         :input-binding-version
                         (into [(ordinary/projection-version (:version evidence) source-row)]
                               (map (fn [[id row]] (ordinary/projection-version (only (versions id)) row))) projections))]
    (when (and (= [original-adoption] (get-in index [:fns adopted :parent-ids]))
               (= "adopt-bundle-identities!" (:name base)) (nil? (:org-id base)) (empty? (:parent-ids base))
               (= (ids/primitive-fn-id :sequence) (:return-type-fn-id base))
               (= (input-id original-adoption) (:input-type-fn-id base))
               (= (:namespace-id base) (get-in evidence [:owner :namespace-id]))
               (uuid? (:id stamp)) (nil? (:deleted-at stamp))
               (= (:branch-id stamp) (get-in evidence [:version :branch-id]))
               (<= (:change-revision stamp) (get-in evidence [:version :change-revision]))
               (every? (fn [[field shape]]
                         (let [slot (get-in index [:fields (ids/slot-id original-adoption field)])]
                           (and (= (name field) (:name slot)) (true? (:required slot))
                                (nil? (:org-id slot)) (nil? (:source-slot-id slot))
                                (= (:type-id shape) (:type-fn-id slot)))))
                       (get-in trusted [original-adoption :signature :physical-abi :arguments]))
               (native-signature? trusted original-adoption (butlast arguments))
               (native-signature? trusted verified-adoption arguments)
               (= (set (map :id (:writers evidence))) (set (map :id (get-in index [:bindings adopted]))))
               (= {adopted 2 (registry :_import-applied) 12 (registry :_sync-pull-applied) 12}
                  (frequencies (map :fn-id changes)))
               (= (zipmap frames (repeat 5)) (frequencies (map (comp :fn-id second) projections)))
               (same-memberships? index plan)
               (binding-witnesses? source changes versions evidence)
               (every? (fn [[kind records]]
                         (let [ids (set (map :id records))]
                           (and (= (count records) (count ids))
                                (not-any? (comp ids :id) (concat (source kind) (get-in plan [:additions kind]))))))
                       additions))
      (rewrite plan evidence changes additions))))


(defn replay-verified
  "Switch only a closed archived adoption shared by both checked routes."
  [source plan {:keys [cuts births]} trusted]
  (or (when-let [evidence (source-evidence source)]
        (when-let [candidate (verified-plan source plan trusted evidence)]
          (let [start (get-in evidence [:version :change-revision])
                at (revisions/structured-target-at source candidate)]
            (when (and (= start (births adopted)) (every? #(= start (births %)) routes)
                       (contains? cuts start) (verified-parent source candidate)
                       (every? (fn [cut]
                                 (let [index (ordinary/index-target (at cut) {})]
                                   (every? #(closed? index % [] trusted) routes)))
                               (subseq cuts >= start)))
              candidate))))
      plan))


(defn- same-installation?
  [{:keys [root projected]} stamp ids]
  (and stamp (seq ids)
       (every? #(= (:created-at stamp)
                   (:created-at (revisions/historical-event root (projected %)))) ids)))


(defn installed-reports
  "Share the original get(:name) fallback only inside each report.
   Standalone calls to the iterator still accept an explicit default."
  [{:keys [source graph root projected timeline] :as ctx} plan trusted resolve-plan]
  (let [writer (archived-writer graph)
        id (:id writer)
        stamp (revisions/historical-event root (projected id))
        idx (:target (resolve-plan plan))
        path (ids/slot-id definitions :fn-defs)
        label {:id (migration/derived-id :installed-report-input id path)
               :fn-id report :scope-path [id] :target-path [path] :value-present false
               :public-root true :public-name "fn-defs"}]
    (paths/prove! (and writer stamp (= writer (archived-writer ((:graph @timeline) (:created-at stamp))))
                       (= path (paths/slot idx definitions "fn-defs"))))
    (let [reader (restore-reader source plan idx writer stamp)
          _ (paths/prove! reader)
          labeled (ordinary/append-archived-projection reader (:target (resolve-plan reader)) stamp label)
          _ (paths/prove! (not (identical? reader labeled)))
          index (:target (resolve-plan labeled))
          imported (restore-default labeled index graph stamp trusted report)
          _ (paths/prove! imported)
          both (restore-default imported index graph stamp trusted fork-report)
          _ (paths/prove! both)
          after (:target (resolve-plan both))]
      (doseq [owner [report fork-report]]
        (let [row (only (filter #(= default-path (:target-path %)) (get-in after [:bindings owner])))]
          (paths/prove! (same-installation? ctx stamp (:scope-path row)))))
      (paths/prove! (closed? after report [:fn-defs] trusted))
      both)))
