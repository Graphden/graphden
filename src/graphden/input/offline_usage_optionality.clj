(ns graphden.input.offline-usage-optionality
  "Keep the shipped usage readers' window and limit fallbacks at archived named inputs."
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
    [graphden.types.core :as types]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private execution (partial ids/fn-id "app.execution"))
(def ^:private route (partial ids/fn-id "app.routes"))
(def ^:private coalesce (ids/fn-id "core.logic" :coalesce))
(def ^:private optional-int (ids/fn-id "core.refinements" :nullable-int))
(def ^:private int-id (ids/primitive-fn-id :int))


(def ^:private argument-defaults
  {(execution :usage-org-daily) [(execution :_usage-org-daily-raw) {:days 7}]
   (execution :usage-org-fn-stats) [(execution :_usage-org-fn-stats-raw) {:days 7 :limit 20}]
   (execution :usage-all-org-stats) [(execution :_usage-all-org-stats-raw) {:days 7 :limit 20}]})


(defn- prove!
  [condition]
  (when-not condition
    (throw (ex-info "Unproved archived usage default" {:type ::unproved}))))


(defn- only
  [rows]
  (prove! (= 1 (count rows)))
  (first rows))


(defn- reader-site
  [graph owner name uses]
  (let [marker (Object.)
        entries (surface/surface-entries owner graph)
        trace (fn [value] (routes/forwarding-origin-index graph owner (surface/translate-arguments entries value)))
        supplied (trace {name marker})
        explicit (trace {name nil})
        omitted (trace {})
        selected (fn [run token]
                   (into #{} (keep (fn [{:keys [reader origin]}]
                                     (when (and (= :supplied (:kind origin)) (identical? token (:value origin))) reader)))
                         (:reads run)))
        reader (only (selected supplied marker))]
    (prove! (and (every? :complete? [supplied explicit omitted])
                 (= #{reader} (selected explicit nil))
                 (some #(and (= reader (:reader %)) (= :absent (get-in % [:origin :kind]))) (:reads omitted))))
    (scoped/replay-address uses [(:uses reader) [(:slot-id reader)]])))


(defn- argument
  [source plan index history with-original uses owner native [name fallback]]
  (let [members (get-in index [:members (get-in index [:fns owner :input-type-fn-id])])
        member (only (filter #(= (clojure.core/name name) (get-in index [:fields (:slot-id %) :name])) members))
        field (:slot-id member)
        declaration (get-in index [:fields field])
        optional-field (migration/derived-id :archived-usage-optional-argument field)
        native-slot (ids/slot-id native name)
        [scope path :as site] (with-original #(reader-site ((:graph history) (:latest history)) owner name uses))
        original (only (filter #(= [scope path] ((juxt :scope-path :target-path) %)) (get-in index [:bindings owner])))
        id (:id original)
        versions (filter #(= id (:input-binding-id %)) (get-in plan [:additions :input-binding-version]))
        stamp (only versions)
        members (filter #(= field (:slot-id %)) (get-in plan [:additions :fn-slot]))
        memberships (into #{} (map :id) members)
        descendant-ids (into #{} (map :fn-id) members)
        versioned-members (filter #(memberships (:fn-slot-id %)) (get-in plan [:additions :fn-slot-version]))
        shape [:fn-id :scope-path :target-path :expression-kind :projection-scope-path :projection-path :value-present]
        inner {:fn-id owner :scope-path (conj scope id)}
        value-slot (ids/slot-id coalesce :value)
        default-slot (ids/slot-id coalesce :default)
        rows [(assoc inner :id (migration/derived-id id value-slot) :target-path [value-slot]
                     :expression-kind "projection" :projection-scope-path [] :projection-path [optional-field] :value-present false)
              (assoc inner :id (migration/derived-id id default-slot) :target-path [default-slot]
                     :expression-kind "value" :value fallback :value-present true)]]
    (prove! (and (= [native-slot] path) (= [native] (mapv #(get-in index [:by-id % :ref-fn-id]) scope))
                 (= [int-id true native-slot nil] (mapv declaration [:type-fn-id :required :source-slot-id :org-id]))
                 (nil? (get-in index [:fields optional-field]))
                 (some #(= field (:id %)) (:slot source))
                 (seq members) (memberships (:id member)) (every? #(nil? (:input-default %)) members)
                 (not-any? #(and (= field (:slot-id %)) (descendant-ids (:fn-id %))) (:fn-slot source))
                 (= memberships (into #{} (map :fn-slot-id) versioned-members))
                 (every? #(and (= field (:slot-id %)) (nil? (:input-default %))) versioned-members)
                 (= ["projection" [] [field] false] (mapv original [:expression-kind :projection-scope-path :projection-path :value-present]))
                 (= (mapv original shape) (mapv stamp shape))
                 (not-any? (:by-id index) (map :id rows))))
    {:field field :optional-field (assoc declaration :id optional-field :type-fn-id optional-int :required false)
     :memberships memberships :id id :owner owner :name name :site site :rows rows
     :versions (mapv (partial ordinary/projection-version stamp) rows)}))


(defn- attach-defaults
  [plan claims]
  (let [fields (into {} (map (juxt :field (comp :id :optional-field))) claims)
        members (into #{} (mapcat :memberships) claims)
        readers (into #{} (map :id) claims)
        retarget #(mapv (fn [id] (get fields id id)) %)
        optionalize (fn [row id-key]
                      (cond-> row
                        (members (id-key row)) (assoc :slot-id (fields (:slot-id row)) :input-default {:value nil})))
        normalize (fn [row id-key]
                    (cond-> row
                      (some fields (:target-path row)) (update :target-path retarget)
                      (some fields (:projection-path row)) (update :projection-path retarget)
                      (readers (id-key row)) (-> (dissoc :projection-scope-path :projection-path)
                                                 (assoc :expression-kind "ref" :ref-fn-id coalesce))))
        rows (into [] (mapcat :rows) claims)]
    (-> plan
        (update-in [:additions :slot] into (map :optional-field) claims)
        (update-in [:additions :fn-slot] #(mapv (fn [row] (optionalize row :id)) %))
        (update-in [:additions :fn-slot-version] #(mapv (fn [row] (optionalize row :fn-slot-id)) %))
        (update-in [:additions :input-binding] #(into (mapv (fn [row] (normalize row :id)) %) rows))
        (update-in [:additions :input-binding-version]
                   #(into (mapv (fn [row] (normalize row :input-binding-id)) %) (mapcat :versions claims)))
        (update-in [:mapping :binding-origins]
                   (fn [origins]
                     (let [retained (into {} (map (fn [[[scope path] id]] [[scope (retarget path)] id])) origins)]
                       (into retained (map (fn [{:keys [fn-id scope-path target-path id]}]
                                             [[[fn-id scope-path] target-path] id])) rows)))))))


(defn- usage-default-plan
  [source plan {:keys [graph latest cuts births] :as history} with-original trusted]
  (let [resolve-target (fn [p cut] (ordinary/index-target ((revisions/structured-target-at source p) cut) {}))
        before (resolve-target plan latest)
        owners (set (keys argument-defaults))
        birth (apply min (map births owners))
        lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
        branch (:id (only (:branch source)))
        uses #(scoped/list-uses source (:by-id %) lists branch)
        sites (uses before)
        claims (into [] (mapcat (fn [[owner [native args]]]
                                  (map (partial argument source plan before history with-original sites owner native) (sort args))))
                     (sort argument-defaults))
        candidate (attach-defaults plan claims)]
    (prove! (and (= 5 (count claims)) (every? #(= birth (births %)) owners)))
    (doseq [cut (subseq cuts >= birth)]
      (let [after (resolve-target candidate cut)
            original (graph cut)
            validate (assoc after :bindings (:by-id after))
            readers (uses (resolve-target plan cut))]
        (doseq [{:keys [owner name site rows]} claims]
          (prove! (= site (with-original #(reader-site original owner name readers))))
          (doseq [row rows] (inputs/validate-row! validate row)))
        (doseq [id (into owners (map route) [:partial-stats :api-usage-csv])]
          (let [analysis (:analysis (compile/compile-stored (view/collect-frozen id after) id trusted))
                fields (get-in analysis [:public-input :root :fields])]
            (prove! (and (= :checked (:status analysis))
                         (= (mapv :name fields) (with-original #(:names (surface/surface-names id original))))
                         (every? (fn [field]
                                   (and (= #{:null :int} (set (types/union-members (:type field))))
                                        (not (:required-now? field)))) fields)))))))
    (update candidate :exceptions
            (partial filterv (fn [{:keys [id code]}] (not (and (= :rename-projection-required code) (owners id))))))))


(defn replay
  "Normalize the native SQL defaults only at the five verified forwarded operands."
  [source plan {:keys [graph births] :as history} with-original trusted]
  (if (and graph (every? births (keys argument-defaults)))
    (try
      (usage-default-plan source plan history with-original trusted)
      (catch clojure.lang.ExceptionInfo error
        (if (or (= ::unproved (:type (ex-data error)))
                (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                           (some-> error ex-data :type namespace)))
          plan
          (throw error))))
    plan))


(defn installed-defaults
  "Derive the nullable window and limit arguments from the same five
   original native reads used by the single-branch migration."
  [{:keys [source root graph timeline list-paths]} plan activation]
  (let [index (ordinary/index-target (revisions/structured-root source plan root) {})
        {:keys [cuts] at :graph} @timeline
        claims (for [[owner [native args]] (sort argument-defaults) arg (sort args)]
                 (argument source plan index {:graph (constantly graph)} #(%)
                           @list-paths owner native arg))]
    (prove! (= 5 (count claims)))
    (doseq [cut (subseq cuts >= (:created-at activation))
            :let [snapshot (at cut)]
            {:keys [owner name site]} claims]
      (prove! (= site (reader-site snapshot owner name @list-paths))))
    (attach-defaults plan claims)))
