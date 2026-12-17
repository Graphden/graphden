(ns graphden.input.offline-registry-relays
  "Restore a public argument consumed by a bound Registry lookup."
  (:refer-clojure :exclude [selector])
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-form-captures :as forms]
    [graphden.input.offline-lexical-callbacks :as lexical]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private selector (ids/fn-id "app.registry" :semver-pick))
(def ^:private panel-rows (ids/fn-id "app.registry" :_pkg-panel-rows))


(defn- only
  [[one & more]]
  (when (empty? more) one))


(defn- reader
  "Require the same physical cell for omission, explicit nil and a supplied marker."
  [graph owner field]
  (when-let [{:keys [entries markers profiles]} (forms/public-arguments graph owner)]
    (let [site (only (:readers (routes/supplied-reader-ownership graph owner field)))
          keys-in (set (keys (surface/translate-arguments entries markers)))
          matches? (fn [[args translated]]
                     (let [trace (routes/forwarding-origin-index graph owner translated)
                           supplied? (contains? args field)
                           selected (fn [{:keys [origin] local-reader :reader}]
                                      (when (or (= site local-reader)
                                                (and (= :supplied (:kind origin)) (keys-in (:input-key origin))))
                                        [local-reader origin]))
                           [actual origin] (only (keep selected (:reads trace)))]
                       (and (:complete? trace) (= site actual)
                            (if supplied?
                              (and (= :supplied (:kind origin)) (keys-in (:input-key origin))
                                   (identical? (args field) (:value origin)))
                              (= :absent (:kind origin))))))]
      (when (and (= #{field} (set (keys markers))) (= 3 (count profiles))
                 site (= field (:name site)) (= 1 (count (:uses site)))
                 (nil? (:item-id site)) (empty? (:callbacks site))
                 (every? matches? profiles))
        site))))


(defn- claim
  [index graph stamps owner writer]
  (let [callee (:ref-fn-id writer)
        input (get-in index [:fns owner :input-type-fn-id])
        present (get-in index [:members input])
        field (only (:names (surface/surface-names owner graph)))
        site (when field (reader graph owner field))
        slot (:slot-id site)
        info (get-in index [:fields slot])
        stamp (ordinary/archived-writer-stamp stamps writer)]
    (when (and stamp input site (= owner (:fn-id writer)) (= callee (:fn-id site))
               (= [(:id writer)] (:uses site))
               (= (:id writer) (get-in graph [:binding-by-fn-slot [owner (:slot-id writer)] :id]))
               (= slot (ids/slot-id callee field)) (= (name field) (:name info))
               (= #{(:source-slot-id info)} (routes/native-reader-slots graph site))
               (uuid? (:source-slot-id info)) (false? (:required info))
               (not-any? #(= (name field) (get-in index [:fields (:slot-id %) :name])) present)
               (lexical/exact-stored-writer? index (:by-id index) writer))
      {:owner owner :name (name field) :stamp stamp
       :member {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot}
       :position (inc (reduce max -1 (keep :position present)))
       :reads [{:id (migration/derived-id :archived-registry-argument (:id writer) slot)
                :fn-id owner :scope-path [(:id writer)] :target-path [slot]
                :expression-kind "projection" :value-present false
                :projection-scope-path [] :projection-path [slot]}]})))


(defn- enclosed?
  "All reverse paths from the lookup must cross the checked callback boundary."
  [{:keys [by-id fns]} owner boundary]
  (let [incoming (reduce (fn [m {:keys [fn-id ref-fn-id]}]
                           (if ref-fn-id (update m ref-fn-id (fnil conj #{}) fn-id) m)) {} (vals by-id))
        callers (reduce (fn [m {:keys [id parent-ids]}]
                          (reduce #(update %1 %2 (fnil conj #{}) id) m parent-ids)) incoming (vals fns))]
    (letfn [(within?
              [id trail]
              (or (= boundary id)
                  (and (not (trail id)) (seq (callers id))
                       (every? #(within? % (conj trail id)) (callers id)))))]
      (within? owner #{}))))


(defn- compiled
  [index owner trusted]
  (:analysis (compile/compile-stored (view/collect-frozen owner index) owner trusted)))


(defn- same-callback-reads?
  "Follow the added projection from each parameter to its original physical
   reader. No other callback address or argument may change."
  [before after owner {:keys [id target-path scope-path]}]
  (let [root (get-in before [:scopes [] :fn-id])
        paths (for [[scope node] (:scopes before) :when (= owner (:fn-id node))] scope)
        readers (into {} (map (fn [scope]
                                [[[root scope] target-path]
                                 [[root (into scope scope-path)] target-path]])) paths)
        targets (frequencies (mapcat #(map :target (:call-sites %)) (vals (:closures after))))
        exact? (fn [[source [[_ path] _ :as destination]]]
                 (let [row (get-in after [:scopes path :bindings destination])]
                   (and (= 1 (targets source))
                        (= id (:binding-id row))
                        (= :projection (get-in row [:reference :mode]))
                        (= source (get-in row [:reference :source])))))
        follow (fn [site] (update site :target #(get readers % %)))
        resolved (update after :closures update-vals #(update % :call-sites (partial mapv follow)))]
    (and (uuid? root) (= root (get-in after [:scopes [] :fn-id])) (seq readers) (every? exact? readers)
         (lexical/preserved-callbacks? before resolved #{}))))


(defn- restored?
  [before after trusted {:keys [owner name reads]}]
  (let [{:keys [id scope-path target-path]} (first reads)
        old (compiled before owner trusted)
        current (compiled after owner trusted)
        field (keyword name)
        nested [[owner scope-path] target-path]
        original (only (filter #(= :input-field (:kind %)) (vals (get-in old [:public-input :routes]))))
        public (get-in current [:public-input :routes [field]])
        bound (get-in current [:scopes scope-path :bindings nested])]
    (and (= :checked (:status old) (:status current))
         (= nested (:address original))
         (= [field] (mapv :name (get-in current [:public-input :root :fields])))
         (= :input-field (:kind public)) (= [[owner []] target-path] (:address public))
         (= (dissoc original :address) (dissoc public :address))
         (= id (:binding-id bound)) (= (:address public) (get-in bound [:reference :source]))
         (same-callback-reads? (compiled before panel-rows trusted)
                               (compiled after panel-rows trusted) owner (first reads)))))


(defn- replay-one
  [source plan {:keys [history with-original trusted index stamps]} owner writer]
  (let [{:keys [graph cuts latest]} history
        prove #(claim index (graph %) stamps owner writer)]
    (when-let [entry (with-original #(prove latest))]
      (let [since (subseq cuts >= (get-in entry [:stamp :change-revision]))]
        (when (and (seq since) (with-original #(every? (fn [cut] (= entry (prove cut))) since)))
          (when-let [candidate (ordinary/install-group
                                 source plan [entry]
                                 (fn [target]
                                   (inputs/validate-row! (assoc target :bindings (:by-id target)) (first (:reads entry)))))]
            (let [old (revisions/structured-target-at source plan)
                  updated (revisions/structured-target-at source candidate)]
              (when (every? (fn [cut]
                              (let [before (ordinary/index-target (old cut) {})]
                                (and (enclosed? before owner panel-rows)
                                     (restored? before (ordinary/index-target (updated cut) {}) trusted entry))))
                            since)
                candidate))))))))


(defn replay
  "Expose an original input beneath a single reference. Preserve every existing
   writer, version, diagnostic and the enclosing panel callback ABI."
  [source plan {:keys [graph latest] :as history} with-original trusted]
  (let [[branch & other] (:branch source)]
    (if (and graph (uuid? (:id branch)) (empty? other) (nil? (:base-branch-id branch))
             (empty? (:branch-merge source)) (get-in (graph latest) [:fn-map panel-rows]))
      (try
        (let [original (graph latest)
              candidates (for [[owner refs] (sort-by key (group-by :fn-id (filter :ref-fn-id (:binding source))))
                               :let [writer (only refs)]
                               :when (and writer (some #{selector} (lookups/inheritance-chain* owner original)))]
                           [owner writer])
              ctx {:history history
                   :with-original with-original :trusted trusted
                   :stamps {:branch (:id branch) :writers (group-by :binding-id (:binding-version source))
                            :functions (group-by :fn-id (:fn-version source))}}]
          (first
            (reduce (fn [[current index :as state] [owner writer]]
                      (if-let [updated (replay-one source current (assoc ctx :index index) owner writer)]
                        [updated (ordinary/index-target source updated)]
                        state))
                    [plan (ordinary/index-target source plan)] candidates)))
        (catch clojure.lang.ExceptionInfo error
          (if (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                         (some-> error ex-data :type namespace))
            plan
            (throw error))))
      plan)))
