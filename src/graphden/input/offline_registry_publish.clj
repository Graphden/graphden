(ns graphden.input.offline-registry-publish
  "Keep the archived Registry publication inputs in their original frames."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-lexical-callbacks :as lexical]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-positional-callbacks :as positional]
    [graphden.input.offline-registry-semver :as semver]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private archived-writers
  #{#uuid "65d9e284-fc13-50b7-872b-a71e12d71978"
    #uuid "8a6ce9f4-0346-50e7-85cd-67e8d8d8f662"
    #uuid "bce41268-b446-5f92-b13a-44d1a9681529"
    #uuid "bd85ec10-5904-5bfe-99a1-abc3c5e24c0d"
    #uuid "f0f491a8-973a-5999-9757-9c9968049358"})


(def ^:private previous-row (ids/fn-id "app.registry" :_pub-prev-row))
(def ^:private previous-name-writer #uuid "7d373f90-78ad-5c80-9d5d-4910c3f91c03")
(def ^:private previous-version-reader #uuid "c8fdef3c-f65a-5f79-9e24-442acfd8a84f")
(def ^:private previous-spec (ids/fn-id "app.registry" :_pub-prev-spec))
(def ^:private json-mount (ids/fn-id "app.registry" :api-packages-publish))
(def ^:private json-handler (ids/fn-id "app.registry" :publish-package-handler))
(def ^:private split (ids/fn-id "core.strings" :str-split))
(def ^:private split-limit (ids/slot-id split :limit))


(defn- previous-version-reader?
  [index graph reader]
  (let [parts (ids/slot-id (ids/fn-id "core.strings" :str) :parts)
        writer (get-in graph [:binding-by-fn-slot [previous-spec parts]])
        [item & others] (filter #(= {:as :pkg-version} (:value %)) (get-in graph [:items-by-binding (:id writer)]))
        position {:item-id (:id item) :item-owner previous-spec :item-position (:position item) :list-slot-id parts}]
    (and (= previous-version-reader (:slot-id reader)) (= previous-spec (:fn-id reader))
         item (empty? others)
         (or (not (:item-id reader)) (= position (select-keys reader (keys position))))
         (ordinary/exact-list-reader? index graph (merge reader position)))))


(defn- list-readers
  [index graph owner writer]
  (let [literal? (true? (:value-present writer))
        observe (if literal? routes/literal-reader-index routes/reference-reader-index)
        owns-writer? #(= (:id writer) (:binding-id (key %)))
        capture (fn [arguments]
                  (let [{:keys [complete? readers-by-origin initializers]} (observe graph owner writer arguments)
                        readers (into #{} (comp (filter owns-writer?) (mapcat val)) readers-by-origin)
                        modes (into #{} (comp (filter owns-writer?) (mapcat val) (map :mode)) initializers)]
                    (when (and complete? (seq readers) (or literal? (= #{:value} modes))
                               (every? #(and (or (seq (:uses %)) (:item-id %))
                                             (ordinary/exact-list-reader? index graph %)) readers))
                      readers)))
        accepted (:accepted (surface/surface-names owner graph))
        supplied (surface/translate-arguments (surface/surface-entries owner graph)
                                              (zipmap (sort accepted) (repeatedly #(Object.))))
        readers (capture {})]
    (when (and (some (comp seq :uses) readers)
               (or (empty? supplied) (= readers (capture supplied)))
               (or (empty? supplied) (not-any? (comp seq :callbacks) readers)
                   (= readers (capture (update-vals supplied (constantly nil))))))
      (ordinary/relay-readers index graph (into #{} (filter (comp seq :uses)) readers)))))


(defn replay-inputs
  "Recover the named publish values whose original uses include ordered list items."
  [source plan history with-schema trusted]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))]
    (if (every? pending archived-writers)
      (let [index (ordinary/index-target source plan)
            writers (filterv (comp archived-writers :id) (:binding source))
            claims (ordinary/inherited-capture-claims source index history (memoize (partial list-readers index)) writers)]
        (or (when (= archived-writers (into #{} (map :writer) claims))
              (ordinary/install-group source plan claims
                                      #(with-schema (fn [] (ordinary/verifies-inherited-values? index claims trusted %)))))
            plan))
      plan)))


(defn- previous-readers
  [index graph]
  (when (= #{:pkg-name :pkg-version} (:accepted (surface/surface-names previous-row graph)))
    (let [fields [:pkg-name :pkg-version]
          physical (fn [reader]
                     (let [site (select-keys reader [:fn-id :slot-id :uses :item-id :item-owner :list-slot-id :item-position :callbacks])]
                       (if (previous-version-reader? index graph reader)
                         (dissoc site :item-id :item-owner :item-position :list-slot-id)
                         site)))
          absent (into #{} (map physical) (:readers (routes/absent-reader-ownership graph previous-row)))
          by-field (into {} (map (fn [key]
                                   [key (into #{} (map physical) (:readers (routes/supplied-reader-ownership graph previous-row key)))])) fields)
          entries (surface/surface-entries previous-row graph)
          marker (Object.)
          peer (Object.)
          profile (fn [field args]
                    (let [translated (surface/translate-arguments entries (assoc args field marker))
                          {:keys [complete? reads]} (routes/forwarding-origin-index graph previous-row translated)]
                      (when complete?
                        (into #{} (keep (fn [{:keys [reader origin]}]
                                          (when (and (= :supplied (:kind origin)) (identical? marker (:value origin))) (physical reader)))) reads))))]
      (when (and (= [2 1] (mapv (comp count by-field) fields))
                 (= previous-version-reader (:slot-id (first (by-field :pkg-version))))
                 (every? (fn [reader]
                           (and (absent reader) (seq (:uses reader)) (empty? (:callbacks reader))
                                (if (:item-id reader) (ordinary/exact-list-reader? index graph reader)
                                    (or (seq (routes/native-reader-slots graph reader))
                                        (previous-version-reader? index graph reader))))) (mapcat by-field fields))
                 (every? (fn [[field other]]
                           (every? #(= (by-field field) (profile field %)) [{} {other nil} {other peer}]))
                         [fields (vec (reverse fields))]))
        by-field))))


(defn- previous-projections
  [list-uses input stamp writer member-position reader-fields]
  (let [sources {:pkg-name (:slot-id writer) :pkg-version previous-version-reader}]
    (mapv (fn [[field readers]]
            (let [slot (sources field)]
              {:owner previous-row :writer (when (= :pkg-name field) (:id writer)) :stamp stamp :name (name field)
               :member {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot}
               :position member-position
               :reads (mapv (fn [{:keys [uses] destination :slot-id}]
                              (let [[scope path] (scoped/replay-address list-uses [uses [destination]])]
                                {:id (migration/derived-id :archived-empty-input-use (if (= :pkg-name field) (:id writer) previous-row) scope path)
                                 :fn-id previous-row :scope-path scope :target-path path :expression-kind "projection"
                                 :value-present false :projection-scope-path [] :projection-path [slot]}))
                            (sort-by :uses readers))})) reader-fields)))


(defn- previous-callers
  [source plan readers name-field]
  (let [index (ordinary/index-target source plan)
        version-fn (ids/fn-id "app.registry" :_pub-prev-version)
        address (juxt :fn-id :scope-path :target-path)
        occupied (into #{} (map address) (vals (:by-id index)))
        archived (into #{} (map :id) (concat (:binding source) (:binding-list-item source)))
        versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
        stamps (juxt :branch-id :change-id :change-revision :deleted-at)
        matches (into {} (for [[field sites] readers
                               {:keys [uses slot-id]} sites
                               :let [scope (if (and (= :pkg-name field)
                                                    (= version-fn (get-in index [:by-id (first uses) :ref-fn-id])))
                                             (subvec uses 0 1) uses)]]
                           [[scope [slot-id]] (if (= :pkg-name field) name-field previous-version-reader)]))
        calls (into #{} (keep (fn [[id row]] (when (= previous-row (:ref-fn-id row)) id))) (:by-id index))
        candidates
        (keep (fn [{:keys [scope-path target-path] :as row}]
                (let [[cut & others] (keep-indexed (fn [n edge] (when (calls edge) (inc n))) scope-path)]
                  (when (and cut (empty? others))
                    (when-let [field (matches [(subvec scope-path cut) target-path])]
                      {:row row :reader [(subvec scope-path cut) target-path]
                       :destination (assoc row :scope-path (subvec scope-path 0 cut) :target-path [field])}))))
              (vals (:by-id index)))
        cohorts (vals (group-by (comp address :destination) candidates))
        history-keys [:fn-id :scope-path :target-path :expression-kind :value-present :projection-path :projection-scope-path]
        certified?
        (fn [cohort]
          (let [{:keys [destination]} (first cohort)
                [field] (:target-path destination)
                expected (into #{} (keep (fn [[reader port]] (when (= port field) reader))) matches)
                rows (map :row cohort)
                events (mapcat #(versions (:id %)) rows)]
            (and (not (occupied (address destination)))
                 (= (count cohort) (count expected)) (= expected (set (map :reader cohort)))
                 (apply = (map (juxt :projection-scope-path :projection-path) rows))
                 (apply = (map stamps events))
                 (every? (fn [{:keys [id projection-path] :as row}]
                           (let [[event & others] (versions id)]
                             (and event (empty? others) (nil? (:deleted-at event)) (not (archived id))
                                  (= (mapv row history-keys) (mapv event history-keys))
                                  (= "projection" (:expression-kind row)) (false? (:value-present row))
                                  (= [] (:projection-scope-path row)) (= 1 (count projection-path))
                                  (not-any? some? (map row [:ref-fn-id :resolver-fn-id :type-override-fn-id :terminal :required :public-name])))))
                         rows))))]
    (when (and (seq cohorts) (every? certified? cohorts))
      (let [pairs (mapv (fn [rows]
                          (let [[kept & removed] (sort-by (comp :id :row) rows)]
                            [(:destination kept) (mapv (comp :id :row) removed)])) cohorts)
            moved (into {} (map (fn [[row _]] [(:id row) row])) pairs)
            removed (into #{} (mapcat second) pairs)
            edit (fn [id-key rows]
                   (into [] (comp (remove (comp removed id-key))
                                  (map (fn [row]
                                         (if-let [destination (moved (id-key row))]
                                           (merge row (select-keys destination [:scope-path :target-path])) row)))) rows))
            prior-rows (map :row candidates)
            origin (fn [{:keys [fn-id scope-path target-path]}] [[fn-id scope-path] target-path])]
        (-> plan
            (update-in [:additions :input-binding] (partial edit :id))
            (update-in [:additions :input-binding-version] (partial edit :input-binding-id))
            (update-in [:mapping :binding-origins]
                       #(into (apply dissoc % (map origin prior-rows))
                              (map (juxt origin :id)) (vals moved))))))))


(defn- checked-previous-inputs?
  [source plan cuts with-schema trusted]
  (let [target-at (revisions/structured-target-at source plan)]
    (with-schema
      (fn []
        (every? (fn [cut]
                  (try
                    (let [target (ordinary/index-target (target-at cut) {})
                          {:keys [analysis]} (compile/analyze-stored (view/collect-frozen previous-row target) previous-row trusted)]
                      (and (= :checked (:status analysis))
                           (= #{:pkg-name :pkg-version}
                              (into #{} (map :name) (get-in analysis [:public-input :root :fields])))))
                    (catch clojure.lang.ExceptionInfo error
                      (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                        false
                        (throw error))))) cuts)))))


(defn replay-previous-inputs
  "Keep the previous-version lookup's named arguments and its resolver default."
  [source plan {:keys [graph cuts latest]} with-schema trusted]
  (let [writer (some #(when (= previous-name-writer (:id %)) %) (:binding source))
        index (ordinary/index-target source plan)
        input (get-in index [:fns previous-row :input-type-fn-id])
        branch (get-in source [:branch 0 :id])
        stamps {:branch branch :writers (group-by :binding-id (:binding-version source))
                :functions (group-by :fn-id (:fn-version source))}
        stamp (when writer (ordinary/archived-writer-stamp stamps writer))]
    (if (and graph stamp input (= previous-row (:fn-id writer))
             (= [previous-row [] [(:slot-id writer)] nil false]
                ((juxt :fn-id :scope-path :target-path :expression-kind :value-present) (get-in index [:by-id previous-name-writer])))
             (some #(= [:cross-reference-input previous-name-writer] ((juxt :code :id) %)) (:exceptions plan)))
      (let [since (subseq cuts >= (:change-revision stamp))
            readers (previous-readers index (graph latest))]
        (or (when (and readers (every? #(= readers (previous-readers index (graph %))) since))
              (let [lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                    uses (scoped/list-uses source (:by-id index) lists branch)
                    position (inc (reduce max -1 (keep :position (get-in index [:members input]))))
                    claims (previous-projections uses input stamp writer position readers)]
                (when-let [declared (ordinary/install-group source plan claims (constantly true))]
                  (when-let [rebased (semver/rebase-resolver-readers source declared)]
                    (when-let [forwarded (previous-callers source rebased readers (:slot-id writer))]
                      (when (checked-previous-inputs? source forwarded since with-schema trusted)
                        forwarded))))))
            plan))
      plan)))


(defn- mount-analysis
  [index root trusted]
  (:analysis (compile/analyze-stored (view/collect-frozen root index) root trusted)))


(defn- archived-handler-reads
  [lists handler graph arguments]
  (let [entries (surface/surface-entries handler graph)
        {:keys [complete? reads]} (routes/forwarding-origin-index graph handler (surface/translate-arguments entries arguments))]
    (when complete?
      (group-by (fn [{:keys [reader]}]
                  [(first (scoped/replay-address lists [(:uses reader) []]))
                   (:fn-id reader) (:slot-id reader)]) reads))))


(defn- omitted-rows
  [{:keys [mount native field value identity-tag]} index graph reads root-path analysis addresses]
  (mapv (fn [[[root path] [slot]]]
          (when (and (= mount root) (= field slot) (< (count root-path) (count path))
                     (= root-path (subvec path 0 (count root-path))))
            (let [node (get-in analysis [:scopes path])
                  [hit & others] (reads [(subvec path (count root-path)) (:fn-id node) slot])]
              (when (and hit (empty? others) (= :absent (get-in hit [:origin :kind]))
                         (= native (get-in node [:signature-source :base-fn-id]))
                         (ordinary/exact-list-reader? index graph (:reader hit)))
                {:id (migration/derived-id identity-tag root path slot)
                 :fn-id root :scope-path path :target-path [slot] :expression-kind "value" :value-present true :value value}))))
        addresses))


(defn- finish-mount
  [{:keys [mount handler handler-fields] :as omission} source {:keys [graph cuts births latest]} with-original trusted plan]
  (let [target-at (revisions/structured-target-at source plan)
        index (ordinary/index-target (target-at latest) {})
        before (mount-analysis index mount trusted)
        [edge & others] (filter #(= handler (:target-fn-id %)) (:dependencies before))
        binding-id (:binding-id edge)
        writer (some #(when (= binding-id (:id %)) %) (:binding source))
        stamps {:branch (get-in source [:branch 0 :id]) :writers (group-by :binding-id (:binding-version source))
                :functions (group-by :fn-id (:fn-version source))}
        stamp (when writer (ordinary/archived-writer-stamp stamps writer))
        captures (into #{} (map :target) (mapcat :external-captures (vals (:closures before))))]
    (when (and stamp (= :checked (:status before)) (empty? others) (seq captures)
               (= (births handler) (births mount) (:change-revision stamp)))
      (let [ordered (sort captures)
            since (subseq cuts >= (:change-revision stamp))
            lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
            uses (scoped/list-uses source (:by-id index) lists (:branch-id stamp))
            alternatives (with-original
                           (fn []
                             (vec (for [cut since
                                        :let [g (graph cut)]
                                        args [{} {:request nil} {:request (Object.)}]]
                                    (when (and (lexical/original-handler? g mount writer)
                                               (= #{} (:accepted (surface/surface-names mount g)))
                                               (= handler-fields (:accepted (surface/surface-names handler g))))
                                      (when-let [reads (archived-handler-reads uses handler g args)]
                                        (omitted-rows omission index g reads (second (:to edge)) before ordered)))))))
            [chosen & remaining] alternatives]
        (when (and (seq chosen) (every? some? chosen) (every? #{chosen} remaining))
          (let [candidate (reduce #(ordinary/append-archived-projection %1 index stamp %2) plan chosen)
                frozen (revisions/structured-target-at source candidate)
                after (mount-analysis (ordinary/index-target (frozen latest) {}) mount trusted)]
            (when (and (= (count chosen) (- (count (get-in candidate [:additions :input-binding]))
                                            (count (get-in plan [:additions :input-binding]))))
                       (lexical/preserved-callbacks? before after captures)
                       (every? (fn [cut]
                                 (let [target (ordinary/index-target (frozen cut) {})
                                       {:keys [analysis]} (compile/compile-stored (view/collect-frozen mount target) mount trusted)]
                                   (and (empty? (get-in analysis [:public-input :root :fields]))
                                        (not-any? (comp seq :external-captures) (vals (:closures analysis)))))) since))
              candidate)))))))


(defn replay-json-mount
  "Keep omitted split limits and original positional cells in the archived JSON route."
  [source plan history with-original trusted]
  (let [signature (get-in trusted [split :signature])]
    (if (and (:graph history) (get-in history [:births json-mount])
             (= {:string :text :separator :text :limit [:union :int :null]} (:args signature))
             (= [split :str-split [:list :text] #{}] ((juxt :fn-id :name :return :effects) signature))
             (= [split-limit false] ((juxt :field-id :required) (get-in signature [:physical-abi :arguments :limit]))))
      (try
        (let [omission {:mount json-mount :handler json-handler :handler-fields #{:request :limit} :native split :field split-limit
                        :value nil :identity-tag :archived-json-publish-split-limit}
              finish (partial finish-mount omission source history with-original trusted)]
          (or (finish plan)
              (positional/replay-with-complete-surface source plan history trusted json-mount finish {:versioned? true})))
        (catch clojure.lang.ExceptionInfo error
          (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
            plan
            (throw error))))
      plan)))
