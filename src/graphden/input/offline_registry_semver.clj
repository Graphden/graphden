(ns graphden.input.offline-registry-semver
  "Lower the archived selector's original arguments and their name precedence."
  (:refer-clojure :exclude [selector])
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.archived-alias-reads :as alias-reads]
    [graphden.input.migration :as migration]
    [graphden.input.offline-form-aliases :as form-aliases]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-types :as offline-types]
    [graphden.input.rows :as input-rows]
    [graphden.input.source-alias-shadow :as aliases]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.field-history :as field-history]
    [graphden.packages.records.ids :as ids]))


(def ^:private selector (ids/fn-id "app.registry" :semver-pick))
(def ^:private aliased (ids/fn-id "app.registry" :_pkgv-resolved))
(def ^:private resolver (ids/fn-id "app.registry" :resolve-package-version))
(def ^:private constraint-fn (ids/fn-id "app.registry" :_semver-constraint))
(def ^:private spec (ids/slot-id selector :spec))
(def ^:private versions (ids/slot-id selector :versions))


(defn- position
  [{:keys [fn-id scope-path target-path]}]
  [fn-id scope-path target-path])


(defn- new-row
  [owner scope path expression]
  (merge {:id (migration/derived-id :archived-semver-input owner scope path)
          :fn-id owner :scope-path scope :target-path path :value-present false}
         expression))


(defn- projection
  [field]
  {:expression-kind "projection" :projection-scope-path [] :projection-path [field]})


(defn- observed
  [graph owner cases]
  (let [translate (partial surface/translate-arguments (surface/surface-entries owner graph))
        runs (mapv #(routes/forwarding-origin-index graph owner (translate %)) cases)]
    (when (every? :complete? runs) (mapv :reads runs))))


(defn- marked
  [reads marker]
  (into #{} (keep (fn [{:keys [reader origin]}]
                    (when (and (= :supplied (:kind origin)) (identical? marker (:value origin))) reader))) reads))


(defn- site
  [reader]
  [(:uses reader) [(:slot-id reader)]])


(defn- stored-site
  [target scope]
  (get-in target [:by-id (peek scope) :ref-fn-id]))


