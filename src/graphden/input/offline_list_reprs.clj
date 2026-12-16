(ns graphden.input.offline-list-reprs
  "Recover the single Value argument of dynamically selected list renderers."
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


(def ^:private renderers
  [[(ids/fn-id "app.reprs" :_repr-record-list) #uuid "b6037e63-fb46-5fef-9d3f-9a1dec1c9764" [:list [:map :keyword :any]] 6]
   [(ids/fn-id "app.reprs" :_repr-numeric-list) #uuid "5fba7a4d-7c7f-5d6a-8986-1be913f65525" [:list :numeric] 2]])


(defn- prove!
  [proof]
  (when-not proof (throw (ex-info "Unverified list renderer" {:type ::unsupported}))))


(defn- inlet
  "Follow already checked aliases to the still unbound input. Several
   original readers can converge on a single public input."
  [analysis address]
  (loop [[scope :as at] address seen #{}]
    (prove! (not (seen at)))
    (let [{:keys [reference expression]} (get-in analysis [:scopes (second scope) :bindings at])]
      (if (= :projection (:mode reference))
        (let [source (:source reference)]
          (prove! (and source (= :projection (:kind expression)) (= source ((juxt :scope :path) expression))))
          (recur source (conj seen at)))
        at))))


(defn- ports
  [graph uses target trusted with-original [owner field _ n]]
  (let [readers (with-original #(do (prove! (= [:value] (:names (surface/surface-names owner graph))))
                                    (:readers (routes/supplied-reader-ownership graph owner :value))))
        analysis (:analysis (compile/analyze-stored (view/collect-frozen owner target) owner trusted))
        public (for [[_ r] (get-in analysis [:public-input :routes]) :when (= :input-field (:kind r))] r)
        ends (for [{:keys [slot-id] :as reader} readers
                   :let [[scope path] (scoped/replay-address uses [(:uses reader) [slot-id]])]]
               (inlet analysis [[owner scope] path]))]
    (prove! (and (= n (count readers)) (every? #(= :value (:name %)) public)
                 (some #(= field (:origin-field-id %)) public)
                 (= (set ends) (set (map :address public)))))
    (vec (sort (set ends)))))


(defn- version
  [stamp fk row]
  (assoc (merge (select-keys stamp [:author-id :author-label :change-id :change-revision :branch-id :created-at]) row)
         fk (:id row) :id (migration/derived-id fk (:id stamp) (:id row))))


(defn- install
  [target plan [[owner field domain] addresses stamp]]
  (let [record (get-in target [:fns owner :input-type-fn-id])
        members (get-in target [:members record])
        start (inc (reduce max -1 (keep :position members)))
        optional (migration/derived-id :repr-opt owner)
        items (migration/derived-id :repr-items owner)
        type-id (migration/derived-id :repr-type owner)
        type-row {:id type-id :name nil :constraint [:union :null domain]}
        original (select-keys (get-in target [:fields field]) [:name :required :type-fn-id])
        slots [(assoc original :id optional :required false :type-fn-id type-id)
               (assoc original :id items :name "items")]
        links (mapv (fn [id position]
                      (cond-> {:id (ids/fn-slot-id record id) :fn-id record :slot-id id :position position}
                        (= id optional) (assoc :input-default {:value nil})))
                    [optional items] [start (inc start)])
        coalesce (ids/fn-id "core.logic" :coalesce)
        call (ids/binding-id owner items)
        fallback (ids/slot-id coalesce :default)
        project (fn [scope path source]
                  {:id (migration/derived-id :list-renderer owner scope path)
                   :fn-id owner :scope-path scope :target-path path :expression-kind "projection"
                   :projection-scope-path [] :projection-path [source] :value-present false})
        rows (into [{:id call :fn-id owner :scope-path [] :target-path [items]
                     :expression-kind "ref" :ref-fn-id coalesce :value-present false}
                    (project [call] [(ids/slot-id coalesce :value)] optional)
                    {:id (migration/derived-id call fallback) :fn-id owner :scope-path [call] :target-path [fallback]
                     :expression-kind "value" :value-present true :value []}]
                   (map (fn [[[_ scope] path]] (project scope path items))) addresses)
        origins (into {} (map (fn [row] [[[owner (:scope-path row)] (:target-path row)] (:id row)])) rows)]
    (prove! (and (= "value" (:name original)) (uuid? record)
                 (not-any? (:fields target) [items optional]) (not (get-in target [:fns type-id]))
                 (not-any? (:by-id target) (map :id rows))
                 (= (count origins) (count rows))
                 (not-any? #(contains? (get-in plan [:mapping :binding-origins]) %) (keys origins))))
    (-> plan
        (update-in [:additions :fn] conj (assoc type-row :parent-ids []))
        (update-in [:additions :fn-version] conj (version stamp :fn-id type-row))
        (update-in [:additions :slot] into slots)
        (update-in [:additions :fn-slot] into links)
        (update-in [:additions :fn-slot-version] into (map (partial version stamp :fn-slot-id)) links)
        (update-in [:additions :input-binding] into rows)
        (update-in [:additions :input-binding-version] into (map (partial ordinary/projection-version stamp)) rows)
        (update-in [:mapping :binding-origins] merge origins))))


(defn- recover
  [source plan {:keys [graph latest cuts births]} with-original trusted]
  (let [owners (set (map first renderers))
        before (revisions/structured-target-at source plan)
        target (ordinary/index-target (before latest) {})
        branch (:id (first (:branch source)))
        uses (scoped/list-uses source (:by-id target) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source)) branch)
        born (births (ffirst renderers))
        claims (for [[owner :as config] renderers
                     :let [[stamp & later] (filter #(= owner (:fn-id %)) (:fn-version source))]]
                 (do (prove! (and (empty? later) stamp (= branch (:branch-id stamp)) (= born (:change-revision stamp))))
                     [config (ports (graph latest) uses target trusted with-original config) stamp]))
        candidate (reduce (partial install target) plan claims)
        after (revisions/structured-target-at source candidate)]
    (prove! (and (= 1 (count (:branch source))) (contains? cuts born)
                 (not-any? #(some owners (:parent-ids %)) (:fn source))
                 (not-any? #(owners (:ref-fn-id %)) (vals (:by-id target)))))
    (doseq [cut (subseq cuts >= born)]
      (let [base (ordinary/index-target (before cut) {})
            current (ordinary/index-target (after cut) {})
            storage (assoc current :bindings (:by-id current))]
        (doseq [[[owner :as config] addresses] claims]
          (prove! (= addresses (ports (graph cut) uses base trusted with-original config)))
          (doseq [row (get-in current [:bindings owner])] (inputs/validate-row! storage row))
          (let [analysis (:analysis (compile/compile-stored (view/collect-frozen owner current) owner trusted))]
            (prove! (and (= :checked (:status analysis))
                         (= [:value] (mapv :name (get-in analysis [:public-input :root :fields])))))))))
    (assoc-in candidate [:mapping :list-renderers] (mapv (comp :id last) claims))))


(defn replay
  "Preserve omission and explicit nil as the original empty rendering."
  [source plan history with-original trusted]
  (if (and (:graph history) (ifn? (:births history)) (not (get-in plan [:mapping :list-renderers]))
           (every? (comp (:births history) first) renderers))
    (try
      (recover source plan history with-original trusted)
      (catch clojure.lang.ExceptionInfo e
        (if (or (= ::unsupported (:type (ex-data e)))
                (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                           (some-> e ex-data :type namespace)))
          plan
          (throw e))))
    plan))
