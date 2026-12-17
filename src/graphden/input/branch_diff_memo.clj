(ns graphden.input.branch-diff-memo
  "Keep repeated stock compare reads on their original request frame."
  (:refer-clojure :exclude [selector])
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.variables :as variables]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]))


(def ^:private route (ids/fn-id "app.routes" :api-branch-diff-view))
(def ^:private method (ids/fn-id "app.branches" :diff-view-handler))
(def ^:private query (ids/fn-id "app.branches" :_diff-view-input))
(def ^:private arguments {:source-branch-id :uuid :target-branch-id :uuid})
(def ^:private selector (ids/fn-id "core.collections" :_callback-envelope-value))


(def ^:private comparisons
  #{selector (ids/fn-id "core.logic" :assert-some) (ids/fn-id "core.collections" :get)})


(defn- inside?
  [[root prefix] [owner scope]]
  (and (= owner root) (<= (count prefix) (count scope)) (= prefix (subvec scope 0 (count prefix)))))


(defn- argument-program
  [analysis {:keys [expressions scopes value-obligations container-obligations closures]} inputs request address]
  (let [root (first request)
        depth (inc (count (second root)))]
    (letfn [(visit
              [address budget]
              (when (pos? budget)
                (let [[scope field] address
                      {:keys [op type value source nil-when-absent? resolver-call? presence-source]} (expressions address)
                      bound (get-in analysis [:scopes (second scope) :bindings address])
                      signature (fn [type] (variables/canonical-value-binders type))
                      checks [(signature type) (mapv signature (get value-obligations address))
                              (get container-obligations address)]
                      recur-at #(visit % (dec budget))]
                  (when (and op (inside? root scope))
                    (cond
                      (= request address) [:request checks]
                      (<= (count (second scope)) depth)
                      [:shared-cell address checks]
                      (= :literal op) [:literal value checks]
                      (= :read op) (when (and (nil? presence-source)
                                              (or (inputs [address source :dependency-input (peek (second scope))])
                                                  (and (= [:projection source] ((juxt :mode :source) (:reference bound)))
                                                       (= {:kind :projection :scope (first source) :path (second source)} (:expression bound)))))
                                     (when-let [input (recur-at source)]
                                       [:read field nil-when-absent? checks input]))
                      (and (= :invoke op) (not resolver-call?))
                      (when-let [child (domain/value-scope analysis expressions address)]
                        (let [{:keys [root-entry argument-paths impl]} (scopes child)
                              {:keys [fn-id args return]} root-entry
                              inputs (update-vals argument-paths #(recur-at [child %]))]
                          (when (and (comparisons fn-id) (not (closures address))
                                     (domain/native? analysis scopes child fn-id args return #{})
                                     (every? some? (vals inputs)))
                            [:invoke checks root-entry impl inputs]))))))))]
      (visit address 24))))


(defn reads
  "Map equivalent native reads to one runtime key without forcing arguments."
  [{:keys [closures expressions scopes] :as plan} analysis]
  (when (and (= route (:fn-id analysis)) (owned/owned-fn-id? route) (owned/owned-fn-id? method))
    (let [[request & other]
          (keep (fn [[creator {:keys [scope parameters raw-envelope-parameters call-sites]}]]
                  (let [[{:keys [name address value-path]} & others] call-sites]
                    (when (and (= [:closure method scope] ((juxt :op :target-id :scope) (expressions creator)))
                               (= [:arg] parameters) (= [:branch-row :request :default] raw-envelope-parameters)
                               (empty? others) (= :arg name) (empty? value-path) (= scope (first address))
                               (= [:supplied [:map :any :any]] ((juxt :op :type) (expressions address))))
                      address))) closures)]
      (when (and request (empty? other))
        (let [inputs (into #{} (map (juxt :from :source :role :via)) (:input-routes analysis))
              candidates (keep (fn [[scope {:keys [argument-paths root-entry impl]}]]
                                 (when (and (inside? (first request) scope)
                                            (domain/native? analysis scopes scope query arguments (:return root-entry) #{:db}))
                                   (let [programs (update-vals argument-paths #(argument-program analysis plan inputs request [scope %]))]
                                     (when (every? some? (vals programs))
                                       [[root-entry impl programs] scope])))) scopes)]
          (into {} (mapcat (fn [[_ pairs]]
                             (when (next pairs)
                               (let [entity-id (Object.)]
                                 (map (fn [[_ scope]] [scope [request entity-id]]) pairs)))))
                (group-by first candidates)))))))
