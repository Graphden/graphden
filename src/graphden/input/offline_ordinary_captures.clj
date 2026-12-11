(ns graphden.input.offline-ordinary-captures
  "Restore ordinary lexical readers whose original writer and addresses are stable."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private stamps [:branch-id :change-id :change-revision :created-at :author-id :author-label])

(def ^:private writer-columns
  [:fn-id :slot-id :value-present :value :ref-fn-id :type-override-fn-id :resolver-fn-id
   :required :terminal :list-append :list-closed])

(def ^:private address (juxt :fn-id :scope-path :target-path))


(defn- readers
  [graph owner writer]
  (let [literal? (true? (:value-present writer))
        capture (fn [arguments]
                  (let [trace (if literal?
                                (routes/literal-reader-index graph owner writer arguments)
                                (routes/reference-reader-index graph owner writer arguments))
                        selected #(= (:id writer) (:binding-id (key %)))
                        reads (into #{} (comp (filter selected) (mapcat val)) (:readers-by-origin trace))
                        modes (into #{} (comp (filter selected) (mapcat val) (map :mode)) (:initializers trace))]
                    (when (and (:complete? trace) (seq reads) (or literal? (= #{:value} modes))
                               (every? #(and (seq (:uses %)) (empty? (:callbacks %)) (nil? (:item-id %))) reads))
                      reads)))
        accepted (:accepted (surface/surface-names owner graph))
        supplied (surface/translate-arguments (surface/surface-entries owner graph)
                                              (zipmap (sort accepted) (repeatedly #(Object.))))
        absent (capture {})]
    (when (and absent (or (empty? supplied) (= absent (capture supplied)))) absent)))


(defn archived-writer-stamp
  "Prove the archived writer and its owner's shared immutable birth."
  [{:keys [branch writers functions]} {:keys [id fn-id slot-id] :as writer}]
  (let [[version & later] (writers id)
        [owner & newer] (functions fn-id)]
    (when (and version owner (empty? later) (empty? newer)
               (= id (:binding-id version) (ids/binding-id fn-id slot-id))
               (nil? (:deleted-at version)) (nil? (:deleted-at owner))
               (= branch (:branch-id version) (:branch-id owner))
               (uuid? (:change-id version)) (pos-int? (:change-revision version))
               (= (mapv version (take 3 stamps)) (mapv owner (take 3 stamps)))
               (migration/same-edn? (mapv writer writer-columns) (mapv version writer-columns)))
      version)))


(defn- index-target
  [source plan]
  (let [kinds [:fn :fn-slot :slot :input-binding]
        target (migration/target-snapshot (select-keys source kinds)
                                          (update-vals (select-keys plan [:changes :additions]) #(select-keys % kinds)))
        index #(into {} (map (juxt :id identity)) (target %))]
    {:fns (index :fn) :fields (index :slot) :members (group-by :fn-id (:fn-slot target))
     :bindings (group-by :fn-id (:input-binding target)) :by-id (index :input-binding)}))


(defn- recovered
  [{:keys [fns fields members by-id]} history original stamps-context list-uses occupied
   {:keys [id fn-id slot-id ref-fn-id value-present value] :as writer}]
  (let [input (:input-type-fn-id (fns fn-id))
        name (:name (fields slot-id))
        present (get members input)
        effective (get-in original [:binding-by-fn-slot [fn-id slot-id]])
        legacy (surface/surface-names fn-id original)
        row (by-id id)]
    (when (and (uuid? input) (contains? fns input) (string? name)
               (not-any? some? (map writer [:org-id :type-override-fn-id :resolver-fn-id :required :terminal :list-append :list-closed]))
               effective
               (not-any? #(= name (:name (fields (:slot-id %)))) present)
               (not (contains? (:accepted legacy) (keyword name)))
               (= [id fn-id [] [slot-id] (if value-present "value" "ref") ref-fn-id value]
                  (mapv row [:id :fn-id :scope-path :target-path :expression-kind :ref-fn-id :value])))
      (when-let [stamp (archived-writer-stamp stamps-context writer)]
        (when-let [physical (readers original fn-id effective)]
          (when (revisions/same-readers? history fn-id writer physical readers)
            (let [ports (into #{} (map (fn [{:keys [uses slot-id fn-id]}]
                                        (conj (scoped/replay-address list-uses [uses [slot-id]]) fn-id))) physical)]
              (when (every? (fn [[scope path reader]]
                              (and (= reader (:ref-fn-id (by-id (peek scope))))
                                   (not (occupied [fn-id scope path])))) ports)
                {:owner fn-id :writer id :stamp stamp :name name :inputs (set (:names legacy))
                 :position (inc (reduce max -1 (map :position present)))
                 :member {:id (ids/fn-slot-id input slot-id) :fn-id input :slot-id slot-id}
                 :reads (mapv (fn [[scope path _]]
                                {:id (migration/derived-id :archived-ordinary-lexical-reader id scope path)
                                 :fn-id fn-id :scope-path scope :target-path path :expression-kind "projection"
                                 :projection-scope-path [] :projection-path [slot-id] :value-present false})
                              (sort ports))}))))))))


(defn- version-id
  [stamp foreign id]
  (migration/derived-id :ordinary-capture-version foreign id (:id stamp)))


(defn projection-version
  "Stamp a projection with the generation of its original writer."
  [stamp row]
  (assoc (merge (select-keys stamp stamps) row)
         :input-binding-id (:id row) :id (version-id stamp :input-binding-id (:id row))))


(defn- install
  [plan claims]
  (let [stamped (fn [stamp foreign row]
                  (assoc (merge (select-keys stamp stamps) row) foreign (:id row)
                         :id (version-id stamp foreign (:id row))))
        additions (reduce
                    (fn [out entries]
                      (reduce (fn [result [offset {:keys [member position stamp reads]}]]
                                (let [member (assoc member :position (+ position offset))]
                                  (-> result
                                      (update :fn-slot conj member)
                                      (update :fn-slot-version conj (stamped stamp :fn-slot-id member))
                                      (update :input-binding into reads)
                                      (update :input-binding-version into (map (partial projection-version stamp) reads)))))
                              out (map-indexed vector (sort-by (comp :slot-id :member) entries))))
                    {:fn-slot [] :fn-slot-version [] :input-binding [] :input-binding-version []}
                    (vals (into (sorted-map) (group-by (comp :fn-id :member) claims))))
        claimed (set (map :writer claims))]
    (-> plan
        (update :additions #(merge-with into % additions))
        (update-in [:mapping :binding-origins] into
                   (map (fn [{:keys [fn-id scope-path target-path id]}] [[[fn-id scope-path] target-path] id]))
                   (:input-binding additions))
        (update :exceptions #(filterv (fn [{:keys [code id]}]
                                        (not (and (= :cross-reference-input code) (claimed id)))) %)))))


(defn- compilable?
  [target trusted [owner claims]]
  (try
    (let [prepared (compile/compile-stored (view/collect-frozen owner target) owner trusted)
          public (get-in prepared [:analysis :public-input])
          supplied (into #{} (map :address) (vals (:routes public)))
          inputs (into #{} (map :name) (get-in public [:root :fields]))]
      (and (= inputs (:inputs (first claims)))
           (not-any? #(supplied [[owner []] [(get-in % [:member :slot-id])]]) claims)))
    (catch clojure.lang.ExceptionInfo error
      (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
        false
        (throw error)))))


(defn- new-ids
  [{:keys [member reads stamp]}]
  (concat [[:fn-slot (:id member)]
           [:fn-slot-version (version-id stamp :fn-slot-id (:id member))]]
          (map (fn [row] [:input-binding (:id row)]) reads)
          (map (fn [row] [:input-binding-version (version-id stamp :input-binding-id (:id row))]) reads)))


(defn- independent-claims
  [source plan claims]
  (let [kinds [:fn-slot :fn-slot-version :input-binding :input-binding-version]
        existing (into #{} (for [kind kinds
                                 row (concat (source kind) (get-in plan [:additions kind])
                                             (get-in plan [:changes kind]))]
                             [kind (:id row)]))
        ids (frequencies (mapcat new-ids claims))
        ports (frequencies (map address (mapcat :reads claims)))
        names (frequencies (map (juxt (comp :fn-id :member) :name) claims))]
    (filterv (fn [claim]
               (and (= 1 (names [(get-in claim [:member :fn-id]) (:name claim)]))
                    (every? #(= 1 (ports (address %))) (:reads claim))
                    (every? #(and (= 1 (ids %)) (not (existing %))) (new-ids claim)))) claims)))


(defn replay
  "Install complete archived lexical projections for independent, compilable owners."
  [source plan history trusted]
  (let [issues (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        children (into #{} (mapcat :parent-ids) (:fn source))
        candidates (filter #(and (issues (:id %)) (not (children (:fn-id %)))
                                 (or (:value-present %) (uuid? (:ref-fn-id %)))) (:binding source))]
    (if (and (:graph history) (seq candidates))
      (let [target (index-target source plan)
            original ((:graph history) (:latest history))
            branch (get-in source [:branch 0 :id])
            provenance {:branch branch :writers (group-by :binding-id (:binding-version source))
                        :functions (group-by :fn-id (:fn-version source))}
            lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
            uses (scoped/list-uses source (:by-id target) lists branch)
            previous (set (map address (vals (:by-id target))))
            claims (into [] (keep (partial recovered target history original provenance uses previous)) candidates)]
        (loop [claims (independent-claims source plan claims)]
          (if (seq claims)
            (let [candidate (install plan claims)
                  frozen (index-target source candidate)
                  accepted (into #{} (comp (filter (partial compilable? frozen trusted)) (map key))
                                 (group-by :owner claims))
                  remaining (filterv #(accepted (:owner %)) claims)]
              (if (= (count remaining) (count claims))
                candidate
                (recur remaining)))
            plan)))
      plan)))
