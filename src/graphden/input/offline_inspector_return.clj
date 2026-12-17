(ns graphden.input.offline-inspector-return
  "Replace the archived inspector's metadata lookup with the checked return read."
  (:refer-clojure :exclude [selector])
  (:require
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.packages.records.field-history :as field-history]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]
    [graphden.util.ns-path :as ns-path]))


(def ^:private owner (ids/fn-id "app.editor" :_insp-return))
(def ^:private selector (ids/fn-id "app.editor" :_insp-fn-id))
(def ^:private entry (ids/fn-id "app.editor" :_insp-entry))
(def ^:private read-entry (ids/fn-id "web.crud" :rich-type-of-id))
(def ^:private legacy-get (ids/fn-id "core.collections" :get))
(def ^:private reader (ids/fn-id "web.crud" :_inspector-return-type))
(def ^:private new-field (ids/slot-id reader :fn-id))
(def ^:private nullable-uuid (ids/fn-id "core.refinements" :nullable-uuid))
(def ^:private any-id (ids/primitive-fn-id :any))
(def ^:private input-id (partial migration/derived-id :input-type))
(def ^:private fields (mapv #(ids/slot-id legacy-get %) [:coll :key :default]))
(def ^:private binding-ids (mapv #(ids/binding-id owner %) fields))
(def ^:private entry-link (ids/binding-id entry (ids/slot-id read-entry :fn-id)))
(def ^:private stamp-fields [:branch-id :change-id :change-revision :created-at :author-id :author-label])


(defn- only
  [[row & duplicates]]
  (when (empty? duplicates) row))


(defn- row-for
  [rows k id]
  (only (filter #(= id (k %)) rows)))


(defn- compact
  [row]
  (into {} (remove (comp nil? val)) row))


(defn- evidence
  [source]
  (let [branch (only (:branch source))
        function #(row-for (:fn source) :id %)
        event #(row-for (:fn-version source) :fn-id %)
        root (function owner)
        born (event owner)
        metadata (function entry)
        query (function selector)
        writers (filterv #(= owner (:fn-id %)) (:binding source))
        rows (into {} (map (juxt :id compact)) writers)
        stamps {:branch (:id branch) :functions {owner [born] entry [(event entry)]}
                :writers (group-by :binding-id (filter #(or (= owner (:fn-id %)) (= entry-link (:binding-id %)))
                                                       (:binding-version source)))}
        selected (row-for (:binding source) :id entry-link)
        paths (ns-path/path-map (:ns source))
        namespace-id (:namespace-id (function read-entry))]
    (when (and (uuid? (:id branch)) (= "main" (:name branch)) (nil? (:org-id branch))
               (nil? (:base-branch-id branch)) (empty? (:branch-merge source))
               (= "_insp-return" (:name root) (:name born)) (= [legacy-get] (:parent-ids root))
               (= "app.editor" (paths (:namespace-id root)))
               (= "web.crud" (paths namespace-id))
               (nil? (:org-id root)) (not (:branch-local? root))
               (nil? (:input-type-fn-id root)) (nil? (:input-type-fn-id born))
               (not (contains? born :parent-ids))
               (= [read-entry] (:parent-ids metadata)) (= "_insp-entry" (:name metadata))
               (= "_insp-fn-id" (:name query)) (= (:namespace-id root) (:namespace-id metadata) (:namespace-id query))
               (every? #(= (select-keys born (take 3 stamp-fields))
                           (select-keys (event %) (take 3 stamp-fields))) [entry selector])
               (= [entry selector nullable-uuid false]
                  ((juxt :fn-id :ref-fn-id :type-override-fn-id :value-present) selected))
               (ordinary/archived-writer-stamp stamps selected)
               (= 3 (count writers))
               (= (mapv (fn [id field fact] (merge {:id id :fn-id owner :slot-id field} fact))
                        binding-ids fields [{:ref-fn-id entry :value-present false}
                                            {:value :return :value-present true} {:value-present true}])
                  (mapv rows binding-ids))
               (every? #(ordinary/archived-writer-stamp stamps %) writers)
               (not-any? #(some #{owner} (:parent-ids %)) (:fn source))
               (nil? (function reader)))
      {:root root :born born :namespace-id namespace-id :rows rows
       :events (into {} (map (fn [row] [(:id row) (ordinary/archived-writer-stamp stamps row)])) writers)})))


(defn- moved-reference
  [row]
  (assoc row :target-path [new-field] :ref-fn-id selector :type-override-fn-id nullable-uuid))


(defn- tombstone
  [row]
  (assoc row :deleted-at (:created-at row)))


(defn- matches-original?
  [row raw]
  (and row (= (:scope-path row) [])
       (= (compact raw) (compact (migration/legacy-binding row)))))


(defn verified-parent
  "Verify the one permitted identity-level parent change for apply and restore."
  [source plan]
  (when-let [receipt (get-in plan [:mapping :inspector-return])]
    (let [{:keys [root born]} (evidence source)
          row (row-for (get-in plan [:changes :fn]) :id owner)
          event (row-for (get-in plan [:changes :fn-version]) :fn-id owner)]
      (when-not (and root (= receipt (:id born))
                     (= row (assoc root :parent-ids [reader] :input-type-fn-id (input-id owner)))
                     (= event (assoc born :input-type-fn-id (input-id owner))))
        (throw (ex-info "Unverified inspector parent change" {:type :input/invalid-artifact})))
      owner)))


(defn- version
  [stamp fk row]
  (assoc (merge (select-keys stamp stamp-fields) row) fk (:id row)
         :id (migration/derived-id :inspector-version fk (:id row) (:id stamp))))


(defn- declarations
  [{:keys [namespace-id born]}]
  (let [native {:id reader :name "_inspector-return-type" :namespace-id namespace-id :parent-ids []
                :input-type-fn-id (input-id reader) :return-type-fn-id any-id}
        child (migration/input-type-record native)
        field {:id new-field :name "fn-id" :type-fn-id nullable-uuid :required true}
        member {:id (ids/fn-slot-id (:id child) new-field) :fn-id (:id child) :slot-id new-field :position 0}]
    {:fn [native child] :slot [field] :fn-slot [member]
     :fn-version (mapv #(version born :fn-id (dissoc % :namespace-id :parent-ids :org-id)) [native child])
     :fn-slot-version [(version born :fn-slot-id member)]}))


(defn- signature?
  [trusted]
  (let [{:keys [signature impl]} (trusted reader)]
    (and (fn? impl) (:taint-propagate? signature)
         (= [reader :_inspector-return-type "web.crud" {:fn-id [:union :null :uuid]} :any #{:db}]
            (mapv signature [:fn-id :name :namespace :args :return :effects]))
         (= {:fn-id {:field-id new-field :type-id nullable-uuid :required true}}
            (get-in signature [:physical-abi :arguments]))
         (= any-id (get-in signature [:physical-abi :return-type-id])))))


(defn- address
  [slot]
  [[owner []] [slot]])


(defn- install
  [source plan {:keys [root born rows events] :as proof}]
  (let [old-input (input-id owner)
        old-bindings (get-in plan [:additions :input-binding])
        old-versions (get-in plan [:additions :input-binding-version])
        members (filterv #(= old-input (:fn-id %)) (get-in plan [:additions :fn-slot]))
        by-slot (into {} (map (juxt :slot-id identity)) members)
        ordered (mapv by-slot fields)
        member-ids (mapv :id ordered)
        input-row (row-for (get-in plan [:additions :fn]) :id old-input)
        input-version (row-for (get-in plan [:additions :fn-version]) :fn-id old-input)
        origins (get-in plan [:mapping :binding-origins])
        version-data #(apply dissoc % :id :input-binding-id :deleted-at stamp-fields)
        added (declarations proof)
        row-id (first binding-ids)
        surviving (first member-ids)
        retired-members (set (rest member-ids))
        retired-bindings (set (rest binding-ids))
        old-field (first fields)
        old-receipt [receipt/tag [[(str old-field) (str any-id) (str surviving) 0 [field-history/tag (str old-field)]]]]
        moved-scopes (into (set binding-ids) (keep #(when (= owner (:ref-fn-id %)) (:id %))) old-bindings)]
    (when (and (= 3 (count members)) (= fields (mapv :slot-id ordered)) (= [0 1 2] (mapv :position ordered))
               (every? (fn [member]
                         (let [event (row-for (get-in plan [:additions :fn-slot-version]) :fn-slot-id (:id member))]
                           (and (= (compact member) (compact (assoc (apply dissoc event :id :fn-slot-id :deleted-at stamp-fields) :id (:id member))))
                                (nil? (:deleted-at event)) (= (:branch-id born) (:branch-id event))
                                (<= (:change-revision event) (:change-revision born))))) members)
               (contains? #{nil old-receipt} (:constraint input-row))
               (= (:constraint input-row) (:constraint input-version)) (uuid? (:id input-version))
               (= (:branch-id born) (:branch-id input-version))
               (= (assoc root :input-type-fn-id old-input) (row-for (get-in plan [:changes :fn]) :id owner))
               (= binding-ids (mapv #(origins (address %)) fields))
               (= 3 (count (filter #(= owner (:fn-id %)) old-bindings)))
               (every? (fn [id]
                         (let [row (row-for old-bindings :id id)
                               event (row-for old-versions :input-binding-id id)]
                           (and (matches-original? row (rows id)) (= (:id (events id)) (:id event))
                                (= (select-keys (events id) stamp-fields) (select-keys event stamp-fields))
                                (nil? (:deleted-at event))
                                (= (compact (dissoc row :id :org-id)) (compact (version-data event)))))) binding-ids)
               (not-any? #(or (some moved-scopes (:scope-path %))
                              (some moved-scopes (:projection-scope-path %))) old-bindings)
               (every? (fn [[kind entries]]
                         (let [new-ids (set (map :id entries))]
                           (not-any? (comp new-ids :id) (concat (source kind) (get-in plan [:additions kind]))))) added))
      (-> plan
          (update-in [:changes :fn] #(mapv (fn [row] (cond-> row (= owner (:id row)) (assoc :parent-ids [reader]))) %))
          (update-in [:additions :fn] #(mapv (fn [row] (cond-> row (= old-input (:id row)) (assoc :constraint nil))) %))
          (update-in [:additions :fn-version] #(mapv (fn [row] (cond-> row (= old-input (:fn-id row)) (assoc :constraint nil))) %))
          (update-in [:additions :fn-slot] #(mapv (fn [row] (cond-> row (= surviving (:id row)) (assoc :slot-id new-field))) %))
          (update-in [:additions :fn-slot-version]
                     #(mapv (fn [row]
                              (cond-> row
                                (= surviving (:fn-slot-id row)) (assoc :slot-id new-field)
                                (retired-members (:fn-slot-id row)) tombstone)) %))
          (update-in [:additions :input-binding] #(mapv (fn [row] (cond-> row (= row-id (:id row)) moved-reference)) %))
          (update-in [:additions :input-binding-version]
                     #(mapv (fn [row]
                              (cond-> row
                                (= row-id (:input-binding-id row)) moved-reference
                                (retired-bindings (:input-binding-id row)) tombstone)) %))
          (update :additions #(merge-with into % added))
          (assoc-in [:mapping :binding-origins] (assoc (apply dissoc origins (map address fields)) (address new-field) row-id))
          (assoc-in [:mapping :input-types (input-id reader)] reader)
          (assoc-in [:mapping :inspector-return] (:id born))))))


(defn- request-contract
  [analysis path]
  (let [routes (get-in analysis [:public-input :routes])
        leaf (get routes path)]
    (when (and (= #{path} (into #{} (keep (fn [[path local-entry]] (when (= :input-field (:kind local-entry)) path))) routes))
               (:whole-bindable? leaf))
      (select-keys leaf [:type :required]))))


(defn- checked-use?
  [before after trusted]
  (let [prior (ordinary/index-target before {})
        index (ordinary/index-target after {})
        input (input-id owner)
        bindings (get-in index [:bindings owner])
        members (get-in index [:members input])
        old (compile/compile-stored (view/collect-frozen owner prior) owner trusted)
        {:keys [analysis]} (compile/compile-stored (view/collect-frozen owner index) owner trusted)
        request (request-contract analysis [:fn-id :request])
        selected-at? (fn [graph path]
                       (some #(= [:value selector [owner path]] ((juxt :mode :target-fn-id :to) %))
                             (:dependencies graph)))
        direct [(first binding-ids)]]
    (and (= [[new-field] selector] ((juxt :target-path :ref-fn-id) (only bindings)))
         (= [new-field] (mapv :slot-id members))
         (selected-at? (:analysis old) (conj direct entry-link)) (selected-at? analysis direct)
         request (migration/same-edn? request (request-contract (:analysis old) [:coll :fn-id :request]))
         (= :any (get-in analysis [:scopes [] :signature :return])))))


(defn replay
  "Preserve the archived return owner, binding and version IDs at every cut."
  [source plan {:keys [cuts births]} trusted]
  (or (when (signature? trusted)
        (when-let [{:keys [born] :as proof} (evidence source)]
          (let [start (:change-revision born)]
            (when (and (= start (births owner) (births selector)) (contains? cuts start))
              (when-let [candidate (install source plan proof)]
                (try
                  (let [before (revisions/structured-target-at source plan)
                        after (revisions/structured-target-at source candidate)]
                    (when (and (verified-parent source candidate)
                               (every? #(checked-use? (before %) (after %) trusted) (subseq cuts >= start)))
                      candidate))
                  (catch clojure.lang.ExceptionInfo error
                    (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                      (throw error)))))))))
      plan))
