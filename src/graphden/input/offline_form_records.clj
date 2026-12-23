(ns graphden.input.offline-form-records
  "Recover descriptor callbacks whose record input comes from the original guarded type read."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-positional-callbacks :as positional]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private descriptor-step (ids/fn-id "app.forms" :_descriptor-step))
(def ^:private descriptor-record (ids/fn-id "app.forms" :_descriptor-record))
(def ^:private descriptor-type (ids/fn-id "app.forms" :_descriptor-type))
(def ^:private record-test (ids/fn-id "app.forms" :_form-record-type?))
(def ^:private ensure-type (ids/fn-id "core.logic" :ensure-type))
(def ^:private checked-domain [:union :null [:map :keyword :any]])


(defn- original-value-row
  [graph owner native name]
  (get-in graph [:binding-by-fn-slot [owner (ids/slot-id native name)]]))


(defn- guarded-reads
  [graph owner writer]
  (let [cond-id (ids/fn-id "core.logic" :cond)
        {:keys [fn-map items-by-binding]} graph
        step (original-value-row graph descriptor-step cond-id :clauses)
        arms (sort-by :position (items-by-binding (:id step)))
        [pair & others] (filter #(= descriptor-record (:ref-fn-id (second %))) (partition 2 arms))
        [test branch] pair
        guard (:ref-fn-id test)
        lookup (original-value-row graph guard record-test :type-expr)
        canonical (ids/fn-id "app.forms" :_form-canonical-type)
        input (:ref-fn-id (original-value-row graph descriptor-type canonical :type-expr))
        get-id (ids/fn-id "core.collections" :get)
        key-row (original-value-row graph input get-id :key)
        fallback (original-value-row graph input get-id :default)]
    (when (and step branch (empty? others) (= descriptor-type (:ref-fn-id writer) (:ref-fn-id lookup))
               (= [record-test] (get-in fn-map [guard :parent-ids]))
               (= [canonical] (get-in fn-map [descriptor-type :parent-ids]))
               (= [get-id] (get-in fn-map [input :parent-ids]))
               (= [true :type] ((juxt :value-present :value) key-row))
               (= [true nil] ((juxt :value-present :value) fallback))
               (= cond-id (:id (lookups/root-fn descriptor-step fn-map graph))))
      (let [marker (Object.)
            entries (surface/surface-entries descriptor-step graph)
            trace (routes/forwarding-origin-index graph descriptor-step (surface/translate-arguments entries {:input marker}))
            frames (set (:original-frames trace))
            [caller & more] (filter #(= owner (first %)) frames)
            caller-path (second caller)
            before [(:id test) (:id lookup)]
            after (when caller-path (conj caller-path (:id writer)))
            accesses (fn [prefix]
                       (keep (fn [{:keys [reader origin]}]
                               (let [uses (:uses reader)]
                                 (when (and (< (count prefix) (count uses)) (= prefix (subvec uses 0 (count prefix)))
                                            (= :input (:name reader)))
                                   [(:kind origin) (:input-key origin) (identical? marker (:value origin))])))
                             (:reads trace)))]
        (when (and (:complete? trace) caller (empty? more) (= (:id branch) (first caller-path))
                   (contains? frames [descriptor-type before []]) (contains? frames [descriptor-type after []])
                   (let [[control & extra] (accesses before)]
                     (and control (empty? extra) (= :supplied (first control)) (last control)
                          (= [control] (vec (accesses after))))))
          (when-let [{:keys [readers-by-origin complete?]} (routes/reference-reader-index graph owner writer {})]
            (let [readers (into #{} (comp (filter #(= (:id writer) (:binding-id (key %)))) (mapcat val)) readers-by-origin)]
              (when (and complete? (seq readers)
                         (every? #(= [:record-type (ids/fn-id "app.forms" :_descriptor-field-type)]
                                     ((juxt :name :fn-id) %)) readers))
                readers))))))))


(defn- checked-record
  [plan original stamp]
  (let [{:keys [id fn-id target-path]} original
        check-id (migration/derived-id :archived-checked-record-type id)
        literal-id (migration/derived-id :archived-checked-record-type-literal id)
        value-path [(ids/slot-id ensure-type :value)]
        move (fn [id-key rows]
               (mapv #(cond-> % (= id (id-key %)) (assoc :scope-path [check-id] :target-path value-path)) rows))
        checked {:id check-id :fn-id fn-id :scope-path [] :target-path target-path
                 :expression-kind "ref" :value-present false :ref-fn-id ensure-type}
        literal {:id literal-id :fn-id fn-id :scope-path [check-id] :target-path [(ids/slot-id ensure-type :type)]
                 :expression-kind "value" :value-present true :value checked-domain}]
    (-> plan
        (update-in [:additions :input-binding] #(into (move :id %) [checked literal]))
        (update-in [:additions :input-binding-version]
                   #(into (move :input-binding-id %) (map (partial ordinary/projection-version stamp)) [checked literal]))
        (update-in [:mapping :binding-origins] assoc
                   [[fn-id []] target-path] check-id
                   [[fn-id [check-id]] value-path] id
                   [[fn-id [check-id]] (:target-path literal)] literal-id))))


(defn- verified?
  [source candidate trusted original claims]
  (let [index (ordinary/index-target source candidate)
        storage (assoc index :bindings (:by-id index))
        owner (:fn-id original)
        id (:id original)
        check-id (migration/derived-id :archived-checked-record-type id)
        literal-id (migration/derived-id :archived-checked-record-type-literal id)
        moved (get-in index [:by-id id])
        projections (mapcat :reads claims)]
    (try
      (doseq [row (into (mapv (:by-id index) [id check-id literal-id]) projections)]
        (inputs/validate-row! storage row))
      (let [{:keys [analysis]} (compile/analyze-stored (view/collect-frozen owner index) owner trusted)
            source-address [[owner (:scope-path moved)] (:target-path moved)]
            check-address [[owner []] (:target-path original)]
            source-row (get-in analysis [:scopes [check-id] :bindings source-address])
            checked-row (get-in analysis [:scopes [] :bindings check-address])]
        (and (= :checked (:status analysis))
             (= [check-id :value ensure-type]
                [(:binding-id checked-row) (get-in checked-row [:reference :mode])
                 (get-in checked-row [:expression :fn-id])])
             (= [id :value (:ref-fn-id original)]
                [(:binding-id source-row) (get-in source-row [:reference :mode])
                 (get-in source-row [:expression :fn-id])])
             (every? (fn [row]
                       (let [usage (:scope-path row)
                             entry (get-in analysis [:scopes usage :bindings [[owner usage] (:target-path row)]])]
                         (= (:id row) (:binding-id entry))))
                     projections)))
      (catch clojure.lang.ExceptionInfo error
        (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
          (throw error))))))


(defn- replay-group
  [source plan history trusted writers prove]
  (let [target (ordinary/index-target source plan)
        graph ((:graph history) (:latest history))
        stamps {:branch (get-in source [:branch 0 :id])
                :writers (group-by :binding-id (:binding-version source))
                :functions (group-by :fn-id (:fn-version source))}
        candidates (filterv #(and (= descriptor-type (:ref-fn-id %))
                                  (= "record-type" (get-in target [:fields (:slot-id %) :name]))) writers)]
    (if (= 1 (count candidates))
      (let [{:keys [id fn-id slot-id] :as writer} (first candidates)
            original (get-in target [:by-id id])
            row-stamp (ordinary/archived-writer-stamp stamps writer)
            checked-id (migration/derived-id :archived-checked-record-type id)
            literal-id (migration/derived-id :archived-checked-record-type-literal id)
            guarded (guarded-reads graph fn-id (get-in graph [:binding-by-fn-slot [fn-id slot-id]]))
            peers (filterv #(= fn-id (:fn-id %)) writers)
            [checked-claim & captures] (when guarded
                                         (prove target writer guarded (filterv #(not= id (:id %)) peers)))
            ready (and row-stamp original checked-claim (every? some? captures) (empty? (:heirs checked-claim))
                       (= [original] (filterv #(= id (:id %)) (get-in plan [:additions :input-binding])))
                       (= 1 (count (filter #(= id (:input-binding-id %)) (get-in plan [:additions :input-binding-version]))))
                       (= 1 (count (filter #(= fn-id (:ref-fn-id %)) (:binding source))))
                       (not-any? #(= fn-id (:ref-fn-id %)) (:binding-list-item source))
                       (not-any? #(= descriptor-record (:ref-fn-id %)) (:binding source))
                       (= 1 (count (filter #(= descriptor-record (:ref-fn-id %)) (:binding-list-item source))))
                       (not-any? (:by-id target) [checked-id literal-id])
                       (= (count peers) (inc (count captures))))
            claims (when ready (conj (vec captures) checked-claim))
            installed (when claims (ordinary/install-group source plan claims (constantly true)))]
        (if installed
          (let [candidate (checked-record installed original row-stamp)]
            (if (verified? source candidate trusted original claims)
              (let [adapted (positional/replay source candidate history trusted [descriptor-record])]
                (if (= candidate adapted) plan adapted))
              plan))
          plan))
      plan)))


(defn replay
  "Restore the descriptor captures together with the retained record check."
  [source plan history trusted writers approved? destination]
  (replay-group
    source plan history trusted writers
    (fn [target writer _ peers]
      (let [trace (fn [graph owner writer]
                    (when-let [reads (guarded-reads graph owner writer)]
                      (when (every? (partial approved? graph) reads)
                        (into #{} (map (partial destination target graph)) reads))))]
        (cons (first (ordinary/inherited-capture-claims source target history trace [writer]))
              (ordinary/inherited-unary-capture-claims source target history peers
                                                       approved? (partial destination target)))))))


(defn replay-installed
  "Check the guard and each physical reader from the writer's first numbered
   revision. Accept the group only after checking the resolved branch."
  [{:keys [source root graph histories timeline]} live plan trusted claims verify]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        writers (filterv #(and (pending (:id %)) (:ref-fn-id %)) (:binding live))
        candidates (filterv #(= descriptor-type (:ref-fn-id %)) writers)]
    (or (when (and (= 1 (count candidates)) (= root (get-in source [:branch 0 :id])))
          (when-let [history (revisions/numbered-root-readers @timeline histories root)]
            (let [selected (merge source live)
                  prove (fn [target {:keys [fn-id slot-id] :as writer} guarded peers]
                          (let [original (get-in graph [:binding-by-fn-slot [fn-id slot-id]])]
                            (when (and (every? (:root-only? @timeline) [fn-id descriptor-record descriptor-step])
                                       (revisions/same-readers? history fn-id original guarded guarded-reads))
                              (claims selected target history (into [writer] peers)))))
                  result (replay-group selected plan history trusted writers prove)]
              (when-not (identical? plan result)
                (verify result history (:id (first candidates)) [(:fn-id (first candidates)) descriptor-record])))))
        plan)))
