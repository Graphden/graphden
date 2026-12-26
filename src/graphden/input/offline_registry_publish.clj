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
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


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
(def ^:private panel-mount (ids/fn-id "app.registry" :api-packages-panel-publish))
(def ^:private panel-handler (ids/fn-id "app.registry" :_pkg-publish-panel-handler))
(def ^:private split (ids/fn-id "core.strings" :str-split))
(def ^:private split-limit (ids/slot-id split :limit))
(def ^:private hiccup (ids/fn-id "web.html" :hiccup))
(def ^:private children (ids/slot-id hiccup :children))
(def ^:private export-panel (ids/fn-id "app.registry" :_pkg-publish-bundle))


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


(defn- panel-request-observation
  [index graph analysis lists]
  (let [[edge & others] (filter #(= panel-handler (:target-fn-id %)) (:dependencies analysis))
        [root prefix] (:to edge)
        marker (Object.)
        request (ids/slot-id export-panel :request)
        marker-reads (archived-handler-reads lists panel-handler graph {:request marker})
        expected (into #{} (keep (fn [[key hits]]
                                   (when (some #(identical? marker (get-in % [:origin :value])) hits) key))) marker-reads)
        sites (get-in analysis [:closures (:from edge) :call-sites])
        coordinates (mapv (fn [{:keys [target parameter value-path]}]
                            (let [[[owner path] [slot :as fields]] target]
                              (when (and (= [root :request []] [owner parameter value-path]) (= 1 (count fields))
                                         (< (count prefix) (count path)) (= prefix (subvec path 0 (count prefix))))
                                [(subvec path (count prefix)) (get-in analysis [:scopes path :fn-id]) slot]))) sites)
        expanded (mapcat (fn [[p owner slot :as site]]
                           (if (= [export-panel request] [owner slot])
                             (for [{:keys [scope-path target-path] :as row} (get-in index [:bindings export-panel])
                                   :when (= ["projection" [] [request]]
                                            ((juxt :expression-kind :projection-scope-path :projection-path) row))
                                   :let [path (into p scope-path)]]
                               [path (get-in analysis [:scopes (into prefix path) :fn-id]) (first target-path)])
                             [site])) coordinates)]
    (when (and edge (empty? others) (= root panel-mount) (seq expected) (every? some? coordinates)
               (= (count expanded) (count expected)) (= expected (set expanded)))
      {:rows (mapv (fn [[path _ slot]] [path slot]) (sort coordinates)) :edge edge})))


(defn- preserves-panel-request?
  [before after {:keys [edge rows]} request-field]
  (let [outer (:from edge)
        [root prefix :as frame] (:to edge)
        consumed (into #{} (map (fn [[path field]] [[root (into prefix path)] [field]])) rows)
        old (get-in before [:closures outer :callable-type])
        new (get-in after [:closures outer :callable-type])
        request (:request (types/fn-args old))
        domain (types/strip-null request)
        expected (-> (update-vals (:closures before)
                                  #(update % :external-captures (fn [captures] (filterv (complement (comp consumed :target)) captures))))
                     (update outer dissoc :call-sites :callable-type))]
    (and (= :checked (:status after))
         (= (:dependencies before) (:dependencies after))
         (= expected (update (:closures after) outer dissoc :call-sites :callable-type))
         (= #{:request} (set (keys (types/fn-args old))))
         (or (= :any request)
             (and (= #{:null domain} (set (types/union-members request)))
                  (types/map-type? domain) (= :any (types/map-val domain))))
         (= {:request :any} (types/fn-args new))
         (= (types/fn-ret old) (types/fn-ret new))
         (= (types/fn-effects old) (types/fn-effects new))
         (= (types/fn-execution old) (types/fn-execution new))
         (= [{:target [frame [request-field]] :parameter :request :value-path []}]
            (mapv #(select-keys % [:target :parameter :value-path]) (get-in after [:closures outer :call-sites]))))))


(defn- install-panel-request
  [source {:keys [graph cuts births latest]} with-original trusted plan]
  (let [birth (births panel-handler)
        target-at (revisions/structured-target-at source plan)
        index (ordinary/index-target (target-at latest) {})
        before (mount-analysis index panel-mount trusted)
        [stamp & later] (filter #(= panel-handler (:fn-id %)) (:fn-version source))
        input (get-in index [:fns panel-handler :input-type-fn-id])
        branch (get-in source [:branch 0 :id])
        slot-id (ids/slot-id panel-handler :request)
        member-id (ids/fn-slot-id input slot-id)]
    (when (and stamp (empty? later) (nil? (:deleted-at stamp)) (= branch (:branch-id stamp))
               (= birth (births panel-mount) (:change-revision stamp))
               (= :checked (:status before)) (uuid? input) (not (get-in index [:fields slot-id])))
      (let [since (subseq cuts >= birth)
            lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
            uses (scoped/list-uses source (:by-id index) lists branch)
            looked-up (mapv (fn [cut]
                              [cut (if (= cut latest) before
                                       (mount-analysis (ordinary/index-target (target-at cut) {}) panel-mount trusted))]) since)
            profile (with-original
                      (fn []
                        (mapv (fn [[cut analysis]]
                                (let [original (graph cut)
                                      snapshot (if (= cut latest) index (ordinary/index-target (target-at cut) {}))
                                      observed (panel-request-observation snapshot original analysis uses)
                                      writer (some #(when (= (get-in observed [:edge :binding-id]) (:id %)) %) (:binding source))]
                                  (when (and observed writer (lexical/original-handler? original panel-mount writer)
                                             (= [:request] (get-in analysis [:closures (get-in observed [:edge :from]) :parameters])))
                                    observed))) looked-up)))
            [chosen & remaining] profile]
        (when (and chosen (every? #{chosen} remaining))
          (let [slot {:id slot-id :name "request" :type-fn-id (ids/primitive-fn-id :any) :required false}
                member {:id member-id :fn-id input :slot-id slot-id
                        :position (inc (reduce max -1 (keep :position (get-in index [:members input]))))}
                event (assoc (merge member (select-keys stamp [:branch-id :change-id :change-revision :created-at :author-id :author-label]))
                             :id (migration/derived-id :archived-panel-publish-request-member member-id (:id stamp)) :fn-slot-id member-id)
                staged (-> plan (update-in [:additions :slot] conj slot)
                           (update-in [:additions :fn-slot] conj member) (update-in [:additions :fn-slot-version] conj event))
                target (ordinary/index-target ((revisions/structured-target-at source staged) latest) {})
                rows (mapv (fn [[path field]]
                             {:id (migration/derived-id :archived-panel-publish-request-reader panel-handler path field)
                              :fn-id panel-handler :scope-path path :target-path [field] :expression-kind "projection"
                              :value-present false :projection-scope-path [] :projection-path [slot-id]}) (:rows chosen))
                candidate (reduce #(ordinary/append-archived-projection %1 target stamp %2) staged rows)
                view-at (revisions/structured-target-at source candidate)
                check (fn [[cut original]]
                        (preserves-panel-request? original
                                                  (mount-analysis (ordinary/index-target (view-at cut) {}) panel-mount trusted)
                                                  chosen slot-id))]
            (when (and (= (count rows) (- (count (get-in candidate [:additions :input-binding]))
                                          (count (get-in plan [:additions :input-binding]))))
                       (every? check looked-up))
              candidate)))))))


(defn replay-panel-mount
  "Keep the original request readers and absent children in the archived form route."
  [source plan history with-original trusted]
  (let [signature (get-in trusted [hiccup :signature])]
    (if (and (:graph history) (get-in history [:births panel-mount])
             (= [hiccup :hiccup #{}] ((juxt :fn-id :name :effects) signature))
             (= [:list (:return signature)] (get-in signature [:args :children]))
             (= [children false] ((juxt :field-id :required) (get-in signature [:physical-abi :arguments :children]))))
      (try
        (let [omission {:mount panel-mount :handler panel-handler :handler-fields #{:request} :native hiccup :field children
                        :value [] :identity-tag :archived-panel-publish-empty-children}
              finish (fn [candidate]
                       (when-let [request (install-panel-request source history with-original trusted candidate)]
                         (finish-mount omission source history with-original trusted request)))]
          (or (finish plan)
              (positional/replay-with-complete-surface source plan history trusted panel-mount finish {:versioned? true})))
        (catch clojure.lang.ExceptionInfo error
          (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
            plan
            (throw error))))
      plan)))


(def ^:private registry (partial ids/fn-id "app.registry"))
(def comparisons [(registry :_pub-fn-changes) (registry :_pub-dep-changes)])
(def ^:private dependency-rows (registry :_dep-change-rows))


(defn- only
  [[one & more]]
  (when (empty? more) one))


(defn- index-argument?
  [graph owner edge slot name]
  (let [site (only (:readers (routes/supplied-reader-ownership graph owner name)))]
    (and site (= [name] (:names (surface/surface-names owner graph)))
         (= [slot [edge] [] nil] (mapv site [:slot-id :uses :callbacks :item-id])))))


(defn- index-argument
  "Older installations bind the input collection directly. Follow the
   installed writer, preserving its identity and the independent key callback."
  [{:keys [target stock histories projected root member-events origins timeline] :as ctx}
   closure [name reader]]
  (let [row (only (for [id closure
                        :let [rows (get-in target [:bindings id])]
                        :when (some #(= (registry :_compat-key) (:ref-fn-id %)) rows)
                        r rows
                        :when (= reader (:ref-fn-id r))]
                    r))
        owner (:fn-id row)
        edge (:id row)
        input (get-in target [:fns owner :input-type-fn-id])
        event (revisions/single-root-event root (get-in histories [:binding edge]))
        members (get-in target [:members input])
        member (only (filter #(= name (keyword (get-in stock [:fields (:slot-id %) :name])))
                             (get-in stock [:members input])))
        slot (:slot-id member)
        address [[owner [edge]] [slot]]
        id (migration/derived-id :compatibility-index-argument owner edge slot)]
    (when (and row member event (= 2 (count members))
               (= 2 (count (get-in target [:bindings owner])))
               (= #{reader (registry :_compat-key)} (set (map :ref-fn-id (get-in target [:bindings owner]))))
               (= "coll" (get-in target [:fields (:slot-id event) :name]))
               (= [owner [] [(:slot-id event)] "ref" reader]
                  (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
               (migration/same-edn? (migration/path-binding {} event true)
                                    (revisions/single-root-event root (projected edge)))
               (= input (:fn-id member)) (uuid? slot)
               (not-any? #(= slot (:slot-id %)) members)
               (not (or (member-events (ids/fn-slot-id input slot)) (projected id) (origins address)))
               (migration/same-edn? (get-in stock [:fields slot]) (get-in target [:fields slot]))
               (every? #(index-argument? ((:graph @timeline) %) owner edge slot name)
                       (subseq (revisions/closure-cuts ctx closure) >= (:created-at event))))
      {:owner owner :input input :events [event] :steps {edge event}
       :members [(assoc member :position 2 :id (ids/fn-slot-id input slot))]
       :routes [{:id id :fn-id owner :scope-path [edge] :target-path [slot] :expression-kind "projection"
                 :projection-scope-path [] :projection-path [slot] :value-present false}]})))


(defn- comparison-order
  "The previous package lookup exposes name and version. Keep it ahead
   of the bundle reader by ordering only new memberships at activation."
  [{:keys [members routes events slots] :as frame} issues]
  (let [[fresh bundle previous :as rows] (sort-by :position members)
        writers (filter :binding-id events)
        labels (filterv :public-name routes)
        [event] writers]
    (when (and (= [1 2 3] (mapv :position rows))
               (= 2 (count writers) (count issues))
               (= (set (map :id issues)) (set (map :binding-id writers)))
               (= 1 (count (set (map :created-at writers))))
               (= #{(:slot-id fresh)} (set (keys slots)))
               (some #(= (:slot-id previous) (:slot-id %)) writers)
               (= #{"pkg-name" "pkg-version"} (set (map :public-name labels)))
               (= 2 (count labels)))
      (-> frame
          (assoc :members [(assoc previous :position 1) bundle (assoc fresh :position 3)]
                 :labels labels :routes (filterv (complement :public-name) routes))
          (assoc-in [:births (:slot-id bundle)] event)))))


(defn- local-items
  "Bind the two reads to the item of this comparison. The shared mapper
   keeps its original contract and is not modified for unrelated callers."
  [{:keys [target projected origins]} {:keys [owner routes] :as comparison} items]
  (let [edges (set (keep (fn [{[edge] :scope-path}]
                           (when (= dependency-rows (get-in target [:by-id edge :ref-fn-id])) edge))
                         routes))
        edge (only edges)
        prefix #(into [edge] %)
        move (fn [r]
               (-> r
                   (assoc :id (migration/derived-id :publication-item owner edge (:id r)) :fn-id owner)
                   (update :scope-path prefix)
                   (update :projection-scope-path prefix)))
        readers (mapv move (:routes items))]
    (when (and edge (get-in comparison [:steps edge])
               (every? (fn [{:keys [id scope-path projection-scope-path target-path]}]
                         (and (< 2 (count scope-path)) (= projection-scope-path (subvec scope-path 0 2))
                              (not (or (projected id) (get-in target [:by-id id])
                                       (origins [[owner scope-path] target-path])))))
                       readers))
      (-> comparison
          (update :routes into readers)
          (update :steps merge (:steps items))))))


(defn installed-comparisons
  "Replay both compatibility checks with their common publication event."
  [ctx groups candidate closure]
  (let [comparisons* (mapv #(comparison-order (candidate ctx %) (groups %)) comparisons)
        scopes (mapv closure comparisons)
        items (candidate ctx dependency-rows)]
    (when (and (every? some? comparisons*) (every? seq scopes) items
               ((second scopes) dependency-rows)
               (= 2 (count (:routes items))) (empty? (:members items))
               (every? #(and (= 1 (count (:projection-scope-path %)))
                             (= "item" (get-in ctx [:target :fields (first (:target-path %)) :name])))
                       (:routes items)))
      (let [indexes (mapv (partial index-argument ctx (first scopes))
                          [[:old-fns (registry :_compat-old-public)] [:new-fns (registry :_compat-new-public)]])]
        (when (every? some? indexes)
          (when-let [dependencies (local-items ctx (second comparisons*) items)]
            {:frames (conj indexes (first comparisons*) dependencies)
             :owners (into comparisons (map :owner indexes))}))))))
