(ns graphden.input.offline-route-assembly
  "Retain the original positional readers of the Reitit route data walk."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-html-page :as positional]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]))


(def ^:private router-walk (ids/fn-id "web.reitit" :_router-coerced-routes))
(def ^:private postwalk (ids/fn-id "core.collections" :postwalk))
(def ^:private update-keys-id (ids/fn-id "core.collections" :update-keys))
(def ^:private conditional (ids/fn-id "core.logic" :cond))


(defn- allocation
  [graph owner native]
  (when (= native (:id (lookups/root-fn owner (:fn-map graph) graph)))
    (let [field (ids/slot-id native :f)
          binding (get-in graph [:binding-by-fn-slot [owner field]])]
      (when (and (= (:id binding) (ids/binding-id owner field)) (uuid? (:ref-fn-id binding)))
        (select-keys binding [:id :fn-id :slot-id :ref-fn-id])))))


(defn- allocations
  [graph]
  (when-let [{callback :ref-fn-id :as outer} (allocation graph router-walk postwalk)]
    (when (= conditional (:id (lookups/root-fn callback (:fn-map graph) graph)))
      (let [field (ids/slot-id conditional :clauses)
            binding (get-in graph [:binding-by-fn-slot [callback field]])
            [inner & others] (keep #(when-let [owner (:ref-fn-id %)] (allocation graph owner update-keys-id))
                                   (get-in graph [:items-by-binding (:id binding)]))]
        (when (and inner (empty? others)) [inner outer])))))


(defn- context-index
  [target]
  (let [index #(into {} (map (juxt :id identity)) (target %))]
    {:fns (index :fn) :fields (index :slot) :members (group-by :fn-id (:fn-slot target))
     :bindings (group-by :fn-id (:input-binding target))}))


(defn- projection-rows
  [indexed trusted {:keys [writer primary targets readers]}]
  (let [root (:fn-id writer)
        before (:analysis (compile/analyze-stored (view/collect-frozen root indexed) root trusted))
        closure (get-in before [:closures [[root []] [(:slot-id writer)]]])
        addresses (set (map :target (:external-captures closure)))
        signature #(select-keys (get-in % [:scopes [] :signature]) [:return :effects])]
    (when (and (= :checked (:status before)) (= [:value] (:parameters closure))
               (= [{:target primary :value-path [] :parameter :value}] (:call-sites closure))
               (= (count targets) (count (:external-captures closure))) (= targets addresses)
               (every? (fn [[[[owner path] _] reader]]
                         (and (= root owner) (= reader (get-in before [:scopes path :fn-id])))) readers))
      (let [additions (mapv (fn [[[owner path] target]]
                              {:id (migration/derived-id :archived-router-walk-parameter (:id writer) path target)
                               :fn-id owner :scope-path path :target-path target
                               :expression-kind "projection" :value-present false
                               :projection-scope-path (second (first primary)) :projection-path (second primary)})
                            (sort addresses))
            updated (update-in indexed [:bindings root] into additions)
            after (:analysis (compile/compile-stored (view/collect-frozen root updated) root trusted))]
        (when (and (= (signature before) (signature after)) (= (:dependencies before) (:dependencies after)))
          additions)))))


(defn replay
  "Install the nested key conversion and outer route walk using their
   independently frozen, archived positional capture proofs."
  [source plan history trusted]
  (if-let [graph (when (:graph history) ((:graph history) (:latest history)))]
    (if-let [specs (seq (allocations graph))]
      (let [target (migration/target-snapshot source plan)
            emitted (into {} (map (juxt :id identity)) (:input-binding target))
            lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
            branch (get-in source [:branch 0 :id])
            uses (scoped/list-uses source emitted lists branch)]
        (loop [current plan, indexed (context-index target), [spec & rest] specs]
          (if spec
            (let [proof (positional/positional-receipt source history graph branch uses spec)
                  rows (when proof
                         (try (projection-rows indexed trusted proof)
                              (catch clojure.lang.ExceptionInfo error
                                (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                                  (throw error)))))
                  updated (if (seq rows) (positional/install-projections current target rows [(:stamp proof)]) current)]
              (if (= current updated)
                current
                (recur updated (update-in indexed [:bindings (:fn-id spec)] into rows) rest)))
            current)))
      plan)
    plan))
