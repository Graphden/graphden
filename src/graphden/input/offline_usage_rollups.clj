(ns graphden.input.offline-usage-rollups
  "Restore the archived usage row input and its conditional collection reads."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-export-list-inputs :as list-inputs]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-usage-optionality :as optionality]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private execution (partial ids/fn-id "app.execution"))
(def ^:private owner (execution :_usage-pct-rows))
(def ^:private original-port (ids/slot-id (execution :_anon-d51777c52ba94d00) :rows))
(def ^:private rows-port (ids/slot-id owner :rows))
(def ^:private present-port (ids/slot-id owner :present-rows))
(def ^:private assertion (ids/fn-id "core.logic" :assert-some))
(def ^:private daily (execution :usage-org-daily))


(def ^:private producers
  {daily (execution :_usage-org-daily-raw)
   (execution :usage-org-fn-stats) (execution :_usage-org-fn-stats-raw)
   (execution :usage-all-org-stats) (execution :_usage-all-org-stats-raw)})


(def ^:private stats-route (ids/fn-id "app.routes" :partial-stats))
(def ^:private csv-route (ids/fn-id "app.routes" :api-usage-csv))
(def ^:private failure-route (ids/fn-id "app.routes" :api-failures))
(def ^:private failure-counts (execution :unresolved-failure-counts))
(def ^:private failure-selector (execution :_failure-counts-sorted))
(def ^:private failure-callback (execution :_failure-cohort-row))
(def ^:private failure-native (execution :_unresolved-failure-rows))
(def ^:private failure-inputs {failure-selector [:rows 1] failure-callback [:cohort 4]})


(def ^:private failure-reader-counts
  {failure-selector {(ids/fn-id "core.hof" :group-by) 1}
   failure-callback {(ids/fn-id "core.collections" :first) 3 (ids/fn-id "core.collections" :count) 1}})


(def ^:private list-type [:list [:graphden.input/nominal (str (ids/fn-id "core.refinements" :keyword-map))]])
(def ^:private qualified-list-id (migration/derived-id :archived-usage-present-rows-domain owner))
(def ^:private nullable-list-id (migration/derived-id :archived-usage-rows-domain owner))
(def ^:private stamps [:branch-id :change-id :change-revision :created-at :author-id :author-label])


(defn- prove!
  [condition]
  (when-not condition
    (throw (ex-info "Unproved archived rollup input" {:type ::unproved}))))


(defn- only
  [rows]
  (prove! (= 1 (count rows)))
  (first rows))


(defn- selected-readers
  [graph owner-id name]
  (let [marker (Object.)
        entries (surface/surface-entries owner-id graph)
        trace (fn [args]
                (routes/forwarding-origin-index graph owner-id (surface/translate-arguments entries args)))
        [supplied absent explicit-nil :as observations] (mapv trace [{name marker} {} {name nil}])
        sites (fn [run token]
                (into #{}
                      (keep (fn [{:keys [reader origin]}]
                              (when (and (= :supplied (:kind origin)) (identical? token (:value origin)))
                                [reader (:input-key origin)])))
                      (:reads run)))
        chosen (sites supplied marker)
        omitted (into #{} (keep #(when (= :absent (get-in % [:origin :kind])) (:reader %))) (:reads absent))]
    (prove! (and (seq chosen) (every? :complete? observations) (= chosen (sites explicit-nil nil))
                 (every? (comp omitted first) chosen)))
    (mapv first chosen)))


(defn- archived-sites
  [graph owner-id name uses-index]
  (into #{} (map (fn [{:keys [uses slot-id]}] (scoped/replay-address uses-index [uses [slot-id]])))
        (selected-readers graph owner-id name)))


(defn- public-rows
  [index fn-id trusted]
  (let [analysis (:analysis (compile/analyze-stored (view/collect-frozen fn-id index) fn-id trusted))]
    (into #{} (keep (fn [{:keys [kind name address]}]
                      (when (and (= :input-field kind) (= :rows name) (seq (second (first address))))
                        [(second (first address)) (second address)])))
          (vals (get-in analysis [:public-input :routes])))))


(defn- projection
  [fn-id source [scope path]]
  {:id (migration/derived-id :archived-usage-rows fn-id scope path)
   :fn-id fn-id :scope-path scope :target-path path :expression-kind "projection"
   :value-present false :projection-scope-path [] :projection-path [source]})


(defn- version
  [parent stamp row]
  (merge (select-keys stamp stamps) row
         {parent (:id row) :id (migration/derived-id :archived-usage-version parent (:id row) (:id stamp))}))


