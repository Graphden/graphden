(ns graphden.input.offline-run-effects
  "Keep the archived effect-set conversion explicit at checked list inputs."
  (:require
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]))


(def ^:private vectorize (ids/fn-id "core.collections" :vec))
(def ^:private coll (ids/slot-id vectorize :coll))
(def ^:private elements (ids/fn-id "core.collections" :concat-operand))
(def ^:private value (ids/slot-id elements :value))
(def ^:private effects-type (migration/derived-id :archived-run-effect-list elements))
(def ^:private lookup (ids/fn-id "core.collections" :get))
(def ^:private sort-id (ids/fn-id "core.collections" :sort))
(def ^:private rich-type (ids/fn-id "web.crud" :rich-type-of-id))


(defn- effect-reader
  [graph owner]
  (let [binding (fn [id path] (get-in graph [:binding-by-fn-slot [id path]]))
        sort-input (binding owner (ids/slot-id sort-id :coll))
        vec-id (:ref-fn-id sort-input)
        operand (binding vec-id coll)
        get-id (:ref-fn-id operand)
        effect-key (binding get-id (ids/slot-id lookup :key))
        default (binding get-id (ids/slot-id lookup :default))
        registry (binding get-id (ids/slot-id lookup :coll))
        parent #(get-in graph [:fn-map % :parent-ids])]
    (when (and (= [sort-id] (parent owner)) (= [vectorize] (parent vec-id))
               (= [lookup] (parent get-id)) (= [rich-type] (parent (:ref-fn-id registry)))
               (= [true :effects] ((juxt :value-present :value) effect-key))
               (= [true []] ((juxt :value-present :value) default))
               (every? (fn [row]
                         (and (uuid? (:id row))
                              (not-any? row [:org-id :type-override-fn-id :resolver-fn-id :required :terminal
                                             :list-append :list-closed])))
                       [sort-input operand effect-key default registry]))
      [sort-input operand effect-key default registry])))


(defn- claim
  [history provenance native-rows versions owner]
  (let [read-at #(effect-reader ((:graph history) %) owner)
        edges (read-at (:latest history))
        [_ {:keys [id fn-id ref-fn-id] :as operand}] edges
        stamp (ordinary/archived-writer-stamp provenance operand)
        emitted (native-rows id)
        same-edge? #(= [fn-id [] [coll] "ref" ref-fn-id]
                       ((juxt :fn-id :scope-path :target-path :expression-kind :ref-fn-id) %))]
    (when (and stamp (= 1 (count (versions id))) (same-edge? emitted) (every? same-edge? (versions id))
               (every? #(ordinary/archived-writer-stamp provenance %) edges)
               (every? #(migration/same-edn? edges (read-at %))
                       (subseq (:cuts history) >= (get-in history [:births owner]) < (:latest history))))
      (let [child (assoc emitted :id (migration/derived-id :archived-run-effect-elements id)
                         :scope-path [id] :target-path [value])]
        {:owner owner :id id :child child :stamp stamp}))))


(defn- insert-adapters
  [source plan claims]
  (let [children (into {} (map (juxt :id :child)) claims)
        address (juxt (juxt :fn-id :scope-path) :target-path)
        move-scope (fn [scope]
                     (if (some children scope)
                       (into [] (mapcat #(if-let [child (children %)] [% (:id child)] [%])) scope)
                       scope))
        rewrite (fn [binding-id row]
                  (cond-> row
                    (:scope-path row) (update :scope-path move-scope)
                    (:projection-scope-path row) (update :projection-scope-path move-scope)
                    (children (binding-id row)) (assoc :ref-fn-id elements :type-override-fn-id effects-type)))
        origins (get-in plan [:mapping :binding-origins])
        rows (into (mapv (partial rewrite :id) (get-in plan [:additions :input-binding])) (vals children))
        versions (into (mapv (partial rewrite :input-binding-id) (get-in plan [:additions :input-binding-version]))
                       (map (fn [{:keys [stamp child]}]
                              (ordinary/projection-version stamp (dissoc child :org-id :kind)))) claims)
        added (map :id (vals children))
        existing (set (map :id (:input-binding source)))
        type-row {:id effects-type :parent-ids [] :element-fn-id (ids/primitive-fn-id :keyword)}
        birth (:stamp (apply min-key (comp :change-revision :stamp) claims))
        type-version (merge (dissoc type-row :parent-ids)
                            (select-keys birth [:branch-id :change-id :change-revision :created-at :author-id :author-label])
                            {:id (migration/derived-id :archived-run-effect-list-version effects-type (:id birth))
                             :fn-id effects-type})]
    (when (and (not-any? existing added)
               (not-any? #(= effects-type (:id %)) (concat (:fn source) (get-in plan [:additions :fn])))
               (= (count rows) (count (set (map address rows))) (count (set (map :id rows))))
               (= (count versions) (count (set (map :id versions)))))
      (-> plan
          (update-in [:additions :fn] into [type-row])
          (update-in [:additions :fn-version] into [type-version])
          (assoc-in [:additions :input-binding] rows)
          (assoc-in [:additions :input-binding-version] versions)
          (assoc-in [:mapping :binding-origins]
                    (into (into {} (map (fn [[[[owner scope] path] id]] [[[owner (move-scope scope)] path] id])) origins)
                          (map (juxt address :id)) (vals children)))))))


(defn replay
  "Materialize effect sequences before reading them through native vec."
  [source plan history trusted]
  (let [owners (mapv (partial ids/fn-id "app.editor") [:_xp-effects :_pvg-it-effects])
        provenance {:branch (get-in source [:branch 0 :id])
                    :writers (group-by :binding-id (:binding-version source))
                    :functions (group-by :fn-id (:fn-version source))}
        native-rows (into {} (map (juxt :id identity)) (get-in plan [:additions :input-binding]))
        versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))]
    (or (when (and (:graph history) (contains? trusted elements))
          (let [claims (into [] (keep (partial claim history provenance native-rows versions)) owners)]
            (when (seq claims)
              (when-let [candidate (insert-adapters source plan claims)]
                (let [target (migration/target-snapshot source candidate)
                      index #(into {} (map (juxt :id identity)) (target %))
                      context {:fns (index :fn) :fields (index :slot) :members (group-by :fn-id (:fn-slot target))
                               :bindings (group-by :fn-id (:input-binding target))}]
                  (try
                    (doseq [{:keys [owner]} claims]
                      (compile/compile-stored (view/collect-frozen owner context) owner trusted))
                    candidate
                    (catch clojure.lang.ExceptionInfo error
                      (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                        (throw error)))))))))
        plan)))
