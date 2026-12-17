(ns graphden.input.offline-request-aliases
  "Share a typed request across a family while preserving each mounted selector."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.callback-map :as callback]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-verified-aliases :as aliases]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.versioning.storage.input :as inputs]))


(defn- proposal
  [idx graph uses family member]
  (let [{:keys [fn-id slot-id]} member
        field (get-in idx [:fields slot-id])
        readers (fn [id]
                  (prove! (and (= #{member} (aliases/aliases graph id))
                               (= {:names [:request] :accepted #{:request}} (surface/surface-names id graph))
                               (= slot-id (paths/slot idx id "request"))))
                  (let [sites (:readers (routes/supplied-reader-ownership graph id :request))]
                    (prove! (and (seq sites) (every? #(and (seq (:uses %)) (empty? (:callbacks %)) (nil? (:item-id %))
                                                           (= "request" (get-in idx [:fields (:slot-id %) :name]))) sites)))
                    (set (map #(scoped/replay-address uses [(:uses %) [(:slot-id %)]]) sites))))
        sites (one (set (map readers family)))]
    (prove! (and (= "request" (:name field)) (some #(= [(:source-slot-id field)] (second %)) sites)))
    (mapv (fn [[via target :as address]]
            (assoc (paths/project fn-id slot-id address)
                   :id (migration/derived-id :forwarded-field fn-id via (one target))))
          (sort sites))))


(defn- replacements
  "A callback may override a restored read only with its original ordered
   request lookup. Match the complete suffix below the actual family edge."
  [idx family rows]
  (let [ports (into {} (map (juxt (juxt :scope-path :target-path) :id)) rows)
        edges (set (keep #(when (family (:ref-fn-id %)) (:id %)) (vals (:by-id idx))))
        matches (for [{:keys [scope-path target-path] :as row} (vals (:by-id idx))
                      [n edge] (map-indexed vector scope-path)
                      :when (edges edge)
                      :let [projection (ports [(subvec scope-path (inc n)) target-path])]
                      :when projection]
                  [row projection])]
    (prove! (seq matches))
    (into {}
          (for [[owner pairs] (group-by (comp :fn-id first) matches)
                :let [declaration (get-in idx [:fns owner])
                      [_ _ _ locals prior] (one (callback/entries declaration))
                      choices (into {} (map #(vector (parse-uuid (first %)) (subvec % 1))) (get-in declaration [:constraint 2]))
                      mapped (into {} (map (fn [[r dest]] [(:id r) dest])) pairs)]]
            (do
              (prove! (and (callback/packed? declaration) (= (count pairs) (count mapped))
                           (every? (fn [[{:keys [id ref-fn-id scope-path target-path]} dest]]
                                     (and (locals id) (= dest (get prior id dest))
                                          (= ref-fn-id callback/selector-id)
                                          (= id (migration/derived-id :callback-envelope-lookup owner scope-path target-path))
                                          (= [["keyword" "request"] ["uuid" (str (one target-path))] nil] (choices id))))
                                   pairs)))
              [owner mapped])))))


(defn attach
  "Add exact callback claims and verify that the declaration retained them."
  [claims row]
  (let [result (callback/with-forwarding-claims row claims)
        [_ _ _ _ forwarding] (one (callback/entries result))]
    (prove! (= claims (select-keys forwarding (keys claims))))
    result))


(defn- restore
  [source plan {:keys [births latest graph cuts]} original trusted idx family member]
  (let [owner (:fn-id member)
        birth (one (set (map births family)))
        uses (scoped/list-uses source (:by-id idx) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                               (get-in source [:branch 0 :id]))
        observe (fn [index cut] (original #(proposal index (graph cut) uses family member)))
        rows (observe idx latest)
        claims (replacements idx family rows)
        candidate (reduce-kv (fn [p id forwarding]
                               (-> p
                                   (update-in [:changes :fn] changes/revise :id id (partial attach forwarding))
                                   (update-in [:changes :fn-version] changes/revise :fn-id id (partial attach forwarding))))
                             (changes/install source plan idx [{:rows rows}] [owner] :request-alias-version) claims)
        before (revisions/structured-target-at source plan)
        after (revisions/structured-target-at source candidate)]
    (prove! (and (contains? cuts birth) (every? #(= birth (births %)) (keys claims))))
    (doseq [cut (subseq cuts >= birth)]
      (let [prior (ordinary/index-target (before cut) {})
            current (ordinary/index-target (after cut) {})]
        (prove! (= rows (observe prior cut)))
        (prove! (= claims (replacements prior family rows)))
        (doseq [row rows]
          (let [stored (get-in current [:by-id (:id row)])]
            (prove! (= row (select-keys stored (keys row))))
            (inputs/validate-row! (assoc current :bindings (:by-id current)) stored)))
        (doseq [id family]
          (let [a (:analysis (compile/compile-stored (view/collect-frozen id current) id trusted))
                links (into {} (map (juxt :from :source)) (:projections a))
                address [[id []] [(:slot-id member)]]]
            (prove! (and (= :checked (:status a))
                         (= [:request] (mapv :name (get-in a [:public-input :root :fields])))
                         (= address (get-in a [:public-input :routes [:request] :address]))
                         (every? #(= address (links [[id (:scope-path %)] (:target-path %)])) rows)))))))
    (-> candidate
        (update-in [:mapping :proved-rename-memberships] (fnil conj #{}) (:id member))
        (update :exceptions #(filterv (fn [{:keys [code id]}]
                                        (not (and (= :rename-projection-required code) (family id)))) %)))))


(defn replay
  [source plan {:keys [graph latest] :as history} original trusted]
  (let [pending (set (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan)))]
    (if (and (seq pending) graph (= 1 (count (:branch source))))
      (let [g (graph latest)
            idx (ordinary/index-target source plan)
            children (:children-by-fn g)]
        (reduce (fn [p owner]
                  (let [family (conj (set (children owner)) owner)
                        [member & others] (seq (aliases/aliases g owner))]
                    (if (and (seq (children owner)) (every? pending family)
                             (every? #(and (empty? (children %)) (= [owner] (get-in g [:fn-map % :parent-ids])))
                                     (disj family owner))
                             (= owner (:fn-id member)) (empty? others)
                             (= "request" (get-in idx [:fields (:slot-id member) :name])))
                      (try (restore source p history original trusted idx family member)
                           (catch clojure.lang.ExceptionInfo error
                             (if (contains? #{"graphden.input.offline-reader-paths" "graphden.input.source-env-routes"
                                              "input" "types" "compile"} (some-> error ex-data :type namespace))
                               p
                               (throw error))))
                      p)))
                plan (sort pending)))
      plan)))