(defn- scoped-name
  [index graph with-original uses owner-id name]
  (let [input (get-in index [:fns owner-id :input-type-fn-id])
        local (only (filter #(= (clojure.core/name name) (get-in index [:fields (:slot-id %) :name]))
                            (get-in index [:members input])))
        sites (with-original #(archived-sites graph owner-id name uses))
        [scope field :as site] (only sites)
        value (get-in index [:by-id (peek scope)])
        native (producers owner-id)]
    (prove! (and (= 1 (count scope) (count field)) (= native (:ref-fn-id value))
                 (= name (keyword (get-in index [:fields (first field) :name])))
                 (= (ids/primitive-fn-id :int) (get-in index [:fields (:slot-id local) :type-fn-id])
                    (get-in index [:fields (first field) :type-fn-id]))))
    (projection owner-id (:slot-id local) site)))


(defn- archive-writer
  [source index fn-id]
  (let [id (ids/binding-id fn-id original-port)
        installed (get-in index [:by-id id])
        [row] (filter #(= id (:id %)) (:binding source))
        [stamp & extra] (filter #(= id (:binding-id %)) (:binding-version source))]
    (prove! (and installed row stamp (empty? extra)
                 (nil? (:deleted-at stamp)) (nil? (:org-id row))
                 (= [fn-id [] [original-port]] (mapv installed [:fn-id :scope-path :target-path]))
                 (= [fn-id original-port] (mapv stamp [:fn-id :slot-id]) (mapv row [:fn-id :slot-id]))
                 (every? #(migration/same-edn? (mapv row [:value-present :value :ref-fn-id])
                                               (mapv % [:value-present :value :ref-fn-id]))
                         [stamp installed])))
    id))


(defn- retarget-readers
  [plan originals redundant members returns]
  (let [binding (fn [id-key rows]
                  (into [] (comp (remove (comp redundant id-key))
                                 (map #(cond-> % (originals (id-key %)) (assoc :target-path [rows-port])))) rows))
        member (fn [id-key rows]
                 (mapv #(cond-> % (members (id-key %))
                                (assoc :slot-id rows-port :input-default {:value nil})) rows))
        returned (fn [id-key rows]
                   (mapv #(cond-> % (returns (id-key %)) (assoc :return-type-fn-id nullable-list-id)) rows))
        origins (get-in plan [:mapping :binding-origins])]
    (-> plan
        (update-in [:additions :input-binding] (partial binding :id))
        (update-in [:additions :input-binding-version] (partial binding :input-binding-id))
        (update-in [:additions :fn-slot] (partial member :id))
        (update-in [:additions :fn-slot-version] (partial member :fn-slot-id))
        (update-in [:changes :fn] (partial returned :id))
        (update-in [:changes :fn-version] (partial returned :fn-id))
        (assoc-in [:mapping :binding-origins]
                  (into {} (keep (fn [[[scope path] id]]
                                   (when-not (redundant id)
                                     [[scope (if (originals id) [rows-port] path)] id]))) origins)))))


(defn- verify-retargeted!
  [before after ids field]
  (let [storage (assoc after :bindings (:by-id after))]
    (doseq [id ids
            :let [old (get-in before [:by-id id])
                  row (get-in after [:by-id id])]]
      (prove! (and old (= row (assoc old :scope-path [] :target-path [field]))))
      (inputs/validate-row! storage row))))


(defn- close-writers
  "Close only the cross-reference diagnostics of the checked original rows."
  [plan ids]
  (update plan :exceptions
          #(filterv (fn [{:keys [code id]}] (not (and (= code :cross-reference-input) (contains? ids id)))) %)))


(defn- row-input
  [index declared legacy predicate selected-sites]
  (let [selected-id (ids/binding-id owner present-port)
        aliases [(assoc legacy :id rows-port :type-fn-id nullable-list-id :required false)
                 {:id present-port :name "present-rows" :type-fn-id qualified-list-id :required true}]
        types [{:id nullable-list-id :parent-ids [] :constraint [:union :null list-type]}
               {:id qualified-list-id :parent-ids [] :constraint list-type}]
        position (inc (reduce max -1 (keep :position (get-in index [:members declared]))))
        new-members (mapv (fn [slot offset]
                            (cond-> {:id (ids/fn-slot-id declared (:id slot)) :fn-id declared
                                     :slot-id (:id slot) :position (+ position offset)}
                              (= rows-port (:id slot)) (assoc :input-default {:value nil})))
                          aliases (range))
        rows (into [(projection owner rows-port predicate)
                    {:id selected-id :fn-id owner :scope-path [] :target-path [present-port] :expression-kind "ref"
                     :ref-fn-id assertion :value-present false}
                    (projection owner rows-port [[selected-id] [(ids/slot-id assertion :value)]])]
                   (map (partial projection owner present-port)) (sort selected-sites))]
    {:aliases aliases :types types :new-members new-members :rows rows}))


(defn- usage-plan
  [source plan {:keys [graph latest cuts births]} with-original trusted]
  (let [original (graph latest)
        resolve-target (fn [plan cut] (ordinary/index-target ((revisions/structured-target-at source plan) cut) {}))
        index (resolve-target plan latest)
        branch (:id (only (:branch source)))
        fns (:fns index)
        declared (get-in fns [owner :input-type-fn-id])
        legacy (get-in index [:fields original-port])
        heir? (fn [row] (some #{owner} (:parent-ids row)))
        ;; Include archive test runners which also inherit the same selector.
        heirs (into #{} (map :id) (filter heir? (:fn source)))
        birth (births owner)
        stamp (fn [id]
                (let [s (only (filter #(= id (:fn-id %)) (:fn-version source)))]
                  (prove! (= [branch birth nil] (mapv s [:branch-id :change-revision :deleted-at])))
                  s))
        app-owner (stamp owner)
        lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
        uses (scoped/list-uses source (:by-id index) lists branch)
        sites (with-original #(archived-sites original owner :rows uses))
        predicate (only (filter #(= [original-port] (second %)) sites))
        conditional (ids/fn-id "core.logic" :if)
        test-edge (get-in index [:by-id (only (first predicate))])
        selected-sites (disj sites predicate)
        else-edge (get-in index [:by-id (only (distinct (map (comp first first) selected-sites)))])
        expected-owners (set (keys producers))
        sequence-id (ids/primitive-fn-id :sequence)
        return-origins (into {} (map (fn [id]
                                       (let [local-version (stamp id)]
                                         (prove! (= sequence-id (:return-type-fn-id local-version)
                                                    (get-in fns [id :return-type-fn-id])))
                                         [id {:source-type-fn-id sequence-id :target-type-fn-id nullable-list-id
                                              :source-versions {(:id local-version) sequence-id}}])))
                             expected-owners)
        originals (into #{} (map (partial archive-writer source index)) heirs)
        original-ids (into #{} (map :id) (concat (:binding source) (:binding-list-item source) (:input-binding source)))
        redundant (into #{} (keep (fn [r]
                                    (when (and (heirs (:fn-id r))
                                               (sites [(:scope-path r) (:target-path r)]))
                                      (prove! (and (not (original-ids (:id r)))
                                                   (= ["projection" false [] [original-port]]
                                                      (mapv r [:expression-kind :value-present :projection-scope-path :projection-path]))
                                                   (not-any? r [:value :type-override-fn-id :resolver-fn-id :ref-fn-id
                                                                :terminal :public-name :org-id :required])))
                                      (:id r))))
                        (get-in plan [:additions :input-binding]))
        members (into #{} (keep (fn [m]
                                  (when (and (= original-port (:slot-id m))
                                             (some #(= (:fn-id m) (get-in fns [% :input-type-fn-id])) heirs))
                                    (:id m)))) (get-in plan [:additions :fn-slot]))
        {:keys [aliases types new-members rows]} (row-input index declared legacy predicate selected-sites)
        pass-days (mapv #(scoped-name index original with-original uses % :days) (sort expected-owners))
        rows (into rows pass-days)]
    (prove! (and (pos-int? birth) (contains? cuts latest)
                 (= declared (migration/derived-id :input-type owner))
                 (= ["rows" (ids/primitive-fn-id :any)] (mapv legacy [:name :type-fn-id]))
                 (= 6 (count sites) (count heirs)) (= 3 (count members))
                 (= (* (count sites) (count members)) (count redundant))
                 (= sites (public-rows index owner trusted))
                 (= [conditional] (get-in fns [owner :parent-ids]))
                 (= [owner [] [(ids/slot-id conditional :test)] "ref"]
                    (mapv test-edge [:fn-id :scope-path :target-path :expression-kind]))
                 (= [(ids/fn-id "core.logic" :nil?)] (get-in fns [(:ref-fn-id test-edge) :parent-ids]))
                 (= [owner [] [(ids/slot-id conditional :else)] "ref"]
                    (mapv else-edge [:fn-id :scope-path :target-path :expression-kind]))
                 (every? heirs expected-owners)
                 (not-any? (get-in plan [:mapping :return-type-origins] {}) expected-owners)
                 (not-any? (:fns index) (map :id types)) (not-any? (:fields index) (map :id aliases))
                 (not-any? (:by-id index) (map :id rows))))
    (let [candidate (-> (retarget-readers plan originals redundant members expected-owners)
                        (update-in [:mapping :return-type-origins] merge return-origins)
                        (update :additions #(merge-with into % {:fn types :slot aliases :fn-slot new-members :input-binding rows
                                                                :fn-version (mapv (fn [type] (version :fn-id app-owner (dissoc type :parent-ids))) types)
                                                                :fn-slot-version (mapv (partial version :fn-slot-id app-owner) new-members)
                                                                :input-binding-version (mapv (fn [row] (ordinary/projection-version (stamp (:fn-id row)) row)) rows)}))
                        (update-in [:mapping :binding-origins] into
                                   (map (fn [{:keys [fn-id scope-path target-path id]}] [[[fn-id scope-path] target-path] id])) rows))]
      (doseq [cut (subseq cuts >= birth)]
        (let [historical (graph cut)
              before (resolve-target plan cut)
              after (resolve-target candidate cut)
              use-sites (scoped/list-uses source (:by-id before) lists branch)]
          (verify-retargeted! before after originals rows-port)
          (prove! (= sites (with-original #(archived-sites historical owner :rows use-sites))))
          (prove! (= pass-days (mapv #(scoped-name before historical with-original use-sites % :days) (sort expected-owners))))
          (doseq [row rows] (inputs/validate-row! (assoc after :bindings (:by-id after)) row))
          (doseq [id (conj heirs owner stats-route csv-route)]
            (let [analysis (:analysis (compile/compile-stored (view/collect-frozen id after) id trusted))
                  observed (mapv :name (get-in analysis [:public-input :root :fields]))
                  names (with-original #(:names (surface/surface-names id historical)))]
              (prove! (and (= :checked (:status analysis)) (= names observed)))))))
      (close-writers candidate originals))))


(defn- failure-input
  [index graph with-original uses revision-stamps [fn-id [name site-count]]]
  (let [sites (with-original #(archived-sites graph fn-id name uses))
        [id normalized] (mapv (partial ids/slot-id fn-id) [name (keyword (str "present-" (clojure.core/name name)))])
        input (get-in index [:fns fn-id :input-type-fn-id])
        members (get-in index [:members input])
        position (inc (reduce max -1 (keep :position members)))
        native-readers (mapv (fn [[scope path]]
                               (let [target (get-in index [:by-id (peek scope) :ref-fn-id])
                                     native (only (get-in index [:fns target :parent-ids]))
                                     physical (only path)]
                                 (prove! (= (ids/slot-id native :coll) (get-in index [:fields physical :source-slot-id])))
                                 native)) sites)
        stamp (revision-stamps fn-id)
        fields [{:id id :name (clojure.core/name name) :type-fn-id nullable-list-id :required false}
                {:id normalized :name (str "present-" (clojure.core/name name)) :type-fn-id qualified-list-id :required true}]
        memberships (mapv (fn [slot offset]
                            (cond-> {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot :position (+ position offset)}
                              (= slot id) (assoc :input-default {:value nil}))) [id normalized] (range))
        rows (into (list-inputs/normalization fn-id normalized id [])
                   (map (partial projection fn-id normalized)) (sort sites))]
    (prove! (and (= site-count (count sites)) (= input (migration/derived-id :input-type fn-id))
                 (= (failure-reader-counts fn-id) (frequencies native-readers))
                 (not-any? (:fields index) [id normalized]) (not-any? (:by-id index) (map :id rows))
                 (not-any? #{name} (map #(keyword (get-in index [:fields (:slot-id %) :name])) members))))
    {:sites sites :rows rows
     :additions {:slot fields :fn-slot memberships :input-binding rows
                 :fn-slot-version (mapv (partial version :fn-slot-id stamp) memberships)
                 :input-binding-version (mapv (partial ordinary/projection-version stamp) rows)}}))


(defn- failure-writers
  [source plan index heirs field original-site]
  (let [writers (filterv #(= field (:slot-id %)) (:binding source))
        version-by-binding (group-by :binding-id (:binding-version source))
        installed (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
        content [:value-present :value :ref-fn-id]]
    (prove! (and (= 2 (count writers)) (= heirs (into #{} (map :fn-id) writers))
                 (= #{nil failure-native} (set (map :ref-fn-id writers)))))
    (doseq [{:keys [id fn-id value-present value ref-fn-id] :as row} writers]
      (let [versions (version-by-binding id)
            migrated (into {} (map (juxt :id identity)) (installed id))
            stored (get-in index [:by-id id])
            kind (if ref-fn-id "ref" "value")
            scope (if ref-fn-id [] (first original-site))]
        (prove! (and (seq versions) (= (set (keys migrated)) (into #{} (map :id) versions))
                     (nil? (:org-id row)) (= (nil? ref-fn-id) value-present)
                     (= [fn-id scope [field] kind] (mapv stored [:fn-id :scope-path :target-path :expression-kind]))
                     (migration/same-edn? [value-present value ref-fn-id] (mapv stored content))
                     (not-any? row [:resolver-fn-id :required :terminal :type-override-fn-id :list-append :list-closed])))
        (doseq [stamp versions :let [local-version (migrated (:id stamp))]]
          (prove! (and (nil? (:deleted-at stamp)) (= [fn-id field] (mapv stamp [:fn-id :slot-id]))
                       (= [fn-id scope [field] kind] (mapv local-version [:fn-id :scope-path :target-path :expression-kind]))
                       (migration/same-edn? (select-keys stamp stamps) (select-keys local-version stamps))
                       (migration/same-edn? (mapv stamp content) (mapv local-version content)))))))
    writers))


(defn- restore-failure-writers
  [plan locations rows]
  (let [retarget (fn [key entries] (mapv #(merge % (locations (key %))) entries))]
    (-> plan
        (update-in [:additions :input-binding] (partial retarget :id))
        (update-in [:additions :input-binding-version] (partial retarget :input-binding-id))
        (update-in [:mapping :binding-origins]
                   (fn [origins]
                     (let [relocated (into {} (map (fn [[[[fn-id _] _ :as address] id]]
                                                     (let [{:keys [scope-path target-path]} (locations id)]
                                                       [(if scope-path [[fn-id scope-path] target-path] address) id]))) origins)]
                       (into relocated (map (fn [{:keys [fn-id scope-path target-path id]}]
                                              [[[fn-id scope-path] target-path] id])) rows)))))))


(defn- failure-days
  [source index stamp with-original graph uses {:keys [fn-id id]}]
  (let [[scope field :as site] (only (with-original #(archived-sites graph fn-id :days uses)))
        edge (:id (only (filter #(= [failure-counts [] [(ids/slot-id (ids/fn-id "core.logic" :if) :else)] "ref" fn-id]
                                    (mapv % [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
                                (get-in index [:bindings failure-counts]))))
        outer-site [(into [edge] scope) field]
        outer (only (filter #(and (= failure-counts (:fn-id %)) (= outer-site ((juxt :scope-path :target-path) %)))
                            (vals (:by-id index))))
        local (ids/slot-id fn-id :days)
        parent-days (ids/slot-id failure-counts :days)
        native-field (ids/slot-id failure-native :days)
        input (get-in index [:fns fn-id :input-type-fn-id])
        field-row (assoc (get-in index [:fields native-field]) :id local)
        member {:id (ids/fn-slot-id input local) :fn-id input :slot-id local
                :position (inc (reduce max -1 (keep :position (get-in index [:members input]))))}
        row (projection fn-id local site)]
    (prove! (and (= [[id] [native-field]] site) (= failure-native (get-in index [:by-id id :ref-fn-id]))
                 (contains? (with-original #(archived-sites graph failure-counts :days uses)) outer-site)
                 (= ["projection" [] [parent-days] false]
                    (mapv outer [:expression-kind :projection-scope-path :projection-path :value-present]))
                 (not-any? #(= (:id outer) (:id %)) (concat (:binding source) (:binding-list-item source) (:input-binding source)))
                 (= input (migration/derived-id :input-type fn-id)) (nil? (get-in index [:fields local]))
                 (= (ids/primitive-fn-id :int) (:type-fn-id field-row) (get-in index [:fields parent-days :type-fn-id]))))
    {:owner fn-id :site site :outer-site outer-site
     :location [(:id outer) {:scope-path [edge] :target-path [local]}]
     :additions {:slot [field-row] :fn-slot [member] :input-binding [row]
                 :fn-slot-version [(version :fn-slot-id (stamp fn-id) member)]
                 :input-binding-version [(ordinary/projection-version (stamp fn-id) row)]}}))


(defn- failure-plan
  [source plan {:keys [graph latest cuts births]} with-original trusted]
  (let [resolve-target (fn [p cut] (ordinary/index-target ((revisions/structured-target-at source p) cut) {}))
        index (resolve-target plan latest)
        branch (:id (only (:branch source)))
        lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
        scope-uses #(scoped/list-uses source (:by-id %) lists branch)
        uses (scope-uses index)
        birth (births failure-selector)
        stamp (fn [id]
                (let [s (only (filter #(= id (:fn-id %)) (:fn-version source)))]
                  (prove! (= [branch birth nil] (mapv s [:branch-id :change-revision :deleted-at])))
                  s))
        claims (into {} (map (fn [[id :as entry]] [id (failure-input index (graph latest) with-original uses stamp entry)])) failure-inputs)
        selector-site (only (get-in claims [failure-selector :sites]))
        old-field (only (second selector-site))
        heirs (into #{} (comp (filter #(some #{failure-selector} (:parent-ids %))) (map :id)) (:fn source))
        writers (failure-writers source plan index heirs old-field selector-site)
        days (failure-days source index stamp with-original (graph latest) uses (only (filter :ref-fn-id writers)))
        [day-writer day-location] (:location days)
        additions (apply merge-with into (:additions days) (map :additions (vals claims)))
        locations (into {day-writer day-location}
                        (map #(vector (:id %) {:scope-path [] :target-path [(ids/slot-id failure-selector :rows)]})) writers)
        rows (:input-binding additions)]
    (prove! (and (pos-int? birth) (contains? cuts latest)
                 (= "rows" (get-in index [:fields old-field :name]))
                 (every? (:fns index) [nullable-list-id qualified-list-id])))
    (let [candidate (-> (restore-failure-writers plan locations rows)
                        (update :additions #(merge-with into % additions)))]
      (doseq [cut (subseq cuts >= birth)]
        (let [historical (graph cut)
              after (resolve-target candidate cut)
              before (resolve-target plan cut)
              at-cut (scope-uses before)]
          (verify-retargeted! before after (map :id writers) (ids/slot-id failure-selector :rows))
          (doseq [[id [name]] failure-inputs]
            (prove! (= (get-in claims [id :sites]) (with-original #(archived-sites historical id name at-cut)))))
          (prove! (and (= #{(:site days)} (with-original #(archived-sites historical (:owner days) :days at-cut)))
                       (contains? (with-original #(archived-sites historical failure-counts :days at-cut)) (:outer-site days))))
          (doseq [{:keys [fn-id slot-id id]} writers]
            (prove! (= id (get-in historical [:binding-by-fn-slot [fn-id slot-id] :id]))))
          (doseq [row rows] (inputs/validate-row! (assoc after :bindings (:by-id after)) row))
          (doseq [id (conj heirs failure-selector failure-callback failure-counts failure-route)]
            (let [analysis (:analysis (compile/compile-stored (view/collect-frozen id after) id trusted))
                  names (with-original #(:names (surface/surface-names id historical)))]
              (prove! (and (= :checked (:status analysis)) (= names (mapv :name (get-in analysis [:public-input :root :fields])))))))))
      (close-writers candidate (set (map :id writers))))))


(defn- checked-replay
  [replay source plan history with-original trusted]
  (if (:graph history)
    (try
      (replay source plan history with-original trusted)
      (catch clojure.lang.ExceptionInfo error
        (if (or (= ::unproved (:type (ex-data error)))
                (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                           (some-> error ex-data :type namespace)))
          plan
          (throw error))))
    plan))


(defn replay
  "Restore the archived usage and failure inputs and check their mounted reports."
  [source plan history with-original trusted]
  (let [run (fn [local-replay plan] (checked-replay local-replay source plan history with-original trusted))
        usage (if (get-in history [:births owner]) (run usage-plan plan) plan)]
    (if (get-in history [:births failure-selector]) (run failure-plan usage) usage)))


(defn- activate-edits
  "Keep older memberships and callers until all row reads exist."
  [plan before entity foreign stamp]
  (let [originals (into {} (map (juxt :id identity)) (get-in before [:additions entity]))
        rows (get-in plan [:additions entity])
        edits (keep (fn [event]
                      (let [old (originals (:id event))]
                        (when (and old (not (identical? old event)) (not (migration/same-edn? old event)))
                          (prove! (and (revisions/single-root-event (:branch-id stamp) [old])
                                       (neg? (compare (:created-at old) (:created-at stamp)))))
                          (let [id (foreign event)]
                            (version foreign stamp (assoc (apply dissoc event foreign stamps) :id id)))))) rows)
        changed (set (map foreign edits))]
    (prove! (= (count changed) (count edits)
               (count (filter #(changed (foreign %)) rows))))
    (assoc-in plan [:additions entity]
              (into (mapv #(if (changed (foreign %)) (originals (:id %)) %) rows) edits))))


(defn- installed-returns
  [ctx plan stamp]
  (let [sequence-id (ids/primitive-fn-id :sequence)
        same-batch? #(= (mapv stamp (take 3 stamps)) (mapv % (take 3 stamps)))
        origins (into {} (for [id (keys producers)
                               :let [events (get-in ctx [:histories :fn id])
                                     current (only (filter same-batch? events))]]
                           (do
                             (prove! (and (= current (last (sort-by :created-at events)))
                                          (revisions/single-root-event (:root ctx) [current])
                                          (= sequence-id (:return-type-fn-id current)
                                             (get-in ctx [:target :fns id :return-type-fn-id]))
                                          (not (get-in plan [:mapping :return-type-origins id]))))
                             [id {:source-type-fn-id sequence-id :target-type-fn-id nullable-list-id
                                  :source-versions {(:id current) sequence-id}}])))
        update-type #(assoc % :return-type-fn-id nullable-list-id)]
    (-> plan
        (update-in [:mapping :return-type-origins] merge origins)
        (update-in [:changes :fn] #(mapv (fn [f] (if (producers (:id f)) (update-type f) f)) %))
        (update-in [:changes :fn-version]
                   #(mapv (fn [f] (if (get-in origins [(:fn-id f) :source-versions (:id f)]) (update-type f) f)) %)))))


(defn- installed-rollup
  [{:keys [source root graph target list-paths timeline projected original installed] :as ctx} plan trusted]
  (let [{:keys [cuts reader-isolated?] at :graph} @timeline
        heirs (into #{} (keep (fn [[id f]] (when (some #{owner} (:parent-ids f)) id))) (:fns target))
        originals (set (map (partial archive-writer source target) heirs))
        sites (archived-sites graph owner :rows @list-paths)
        predicate (only (filter #(= [original-port] (second %)) sites))
        events (mapv #(revisions/single-root-event root (projected %)) (into originals (mapcat first) sites))
        stamp (last (sort-by (juxt :created-at :id) events))
        return-stamp (first (sort-by (juxt :created-at :id)
                                     (for [id (keys producers)]
                                       (last (sort-by :created-at (get-in ctx [:histories :fn id]))))))
        input (get-in target [:fns owner :input-type-fn-id])
        legacy (get-in target [:fields original-port])
        {:keys [aliases types new-members rows]} (row-input target input legacy predicate (disj sites predicate))
        arguments (for [id (sort (keys producers)) k (if (= id daily) [:days] [:days :limit])]
                    (scoped-name target graph (fn [read-sites] (read-sites)) @list-paths id k))
        bindings (into rows arguments)
        users (into (conj heirs owner) (keep (fn [[id f]] (when (some producers (:parent-ids f)) id))) (:fns target))]
    (prove! (and (= 6 (count sites) (count heirs) (count originals))
                 (= sites (public-rows target owner trusted))
                 (every? heirs (keys producers)) (:change-revision stamp) (contains? cuts (:created-at stamp))
                 return-stamp (every? some? events)
                 (not (pos? (compare (:created-at return-stamp) (:created-at stamp))))
                 (every? #(= (mapv stamp (take 3 stamps)) (mapv % (take 3 stamps))) events)
                 (every? #(and (reader-isolated? %) (installed %)
                               (migration/same-edn? (installed %) (original %))) users)
                 (not-any? (:fns target) (map :id types)) (not-any? (:fields target) (map :id aliases))
                 (not-any? (:by-id target) (map :id bindings))))
    (doseq [cut (subseq cuts >= (:created-at stamp))]
      (prove! (= sites (archived-sites (at cut) owner :rows @list-paths))))
    (let [added {:fn types :slot aliases :fn-slot new-members :input-binding bindings
                 :fn-version (mapv #(version :fn-id (if (= nullable-list-id (:id %)) return-stamp stamp)
                                             (dissoc % :parent-ids)) types)
                 :fn-slot-version (mapv (partial version :fn-slot-id stamp) new-members)
                 :input-binding-version (mapv (partial ordinary/projection-version stamp) bindings)}
          base (-> (retarget-readers plan originals #{} #{} #{})
                   (update :additions #(merge-with into % added))
                   (update-in [:mapping :binding-origins] into
                              (map (fn [{:keys [fn-id scope-path target-path id]}] [[[fn-id scope-path] target-path] id])) bindings))
          candidate (-> (optionality/installed-defaults ctx (installed-returns ctx base stamp) stamp)
                        (activate-edits plan :fn-slot-version :fn-slot-id stamp)
                        (activate-edits plan :input-binding-version :input-binding-id stamp))
          after (ordinary/index-target (revisions/structured-root source candidate root) {})]
      (verify-retargeted! target after originals rows-port)
      (doseq [id (conj heirs owner)]
        (let [analysis (:analysis (compile/compile-stored (view/collect-frozen id after) id trusted))]
          (prove! (and (= :checked (:status analysis))
                       (= (:names (surface/surface-names id graph))
                          (mapv :name (get-in analysis [:public-input :root :fields])))))))
      [(update (close-writers candidate originals) :exceptions
               #(filterv (fn [{:keys [id code]}] (not (and (= :rename-projection-required code) (producers id)))) %))
       stamp (disj (apply disj users heirs) owner)])))


(defn installed-usage
  "Activate the installed usage family at its final list operand."
  [ctx plan trusted reports]
  (if (and (:timeline ctx) @(:timeline ctx)
           (every? (set (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan)))
                   (keys producers)))
    (try
      (let [[candidate stamp owners] (installed-rollup ctx plan trusted)]
        (reports candidate stamp owners))
      (catch clojure.lang.ExceptionInfo error
        (if (or (= ::unproved (:type (ex-data error)))
                (= ::optionality/unproved (:type (ex-data error)))
                (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                           (some-> error ex-data :type namespace)))
          plan
          (throw error))))
    plan))


(defn- writer-transition
  "Retain the original path before activation and all subsequent list
   values. Only the address changes for later edits."
  [root stamp events location]
  (let [ordered (sort-by :created-at events)
        [prior later] (split-with #(neg? (compare (:created-at %) (:created-at stamp))) ordered)
        last-row (last prior)]
    (prove! (and last-row (every? #(revisions/single-root-event root [%]) ordered)
                 (= (count events) (count (set (map :created-at ordered))))
                 (not= (:created-at stamp) (:created-at (first later)))
                 (= 1 (count (set (map :input-binding-id events))))))
    (let [row (-> (apply dissoc last-row :input-binding-id stamps)
                  (assoc :id (:input-binding-id last-row))
                  (merge location))]
      (into (conj (vec prior) (ordinary/projection-version stamp row))
            (map #(merge % location)) later))))


(defn- failure-frame
  [{:keys [graph source target list-paths] :as ctx} plan stamp]
  (let [uses @list-paths
        run (fn [f] (f))
        claims (into {} (map (fn [[id :as entry]]
                               [id (failure-input target graph run uses (constantly stamp) entry)])) failure-inputs)
        site (only (get-in claims [failure-selector :sites]))
        heirs (into #{} (keep (fn [[id f]] (when (some #{failure-selector} (:parent-ids f)) id))) (:fns target))
        writers (failure-writers source plan target heirs (only (second site)) site)
        supplied (archived-sites graph failure-counts :days uses)
        field (ids/slot-id failure-counts :days)
        routes (mapv (partial projection failure-counts field) (sort supplied))
        temporary (update target :by-id into (map (juxt :id identity)) routes)
        days (failure-days source temporary (constantly stamp) run graph uses (only (filter :ref-fn-id writers)))
        [id location] (:location days)
        outer (mapv #(if (= id (:id %)) (merge % location) %) routes)
        additions (apply merge-with into (:additions days) (map :additions (vals claims)))
        members (:fn-slot additions)
        rows (into (:input-binding additions) outer)]
    (prove! (and (= 2 (count supplied))
                 (not-any? (:member-events ctx) (map :id members))
                 (not-any? (:by-id target) (map :id rows))
                 (not-any? (:projected ctx) (map :id rows))
                 (not-any? (:origins ctx) (map (juxt (juxt :fn-id :scope-path) :target-path) rows))))
    {:writers writers :heirs heirs
     :sites (assoc (update-vals claims :sites) failure-counts supplied (:owner days) #{(:site days)})
     :additions (-> additions (assoc :input-binding rows)
                    (update :input-binding-version into (map (partial ordinary/projection-version stamp)) outer))}))


(defn- installed-failure-plan
  [{:keys [root source target projected input-events list-paths timeline installed original] :as ctx} plan trusted]
  (let [stamp (revisions/single-root-event root (input-events qualified-list-id))
        {:keys [cuts reader-isolated?] at :graph} @timeline
        api (execution :_api-failures-data)]
    (prove! (and (:change-revision stamp) (contains? cuts (:created-at stamp))
                 (= list-type (get-in target [:fns qualified-list-id :constraint]))
                 (= [:union :null list-type] (get-in target [:fns nullable-list-id :constraint]))))
    (let [{:keys [sites writers heirs additions]} (failure-frame ctx plan stamp)
          owners (into heirs [failure-counts failure-selector failure-callback api])
          locations (into {} (map #(vector (:id %) {:scope-path [] :target-path [(ids/slot-id failure-selector :rows)]})) writers)
          revised (mapcat (fn [[id loc]] (writer-transition root stamp (projected id) loc)) (sort locations))
          previous (get-in plan [:additions :input-binding-version])
          candidate (-> (restore-failure-writers plan locations (:input-binding additions))
                        (assoc-in [:additions :input-binding-version]
                                  (into (filterv (complement (comp locations :input-binding-id)) previous) revised))
                        (update :additions #(merge-with into % additions)))
          after (ordinary/index-target (revisions/structured-root source candidate root) {})]
      (prove! (and (= [failure-counts] (get-in target [:fns api :parent-ids]))
                   (every? reader-isolated? owners)
                   (every? #(and (installed %) (migration/same-edn? (installed %) (original %)))
                           (into [failure-counts failure-selector failure-callback api]
                                 (keep #(when (:ref-fn-id %) (:fn-id %))) writers))))
      (doseq [cut (subseq cuts >= (:created-at stamp))
              :let [snapshot (at cut)]
              [id expected] sites]
        (prove! (= expected (archived-sites snapshot id (first (failure-inputs id [:days])) @list-paths))))
      (verify-retargeted! target after (keys locations) (ids/slot-id failure-selector :rows))
      (doseq [row (:input-binding additions)]
        (inputs/validate-row! (assoc after :bindings (:by-id after)) row))
      (doseq [id owners]
        (let [analysis (:analysis (compile/compile-stored (view/collect-frozen id after) id trusted))]
          (prove! (and (= :checked (:status analysis))
                       (= (:names (surface/surface-names id (:graph ctx)))
                          (mapv :name (get-in analysis [:public-input :root :fields])))))))
      (update (close-writers candidate (set (keys locations))) :exceptions
              #(filterv (fn [{:keys [id code]}]
                          (not (and (= :rename-projection-required code) (#{failure-counts api} id)))) %)))))


(defn installed-failures
  "Reconstruct failure counts once the shared list types are available."
  [ctx plan trusted]
  (if (and (:timeline ctx) @(:timeline ctx)
           (some #(= [:rename-projection-required failure-counts] ((juxt :code :id) %)) (:exceptions plan)))
    (try
      (installed-failure-plan ctx plan trusted)
      (catch clojure.lang.ExceptionInfo error
        (if (or (= ::unproved (:type (ex-data error)))
                (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                           (some-> error ex-data :type namespace)))
          plan
          (throw error))))
    plan))
