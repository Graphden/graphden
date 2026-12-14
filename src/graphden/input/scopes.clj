(ns graphden.input.scopes
  "Derived reference-use graph. No declaration cloning or expression execution."
  (:require
    [graphden.input.context :as context]))


(defn- reference-entries
  [node]
  (->> (:bindings node) vals
       (filter #(or (= :ref (get-in % [:expression :kind]))
                    (get-in % [:expression :resolver-fn-id])))
       (sort-by (comp str :binding-id))))


(defn- overlays-by-use
  [rows]
  (reduce (fn [grouped row]
            (let [path (:scope-path row)]
              (update grouped (first path) (fnil conj []) (assoc row :scope-path (subvec path 1)))))
          {} rows))


(defn- validate-use-paths!
  [node entries]
  (let [by-id (into {} (map (juxt :binding-id identity)) entries)]
    (doseq [row (:scoped-rows node)]
      (let [entry (get by-id (first (:scope-path row)))]
        (when-not entry
          (context/reject! :unknown-reference-scope {:binding-id (:id row)}))
        (when (= :identity (get-in entry [:reference :mode]))
          (context/reject! :identity-reference-scope {:binding-id (:id row)}))))))


(defn analyze
  "analyze-node receives [target-fn-id [root-fn-id use-path] overlay-rows incoming-reference].
   The returned declared/remaining contracts remain per scope. Required
   addresses initially aggregate evaluated and callable uses. The capture pass
   partitions callable inputs next. Cycles reject under the graph DAG invariant;
   unresolved reference modes remain explicit incomplete coverage.
   Verified assembly paths can start independently bounded walks."
  [root-fn-id analyze-node & [partition-paths]]
  (let [nodes (volatile! {})
        edges (volatile! [])
        gaps (volatile! [])
        partitions (into {} (map #(vector % (volatile! 4096))) partition-paths)
        budget (volatile! 4096)]
    (letfn [(visit
              [target path overlays lineage incoming budget]
              (let [budget (get partitions path budget)]
                (when (or (neg? (vswap! budget dec)) (> (count path) 64))
                  (context/reject! :reference-analysis-budget {}))
                (let [scope [root-fn-id path]
                      node (analyze-node target scope overlays incoming)
                      entries (reference-entries node)]
                  (validate-use-paths! node entries)
                  (vswap! nodes assoc path (dissoc node :scoped-rows))
                  (let [overlays (overlays-by-use (:scoped-rows node))]
                    (doseq [{:keys [address binding-id expression reference] :as entry} entries]
                      (let [mode (:mode reference)
                            ref-id (or (:resolver-fn-id expression) (:fn-id expression))
                            child-path (conj path binding-id)
                            edge {:from address :to [root-fn-id child-path]
                                  :binding-id binding-id :target-fn-id ref-id :mode mode}]
                        (when-not (= :identity mode)
                          (vswap! edges conj edge))
                        (cond
                          (contains? #{:value :callable-producer :graph-callable :resolved-value} mode)
                          (if (contains? (conj lineage target) ref-id)
                            (context/reject! :reference-cycle {:address address :target-fn-id ref-id})
                            (visit ref-id child-path (get overlays binding-id [])
                                   (conj lineage target) entry budget))
                          (= :unresolved mode)
                          (vswap! gaps conj {:code :reference-mode-required :address address}))))))))]
      (visit root-fn-id [] [] #{} nil budget)
      (let [ordered (sort-by (comp (partial mapv str) key) @nodes)
            local-diagnostics (into []
                                    (comp (mapcat (comp :diagnostics val))
                                          (remove #(contains? #{:scoped-analysis-required
                                                                :reference-availability-required}
                                                              (:code %))))
                                    ordered)
            diagnostics (into local-diagnostics @gaps)
            complete? (empty? diagnostics)]
        {:fn-id root-fn-id :root-scope [root-fn-id []]
         :scopes @nodes :dependencies @edges
         :required-addresses (into [] (mapcat (comp :required-addresses val)) ordered)
         :diagnostics diagnostics :status (if complete? :checked :incomplete)
         :coverage {:recursive-availability (and (empty? @gaps)
                                                 (not-any? #(contains? #{:metadata-analysis-required :projection-analysis-required
                                                                         :resolver-analysis-required} (:code %))
                                                           diagnostics))
                    :type-checker (every? #(get-in % [:coverage :type-checker]) (vals @nodes))}}))))
