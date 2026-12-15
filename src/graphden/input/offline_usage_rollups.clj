(ns graphden.input.offline-usage-rollups
  "Restore the archived usage row input and its conditional collection reads."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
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
(def ^:private list-type [:list [:graphden.input/nominal (str (ids/fn-id "core.refinements" :keyword-map))]])
(def ^:private qualified-list-id (migration/derived-id :archived-usage-present-rows-domain owner))
(def ^:private nullable-list-id (migration/derived-id :archived-usage-rows-domain owner))
(def ^:private stamps [:branch-id :change-id :change-revision :created-at :author-id :author-label])


(defn- prove!
  [condition]
  (when-not condition
    (throw (ex-info "Unproved archived usage input" {:type ::unproved}))))


(defn- only
  [rows]
  (prove! (= 1 (count rows)))
  (first rows))


(defn- selected-readers
  [graph owner name]
  (let [marker (Object.)
        entries (surface/surface-entries owner graph)
        trace (fn [args]
                (routes/forwarding-origin-index graph owner (surface/translate-arguments entries args)))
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
  [graph owner name uses-index]
  (into #{} (map (fn [{:keys [uses slot-id]}] (scoped/replay-address uses-index [uses [slot-id]])))
        (selected-readers graph owner name)))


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
  [index graph with-original uses owner name]
  (let [input (get-in index [:fns owner :input-type-fn-id])
        local (only (filter #(= (clojure.core/name name) (get-in index [:fields (:slot-id %) :name]))
                            (get-in index [:members input])))
        sites (with-original #(archived-sites graph owner name uses))
        [scope field :as site] (only sites)
        value (get-in index [:by-id (peek scope)])
        native (producers owner)]
    (prove! (and (= 1 (count scope) (count field)) (= native (:ref-fn-id value))
                 (= name (keyword (get-in index [:fields (first field) :name])))
                 (= (ids/primitive-fn-id :int) (get-in index [:fields (:slot-id local) :type-fn-id])
                    (get-in index [:fields (first field) :type-fn-id]))))
    (projection owner (:slot-id local) site)))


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


(defn- usage-plan
  [source plan {:keys [graph latest cuts births]} with-original trusted]
  (let [original (graph latest)
        resolve (fn [plan cut] (ordinary/index-target ((revisions/structured-target-at source plan) cut) {}))
        index (resolve plan latest)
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
                                       (let [version (stamp id)]
                                         (prove! (= sequence-id (:return-type-fn-id version)
                                                    (get-in fns [id :return-type-fn-id])))
                                         [id {:source-type-fn-id sequence-id :target-type-fn-id nullable-list-id
                                              :source-versions {(:id version) sequence-id}}])))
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
        selected-id (ids/binding-id owner present-port)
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
                   (map (partial projection owner present-port)) (sort selected-sites))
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
              before (resolve plan cut)
              after (resolve candidate cut)
              use-sites (scoped/list-uses source (:by-id before) lists branch)]
          (prove! (= sites (with-original #(archived-sites historical owner :rows use-sites))))
          (prove! (= pass-days (mapv #(scoped-name before historical with-original use-sites % :days) (sort expected-owners))))
          (doseq [row rows] (inputs/validate-row! (assoc after :bindings (:by-id after)) row))
          (doseq [id (conj heirs owner stats-route csv-route)]
            (let [analysis (:analysis (compile/compile-stored (view/collect-frozen id after) id trusted))
                  observed (mapv :name (get-in analysis [:public-input :root :fields]))
                  names (with-original #(:names (surface/surface-names id historical)))]
              (prove! (and (= :checked (:status analysis)) (= names observed)))))))
      candidate)))


(defn replay
  "Restore the archived usage row group and check both mounted report readers."
  [source plan history with-original trusted]
  (if (and (:graph history) (get-in history [:births owner]))
    (try
      (usage-plan source plan history with-original trusted)
      (catch clojure.lang.ExceptionInfo error
        (if (or (= ::unproved (:type (ex-data error)))
                (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                           (some-> error ex-data :type namespace)))
          plan
          (throw error))))
    plan))
