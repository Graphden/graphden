(ns graphden.input.offline-history-revision
  "Project the original revision into both readers of the history guard."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private guard (ids/fn-id "app.editor" :_history-positive-revision?))
(def ^:private reader (ids/fn-id "app.editor" :_history-revision))
(def ^:private revision (ids/slot-id reader :revision))
(def ^:private nullable-int (ids/fn-id "core.refinements" :nullable-int))


(defn- archived-uses
  [graph]
  (when (= {:names [:revision] :accepted #{:revision}} (surface/surface-names guard graph))
    (let [surface (surface/surface-entries guard graph)
          trace #(routes/forwarding-origin-index graph guard (surface/translate-arguments surface %))
          absent (trace {})
          nil-value (trace {:revision nil})
          marker (Object.)
          supplied (trace {:revision marker})
          readers (fn [trace accepts?]
                    (when (:complete? trace)
                      (into #{} (keep (fn [{:keys [origin] local-reader :reader}] (when (accepts? origin) local-reader))) (:reads trace))))
          marked (readers supplied #(and (= :supplied (:kind %)) (identical? marker (:value %))))
          input-key (:input-key (:origin (some #(when (contains? marked (:reader %)) %) (:reads supplied))))]
      (when (and (= 2 (count marked)) (some? input-key)
                 (every? #(and (= reader (:fn-id %)) (empty? (:callbacks %)) (nil? (:item-id %))) marked)
                 (every? (or (readers absent #(= :absent (:kind %))) #{}) marked)
                 (= marked (readers nil-value #(= [:supplied nil input-key] ((juxt :kind :value :input-key) %)))))
        (set (map :uses marked))))))


(defn- through-relay
  [index [scope path :as address]]
  (or (some (fn [n]
              (let [anchor (subvec scope 0 n)
                    enclosing (get-in index [:by-id (peek anchor) :ref-fn-id])
                    descriptor (get-in index [:fns enclosing :input-type-fn-id])
                    relative (subvec scope n)]
                (when (and (some #(= revision (:slot-id %)) (get-in index [:members descriptor]))
                           (some #(= [relative path "projection" [] path]
                                     ((juxt :scope-path :target-path :expression-kind :projection-scope-path :projection-path) %))
                                 (get-in index [:bindings enclosing])))
                  [anchor path])))
            (range 1 (count scope)))
      address))


(defn- checked?
  [index rows trusted]
  (let [{:keys [analysis]} (compile/compile-stored (view/collect-frozen guard index) guard trusted)
        public (get-in analysis [:public-input :root :fields])
        source [[guard []] [revision]]]
    (and (= :checked (:status analysis)) (= [[:revision false]] (mapv (juxt :name :required-now?) public))
         (not-any? (comp seq :external-captures) (vals (:closures analysis)))
         (every? (fn [{:keys [id scope-path target-path]}]
                   (let [address [[guard scope-path] target-path]
                         stored (get-in analysis [:scopes scope-path :bindings address])]
                     (and (= [id source] [(:binding-id stored) (get-in stored [:reference :source])])
                          (some #(= [address source] ((juxt :from :source) %)) (:projections analysis)))))
                 rows))))


(defn- install
  [source plan history with-original trusted]
  (let [{:keys [graph latest cuts births]} history
        [{:keys [id] :as branch} & other] (:branch source)
        birth (births guard)
        [stamp & more] (filter #(= guard (:fn-id %)) (:fn-version source))]
    (when (and graph id (empty? other) (nil? (:base-branch-id branch)) (empty? (:branch-merge source))
               birth stamp (empty? more) (contains? cuts latest)
               (= [id birth nil] ((juxt :branch-id :change-revision :deleted-at) stamp)))
      (when-let [original (with-original #(archived-uses (graph latest)))]
        (let [resolved (revisions/structured-target-at source plan)
              target #(ordinary/index-target (resolved %) {})
              index (target latest)
              descriptor (get-in index [:fns guard :input-type-fn-id])
              members (get-in index [:members descriptor])
              lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
              uses (scoped/list-uses source (:by-id index) lists id)
              placements (mapv #(scoped/replay-address uses [% [revision]]) (sort original))
              addresses (fn [index] (mapv #(through-relay index %) placements))
              expected (addresses index)]
          (when (and (= (migration/derived-id :input-type guard) descriptor)
                     (= ["revision" nullable-int false nil]
                        ((juxt :name :type-fn-id :required :org-id) (get-in index [:fields revision])))
                     (not-any? #(= revision (:slot-id %)) members)
                     (= 2 (count (set expected))) (every? (comp seq first) expected))
            (let [member {:id (ids/fn-slot-id descriptor revision) :fn-id descriptor :slot-id revision
                          :position (inc (reduce max -1 (map :position members))) :input-default {:value nil}}
                  version (merge (select-keys stamp [:branch-id :change-id :change-revision :created-at :author-id :author-label])
                                 member {:id (migration/derived-id :history-guard-membership-version (:id member) (:id stamp))
                                         :fn-slot-id (:id member)})
                  rows (mapv (fn [[scope path]]
                               {:id (migration/derived-id :history-guard-revision guard scope revision)
                                :fn-id guard :scope-path scope :target-path path
                                :expression-kind "projection" :value-present false
                                :projection-scope-path [] :projection-path [revision]}) expected)
                  declared (-> plan (update-in [:additions :fn-slot] conj member)
                               (update-in [:additions :fn-slot-version] conj version))
                  base (ordinary/index-target ((revisions/structured-target-at source declared) latest) {})
                  candidate (reduce #(ordinary/append-archived-projection %1 base stamp %2) declared rows)
                  at (revisions/structured-target-at source candidate)]
              (when (every? (fn [cut]
                              (and (= original (with-original #(archived-uses (graph cut))))
                                   (= expected (addresses (target cut)))
                                   (checked? (ordinary/index-target (at cut) {}) rows trusted)))
                            (subseq cuts >= birth))
                candidate))))))))


(defn replay
  "Install the shared input only when both archived reads retain their exact
   origin and the persisted guard checks with its original optional surface."
  [source plan history with-original trusted]
  (try
    (or (install source plan history with-original trusted) plan)
    (catch clojure.lang.ExceptionInfo error
      (if (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                     (some-> error ex-data :type namespace))
        plan
        (throw error)))))
