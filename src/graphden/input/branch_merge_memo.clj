(ns graphden.input.branch-merge-memo
  "Keep the archived merge's post-commit operations on their request cells."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.scoped-program-memo :as scoped]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]))


(def ^:private route (ids/fn-id "app.routes" :api-branch-merge))
(def ^:private method (ids/fn-id "app.branches" :merge-branch-handler))
(def ^:private source-branch (ids/fn-id "app.branches" :_source-branch))
(def ^:private clear (ids/fn-id "app.branches" :_set-branch-review-state))
(def ^:private setter (ids/fn-id "app.branches" :set-review-state!))
(def ^:private skipped (ids/fn-id "app.branches" :_merge-skipped-facts))


(def ^:private operations
  {(ids/fn-id "app.branches" :_merge-clear-review-state) clear
   (ids/fn-id "app.branches" :_merge-skipped-rows) skipped})


(def ^:private indirect
  #{(ids/fn-id "core.system" :call) (ids/fn-id "core.system" :invoke)})


(defn- clearing?
  [analysis {:keys [expressions scopes]} scope]
  (let [if-id (ids/fn-id "core.logic" :if)
        state-path [(ids/slot-id clear :state)]
        state [scope state-path]
        node (get-in analysis [:scopes (second scope)])
        native (:signature-source node)
        nullable-text [:union :null :text]]
    (when (and (some #{setter} (:declaration-order node))
               (= {:branch-id [(ids/slot-id setter :branch-id)] :state state-path} (:argument-paths native))
               (= (select-keys native [:root-entry :base-fn-id :argument-paths])
                  (select-keys (scopes scope) [:root-entry :base-fn-id :argument-paths]))
               (domain/native-source? (assoc-in native [:argument-paths :branch-id] [(ids/slot-id clear :branch-id)])
                                      clear {:branch-id :uuid :state nullable-text} nullable-text #{:db}))
      (when-let [condition (domain/value-scope analysis expressions state)]
        (when (domain/native? analysis scopes condition if-id '{:test :any :then a :else b} '[:union a b] #{})
          (let [port (fn [key] [condition [(ids/slot-id if-id key)]])
                literal (fn [address] (select-keys (expressions address) [:op :value]))]
            (and (= {:op :literal :value nil} (literal (port :else)))
                 (loop [address (port :test) seen #{}]
                   (when (and address (not (seen address)))
                     (let [{:keys [op source]} (expressions address)]
                       (if (= :read op)
                         (recur source (conj seen address))
                         (= {:op :literal :value nil} (literal address)))))))))))))


(defn- approved?
  [analysis {:keys [scopes] :as plan} operation local]
  (let [[scope & other :as db] (filter #(= #{:db} (get-in scopes [% :root-entry :effects])) local)
        nullable-text [:union :null :text]]
    (and scope (empty? other)
         (not-any? #(indirect (get-in scopes [% :base-fn-id])) local)
         (every? #(= #{} (get-in scopes [% :root-entry :effects])) (remove (set db) local))
         (if (= operation clear)
           (clearing? analysis plan scope)
           (domain/native? analysis scopes scope skipped {:source-branch-id :uuid} [:list {:id :uuid :name nullable-text}] #{:db})))))


(defn operations-for-request
  "Share the original clear outcome and audit read only across equal checked copies."
  [{:keys [closures expressions] :as plan} analysis]
  (when (and (= route (:fn-id analysis)) (owned/owned-fn-id? route) (owned/owned-fn-id? method))
    (let [[request & extra]
          (keep (fn [[creator {:keys [scope parameters raw-envelope-parameters call-sites]}]]
                  (let [[{:keys [name address value-path]} & others] call-sites]
                    (when (and (= [:closure method scope] ((juxt :op :target-id :scope) (expressions creator)))
                               (= [:arg] parameters) (= [:request :default] raw-envelope-parameters)
                               (empty? others) (= :arg name) (empty? value-path) (= scope (first address))
                               (= [:supplied [:map :any :any]] ((juxt :op :type) (expressions address))))
                      address))) closures)]
      (when (and request (empty? extra))
        (let [calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
              creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
              [branch & other] (keep (fn [[address expr]]
                                       (let [path (second (first address))]
                                         (when (and (seq path) (= [:invoke source-branch] ((juxt :op :target-id) expr))
                                                    (= (second (first request)) (pop path)))
                                           address))) calls)
              targets (group-by (comp :target-id val)
                                (filter (fn [[_ {:keys [op target-id]}]] (and (= :invoke op) (operations target-id))) calls))]
          (when (and branch (empty? other))
            (into {} (mapcat (fn [[target edges]]
                               (let [scopes (mapv (comp :scope val) edges)
                                     programs (mapv #(scoped/program analysis plan % #{request branch} creators
                                                                     (partial approved? analysis plan (operations target))) scopes)]
                                 (when (and (next programs) (every? some? programs) (apply = programs))
                                   (let [entity-id (Object.)]
                                     (map (fn [scope] [scope [request entity-id]]) scopes))))) targets))))))))