(defn- selector-rows
  [target graph]
  (let [version (Object.)
        requested (Object.)
        [reads] (observed graph selector [{:versions version :spec requested}])
        [version-reader & extra] (marked reads version)
        spec-readers (marked reads requested)
        [usage output] (site version-reader)
        [sort-call] usage
        sort-owner (stored-site target [sort-call])
        filter-owner (stored-site target usage)
        sort-native (ids/fn-id "core.hof" :sort-by)
        filter-native (ids/fn-id "core.hof" :filter)
        [constraint & others] (filter #(= constraint-fn (:ref-fn-id %)) (get-in target [:bindings filter-owner]))
        original-port (ids/slot-id (ids/fn-id "app.registry" :semver-satisfies?) :constraint)
        original-constraint (get-in graph [:binding-by-fn-slot [filter-owner original-port]])
        capture (ids/slot-id (ids/fn-id "app.registry" :_anon-9e620e2be119798a) :spec)
        spec-sites (into #{} (map :uses) spec-readers)]
    (when (and version-reader (empty? extra) (= 2 (count usage)) (= (count spec-readers) (count spec-sites) 4)
               (= [sort-native] (get-in target [:fns sort-owner :parent-ids]))
               (= [filter-native] (get-in target [:fns filter-owner :parent-ids]))
               (= (peek output) (ids/slot-id filter-owner :versions))
               (empty? others) (= (:id constraint) (:id original-constraint))
               (= ["ref" [] [(migration/derived-id :lexical-field (:id constraint))]]
                  ((juxt :expression-kind :scope-path :target-path) constraint))
               (every? #(= (conj usage (:id constraint)) (vec (take 3 %))) spec-sites)
               (some #(= capture (:slot-id %)) spec-readers)
               (some #(= capture (:slot-id %)) (get-in target [:members (get-in target [:fns filter-owner :input-type-fn-id])])))
      (let [row (partial new-row selector)]
        (into (aliases/empty-list-default-rows row usage output versions) (aliases/optional-value-rows row usage [capture] spec))))))


(defn- priorities
  [graph]
  (let [spec-marker (Object.)
        version-marker (Object.)
        inputs [{} {:spec spec-marker} {:pkg-version version-marker}
                {:spec spec-marker :pkg-version version-marker} {:spec nil :pkg-version version-marker}
                {:spec spec-marker :pkg-version nil}]
        runs (observed graph aliased inputs)
        selected (fn [reads] (filter #(= :spec (get-in % [:reader :name])) reads))
        readers (when runs (marked (nth runs 1) spec-marker))
        both (when runs (selected (nth runs 3)))
        choices (into {} (keep (fn [{:keys [reader origin]}]
                                 (when (readers reader)
                                   [reader (condp identical? (:value origin) spec-marker :spec version-marker :pkg-version nil)]))) both)]
    (when (and (= {:spec 3 :pkg-version 1} (frequencies (vals choices)))
               (= readers (marked (nth runs 2) version-marker) (set (keys choices)))
               (every? (fn [[arguments reads]]
                         (let [hits (filter (comp readers :reader) reads)]
                           (and (= readers (set (map :reader hits))) (= (count readers) (count hits))
                                (every? (fn [{:keys [reader origin]}]
                                          (let [initial (choices reader)
                                                bound-second (if (= initial :spec) :pkg-version :spec)
                                                chosen (some #(when (contains? arguments %) %) [initial bound-second])]
                                            (if chosen
                                              (and (= :supplied (:kind origin))
                                                   (identical? (arguments chosen) (:value origin)))
                                              (= :absent (:kind origin))))) hits))))
                       (map vector inputs runs)))
      choices)))


(defn- stamp
  [version foreign row]
  (assoc (merge (select-keys version [:branch-id :change-id :change-revision :created-at :author-id :author-label])
                (cond-> (dissoc row :org-id)
                  (= :fn-id foreign) (dissoc :parent-ids :namespace-id)))
         foreign (:id row) :id (migration/derived-id :archived-semver-input-version foreign (:id row) (:id version))))


(defn- append
  [plan target rows birth]
  (let [entities {:fn (:fns target) :slot (:fields target)
                  :fn-slot (into {} (map (juxt :id identity)) (mapcat val (:members target)))
                  :input-binding (:by-id target)}
        normalize #(into {} (remove (comp nil? val)) %)
        safe? (fn [[kind additions]]
                (and (= (count additions) (count (set (map :id additions))))
                     (every? (fn [{:keys [id] :as row}]
                               (if-let [prior (get-in entities [kind id])]
                                 (and (#{:fn :slot :fn-slot} kind) (= (normalize prior) (normalize row)))
                                 true)) additions)))
        addresses (set (map position (vals (:by-id target))))
        bindings (:input-binding rows)]
    (when (and (every? safe? rows) (every? #(do (input-rows/normalize %) true) bindings)
               (= (count bindings) (count (set (map position bindings))))
               (not-any? (comp addresses position) bindings))
      (reduce-kv (fn [p kind additions]
                   (let [new (remove (comp (entities kind) :id) additions)
                         foreign (keyword (str (name kind) "-id"))
                         version-kind (keyword (str (name kind) "-version"))]
                     (cond-> (update-in p [:additions kind] (fnil into []) new)
                       (not= kind :slot) (update-in [:additions version-kind] (fnil into []) (map (partial stamp birth foreign) new)))))
                 plan rows))))


(defn- inherited-rows
  [target graph source]
  (let [input (get-in target [:fns aliased :input-type-fn-id])
        choices (priorities graph)
        lists (into #{} (map :binding-id) (:binding-list-item source))
        [root & other-roots] (remove :base-branch-id (:branch source))
        list-uses (when (and root (empty? other-roots)) (scoped/list-uses source (:by-id target) lists (:id root)))]
    (when-let [{:keys [selectors rows]}
               (when (and choices list-uses) (form-aliases/two-selectors target aliased input spec :pkg-version {:reuse-alias? true}))]
      (let [[prefer-spec prefer-version] selectors
            source-fields {:spec prefer-spec :pkg-version prefer-version}
            entries (mapv (fn [[reader name]]
                            (let [[scope path] (scoped/replay-address list-uses (site reader))
                                  original (when (<= 3 (count scope))
                                             (let [parent (stored-site target (subvec scope 0 2))]
                                               (filter #(and (= path (:target-path %))
                                                             (= (:scope-path %) (subvec scope 2)))
                                                       (get-in target [:bindings parent]))))]
                              (when (and (= 1 (count original))
                                         (= "projection" (:expression-kind (first original))))
                                [(new-row aliased scope path (projection (source-fields name))) (:id (first original))])))
                          (sort-by (comp site key) choices))]
        (when (every? some? entries)
          {:rows (update rows :input-binding into (map first entries))
           :reader-sites (into #{} (map (comp (juxt :scope-path :target-path) first)) entries)
           :receipt (alias-reads/declaration (into {} (map (fn [[r id]] [(:id r) id])) entries))})))))


(defn- attach-receipt
  [rows original receipt]
  (let [id (:id original)]
    (if (some #(= id (:id %)) rows)
      (mapv #(cond-> % (= id (:id %)) (assoc :constraint receipt)) rows)
      (conj (vec rows) (assoc original :constraint receipt)))))


(def ^:private event-keys [:branch-id :change-id :change-revision :created-at :author-id :author-label])


(defn- reader-cut
  "Use the actual final list-item event in the change that introduced
   the complete set of readers. No earlier version can see the selectors."
  [{:keys [histories root projected timeline]} choices]
  (let [edges (set (mapcat :uses (keys choices)))
        events (for [edge edges
                     :let [item (get-in histories [:item edge])
                           raw (revisions/single-root-event root (or item (get-in histories [:binding edge])))
                           saved (revisions/single-root-event root (projected edge))]]
                 (when (and raw saved (= edge (:input-binding-id saved) (or (:item-id raw) (:binding-id raw)))
                            (uuid? (:ref-fn-id raw)) (= (:ref-fn-id raw) (:ref-fn-id saved))
                            (= (mapv raw event-keys) (mapv saved event-keys)))
                   raw))
        branch-change (juxt :branch-id :change-id :change-revision)]
    (when (and (seq events) (every? some? events)
               (apply = (map branch-change events)) (uuid? (:change-id (first events))))
      (let [birth (last (sort-by (juxt :created-at :id) events))
            {:keys [cuts graph root-only?]} @timeline
            start (:created-at birth)]
        (when (and (:item-id birth) (contains? cuts start)
                   (every? root-only? (conj (set (map :ref-fn-id events)) aliased resolver selector))
                   (every? #(= choices (priorities (graph %))) (subseq cuts >= start)))
          birth)))))


(defn- matches-installation?
  [stock rows]
  (let [normalized #(into {} (remove (comp nil? val)) %)]
    (every? (fn [[kind entries]]
              (every? (fn [{:keys [id fn-id] :as row}]
                        (let [expected (case kind
                                         :fn (get-in stock [:fns id])
                                         :slot (get-in stock [:fields id])
                                         :fn-slot (some #(when (= id (:id %)) %) (get-in stock [:members fn-id]))
                                         :input-binding (get-in stock [:by-id id]))]
                          (migration/same-edn? (normalized row) (normalized expected)))) entries)) rows)))


(defn replay-installed
  "Replay the installed two-name selector only once its archived list
   readers exist. Retain the earlier owner version and all original IDs."
  [source plan {:keys [graph target stock root histories installed original] :as ctx} check]
  (let [owner (get-in target [:fns aliased])
        prior (revisions/historical-event root (get-in histories [:fn aliased]))
        approved (get-in stock [:fns aliased :constraint])]
    (or
      (when (and prior owner (nil? (:constraint owner)) (alias-reads/precedence? approved)
                 (installed aliased) (migration/same-edn? (installed aliased) (original aliased)))
        (when-let [{:keys [rows receipt]} (inherited-rows target graph source)]
          (when (and (= approved receipt) (matches-installation? stock rows))
            (when-let [birth (reader-cut ctx (priorities graph))]
              (let [owner-events (filter #(= aliased (:fn-id %)) (get-in plan [:changes :fn-version]))
                    [version & later] owner-events]
                (when (and (empty? later) (= (:id prior) (:id version)) (nil? (:constraint version))
                           (= (:input-type-fn-id owner) (:input-type-fn-id version))
                           (neg? (compare (:created-at prior) (:created-at birth)))
                           (not-any? #(= aliased (:fn-id %)) (get-in plan [:additions :fn-version])))
                  (when-let [candidate (append plan target rows birth)]
                    (let [event (merge version (select-keys birth event-keys)
                                       {:constraint receipt
                                        :id (migration/derived-id :installed-alias-readers aliased (:id birth))})
                          result (-> candidate
                                     (update-in [:changes :fn] attach-receipt owner receipt)
                                     (update-in [:additions :fn-version] conj event))]
                      (when (check result aliased) result)))))))))
      plan)))


(defn- alias-revision
  "Record only the copied alias at the time its membership first existed."
  [birth port prior approved]
  (let [[tag rows] approved
        [entry & more] (filter #(= (str (:slot-id port)) (first %)) rows)]
    (when (and birth port (vector? entry) (= 5 (count entry)) (empty? more)
               (= (:fn-id birth) (:fn-id port))
               (= [(str (:fn-slot-id port)) (:position port)] (subvec entry 2 4))
               (= prior (:constraint birth) [tag (filterv #(not= entry %) rows)])
               (= (class (:created-at birth)) (class (:created-at port)))
               (neg? (compare (:created-at birth) (:created-at port))))
      (merge birth (select-keys port event-keys)
             {:constraint approved :id (migration/derived-id :installed-alias-type (:fn-id birth) (:id port))}))))


(defn- original-path?
  [{:keys [root histories projected target origins]} id]
  (let [event (revisions/historical-event root (get-in histories [:binding id]))
        saved (revisions/historical-event root (projected id))
        row (get-in target [:by-id id])]
    (and event saved (= id (:binding-id event) (origins [[(:fn-id row) []] (:target-path row)]))
         (migration/same-edn? saved (migration/path-binding {} event true))
         (= (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id])
            (mapv saved [:fn-id :scope-path :target-path :expression-kind :ref-fn-id])))))


(defn installed-inputs
  "Complete a newly replayed precedence declaration with its original
   alias type and the unoccupied package-name argument to the lookup."
  [{:keys [root target graph input-events] :as ctx} issues frame-for copied-port]
  (let [marker (Object.)
        [reads] (observed graph aliased [{:pkg-name marker}])
        [{:keys [uses slot-id callbacks]} & others] (marked reads marker)
        writer (get-in graph [:binding-by-fn-slot [aliased slot-id]])
        input (get-in target [:fns aliased :input-type-fn-id])
        [member & more] (filter #(= spec (get-in target [:fields (:slot-id %) :source-slot-id]))
                                (get-in target [:members input]))
        prior (get-in target [:fns input :constraint])
        approved (:constraint (frame-for aliased))
        events (filterv (fn [{:keys [id code]}]
                          (or (and (= :rename-projection-required code) (= aliased id))
                              (and (= :cross-reference-input code) (= (:id writer) id)))) issues)]
    (when (and (= 2 (count events)) (= 2 (count (set (map :code events))))
               (seq uses) (empty? others) (empty? callbacks) member (empty? more)
               (uuid? (:id writer)) (= [slot-id] (get-in target [:by-id (:id writer) :target-path]))
               (= "pkg-name" (get-in target [:fields slot-id :name]))
               (= [resolver] (get-in target [:fns aliased :parent-ids]))
               (= resolver (get-in target [:by-id (first uses) :fn-id]))
               (not-any? writer [:ref-fn-id :value-present :type-override-fn-id :resolver-fn-id :terminal])
               (every? (partial original-path? ctx) (conj uses (:id writer)))
               (alias-reads/precedence? (get-in target [:fns aliased :constraint])))
      (when-let [revision (alias-revision (revisions/historical-event root (input-events input))
                                          (copied-port aliased member) prior approved)]
        {:frame {:owner aliased :input input :constraint approved :input-revision revision}
         :issues events}))))


(defn- replay-selector
  "Keep the original SemVer inputs and select each aliased value by presence."
  [source plan {:keys [graph latest cuts]}]
  (let [target (ordinary/index-target source plan)
        original (when graph (graph latest))
        row-versions (group-by :fn-id (:fn-version source))
        [birth & other] (row-versions selector)
        [alias-birth & alias-other] (row-versions aliased)
        owner (get-in target [:fns aliased])
        states (when (and original (pos-int? (:change-revision birth)))
                 (map graph (subseq cuts >= (:change-revision birth))))]
    (when-let [rows (when (and original birth alias-birth (empty? other) (empty? alias-other)
                               (= (:change-revision birth) (:change-revision alias-birth))
                               (uuid? (:change-id birth)) (= (:change-id birth) (:change-id alias-birth))
                               (= (:branch-id birth) (:branch-id alias-birth) (get-in source [:branch 0 :id]))
                               (nil? (:deleted-at birth)) (nil? (:deleted-at alias-birth)) (nil? (:constraint owner)))
                      (when-let [rows (selector-rows target original)]
                        (when (and (seq states) (every? #(= rows (selector-rows target %)) states))
                          rows)))]
      (when-let [base (append plan target {:input-binding rows} birth)]
        (let [indexed (ordinary/index-target source base)]
          (when-let [{:keys [rows reader-sites receipt] :as readers} (inherited-rows indexed original source)]
            (when (every? #(= readers (inherited-rows indexed % source)) states)
              (when-let [complete (append base indexed rows alias-birth)]
                {:plan (-> complete
                           (update-in [:changes :fn] attach-receipt owner receipt)
                           (update-in [:changes :fn-version] attach-receipt alias-birth receipt))
                 :reader-sites reader-sites}))))))))


(defn- receiver-path
  [path leaf]
  (when (and (<= (count leaf) (count path)) (= leaf (subvec path (- (count path) (count leaf)))))
    (subvec path 0 (- (count path) (count leaf)))))


(defn- reader-rebases
  [source target plan scope field]
  (let [writers (into #{} (map :id) (concat (:binding source) (:binding-list-item source)))
        row-versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
        readers (keep (fn [{:keys [target-path scope-path] :as row}]
                        (when (and (= [field] target-path) (= "projection" (:expression-kind row)))
                          (when-let [scope (receiver-path scope-path scope)]
                            (assoc row :receiver-scope scope)))) (vals (:by-id target)))
        history-keys [:fn-id :target-path :scope-path :expression-kind :value-present :projection-path :projection-scope-path]]
    (when (every? (fn [{:keys [id receiver-scope projection-path] :as r}]
                    (let [[version & later] (row-versions id)
                          producer (when (seq receiver-scope) (stored-site target receiver-scope))]
                      (and (not (writers id)) (empty? later) version (nil? (:deleted-at version))
                           (= (mapv r history-keys) (mapv version history-keys))
                           (= [] (:projection-scope-path r)) (= 1 (count projection-path))
                           (not-any? some? (map r [:ref-fn-id :resolver-fn-id :type-override-fn-id :terminal :required :public-name]))
                           (if (empty? receiver-scope)
                             (= [field] projection-path)
                             (loop [levels #{producer} visited #{}]
                               (cond
                                 (levels resolver) true
                                 (empty? levels) false
                                 :else (let [parents (into #{} (comp (mapcat #(get-in target [:fns % :parent-ids]))
                                                                     (remove visited)) levels)]
                                         (recur parents (into visited levels)))))))))
                  readers)
      (into {} (map (juxt :id :receiver-scope)) readers))))


(defn- rebase-readers
  [plan rebases]
  (let [discarded (into #{} (keep (fn [[id scope]] (when (empty? scope) id))) rebases)
        apply-rebases (fn [id-key rows]
                        (into [] (comp (remove (comp discarded id-key))
                                       (map #(if-let [scope (rebases (id-key %))] (assoc % :scope-path scope) %))) rows))]
    (-> plan
        (update-in [:additions :input-binding] (partial apply-rebases :id))
        (update-in [:additions :input-binding-version] (partial apply-rebases :input-binding-id))
        (update-in [:mapping :binding-origins]
                   #(into {} (keep (fn [[[[owner scope] path] id]]
                                     (when-not (discarded id)
                                       [[[owner (get rebases id scope)] path] id]))) %)))))


(defn rebase-resolver-readers
  "Move newly proved readers to the checked input of an installed package resolver."
  [source plan]
  (let [target (ordinary/index-target source plan)
        [optional & others] (filter (fn [{:keys [id scope-path target-path ref-fn-id]}]
                                      (and (= 3 (count scope-path)) (= 1 (count target-path))
                                           (= ref-fn-id (ids/fn-id "core.collections" :get))
                                           (= id (:id (new-row resolver scope-path target-path {})))))
                                    (get-in target [:bindings resolver]))]
    (when (and optional (empty? others))
      (let [{scope :scope-path [field] :target-path} optional
            optional-rows (aliases/optional-value-rows (partial new-row resolver) scope [field] field)
            moves (reader-rebases source target plan scope field)
            destinations (map (fn [[id receiver]] (assoc (get-in target [:by-id id]) :scope-path receiver)) moves)
            occupied (into #{} (map position) (vals (:by-id target)))]
        (when (and (seq moves) (every? seq (vals moves))
                   (every? (fn [row] (= row (select-keys (get-in target [:by-id (:id row)]) (keys row)))) optional-rows)
                   (= (count moves) (count (set (map position destinations))))
                   (not-any? (comp occupied position) destinations))
          (rebase-readers plan moves))))))


(defn- remove-shadowed-reader-defaults
  "Keep the alias selector's presence semantics at all of a call's readers."
  [source plan reader-sites]
  (let [target (ordinary/index-target source plan)
        input-alias (ids/slot-id aliased :pkg-version)
        archived (into #{} (map :id) (concat (:binding source) (:binding-list-item source)))
        row-versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
        version-keys [:fn-id :scope-path :target-path :expression-kind :value-present :projection-path :projection-scope-path]
        calls (into #{} (comp (filter #(= aliased (:ref-fn-id %))) (map :id)) (vals (:by-id target)))
        candidates
        (keep (fn [{:keys [id fn-id scope-path target-path] :as row}]
                (when (and (not (archived id)) (input-rows/default-source? row)
                           (= [input-alias] (:projection-path row)) (= [] (:projection-scope-path row))
                           (false? (:value-present row))
                           (not-any? some? (map row [:value :ref-fn-id :resolver-fn-id :type-override-fn-id :required :terminal :public-name])))
                  (let [[cut & more] (keep-indexed (fn [i edge] (when (calls edge) (inc i))) scope-path)
                        [version & later] (row-versions id)]
                    (when (and cut (empty? more) version (empty? later) (nil? (:deleted-at version))
                               (= (mapv row version-keys) (mapv version version-keys)))
                      (let [local-site [(subvec scope-path cut) target-path]]
                        (when (reader-sites local-site)
                          {:id id :call [fn-id (subvec scope-path 0 cut)] :site local-site}))))))
              (get-in plan [:additions :input-binding]))
        removals (into {} (mapcat (fn [[_ rows]]
                                    (when (= (zipmap reader-sites (repeat 1)) (frequencies (map :site rows)))
                                      (for [item rows] [(:id item) []]))))
                       (group-by :call candidates))]
    (rebase-readers plan removals)))


(defn- replay-package-name
  [source plan {:keys [graph latest cuts]}]
  (let [original (when graph (graph latest))
        target (ordinary/index-target source plan)
        input (get-in target [:fns resolver :input-type-fn-id])
        [birth & revisions] (filter #(= resolver (:fn-id %)) (:fn-version source))
        name-marker (Object.)
        observe #(observed % resolver [{:pkg-name name-marker}])
        [reads :as observations] (when original (observe original))
        [reader & others] (marked reads name-marker)
        [scope [field]] (site reader)
        slot (get-in target [:fields field])
        receipt (when slot (field-history/token (with-meta slot {::field-history/logical-type :any})))
        lookup (ids/fn-id "core.collections" :assoc)
        member-id (ids/fn-slot-id input field)]
    (if (and birth (empty? revisions) (pos-int? (:change-revision birth)) (nil? (:deleted-at birth))
             (= (:branch-id birth) (get-in source [:branch 0 :id])) (uuid? input)
             reader (empty? others) (empty? (:callbacks reader)) (= 3 (count scope))
             (every? #(= observations (observe (graph %))) (subseq cuts >= (:change-revision birth)))
             (= (:fn-id reader) (stored-site target scope))
             (= [lookup] (get-in target [:fns (:fn-id reader) :parent-ids]))
             (= (ids/slot-id lookup :value) (:source-slot-id slot))
             (= field (field-history/revision-id slot))
             (= :any (:after (field-history/revision slot)))
             (not-any? #(= field (:slot-id %)) (get-in target [:members input])))
      (if-let [rebases (reader-rebases source target plan scope field)]
        (let [member {:id member-id :fn-id input :slot-id field
                      :position (inc (reduce max -1 (keep :position (get-in target [:members input]))))}
              rows {:fn-slot [member]
                    :input-binding (aliases/optional-value-rows (partial new-row resolver) scope [field] field)}
              rebased (rebase-readers plan rebases)]
          (if-let [candidate (append rebased (ordinary/index-target source rebased) rows birth)]
            (let [fixed (into #{}
                              (keep (fn [{:keys [id slot-id fn-id]}]
                                      (when (and (= field slot-id)
                                                 (some #{resolver} (lookups/inheritance-chain* fn-id original)))
                                        id))) (:binding source))]
              (-> candidate
                  (offline-types/attach-aliases {field {:type receipt :physical (:type-fn-id slot) :declared-input? true}}
                                                {:fields-only? true :field-member? #(= member-id (:id %))})
                  (update :exceptions #(filterv (fn [{:keys [code id]}]
                                                  (not (and (= :cross-reference-input code) (fixed id)))) %))))
            plan))
        plan)
      plan)))


(defn replay
  "Recover the complete archived SemVer and package-name transports."
  [source plan history field-domains]
  (let [policies (offline-types/staged-field-aliases field-domains source :registry-semver)]
    (if (= 8 (count policies))
      (let [typed (offline-types/attach-aliases plan policies)]
        (if-let [{selected :plan :keys [reader-sites]} (replay-selector source typed history)]
          (let [resolved (replay-package-name source selected history)]
            (if (identical? selected resolved) plan (remove-shadowed-reader-defaults source resolved reader-sites)))
          plan))
      plan)))
