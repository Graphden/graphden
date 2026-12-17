(ns graphden.input.offline-mounted-inputs
  "Install shared public arguments together with the caller bindings they replace."
  (:require
    [graphden.input.callback-map :as callback]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-aliases :as public]
    [graphden.input.offline-reader-paths :refer [one prove!]]
    [graphden.input.offline-request-aliases :as request]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-shared-readers :as shared]
    [graphden.input.read-view :as view]
    [graphden.input.stored-route-scopes :as routes]
    [graphden.versioning.storage.input :as inputs]))


(defn forwarded
  "Use the projection identity checked when the enclosing callback is mounted."
  [{:keys [fn-id scope-path target-path] :as row}]
  (let [port (assoc row :id (migration/derived-id :forwarded-field fn-id scope-path (one target-path)))]
    (prove! (callback/generated-forwarding? port))
    port))


(defn- attach-claims
  [removed claims row]
  (let [[_ _ _ _ prior] (one (callback/entries row))]
    (prove! (and (not-any? removed (keys prior))
                 (every? (fn [[selection target]] (or (not (removed target)) (contains? claims selection))) prior)))
    (request/attach claims (callback/without-local-bindings row removed))))


(defn- install
  [source plan idx edits operations version-kind]
  (let [moves (mapcat :moves edits)
        drops (concat (mapcat :drop moves) (mapcat :drop edits))
        edited (concat (map (comp first :move) moves) drops)
        ids (set (map :id edited))]
    (prove! (and (= (count ids) (count edited)) (not-any? (comp ids :id) (:binding source))
                 (not-any? #(some ids (concat (:scope-path %) (:projection-scope-path %))) (vals (:by-id idx)))))
    (let [moved (reduce public/relocate (shared/prune plan drops) (map :move moves))
          added (changes/install source moved idx (mapcat :changes edits) (keys operations) version-kind)]
      (reduce (fn [p [handler claims]]
                (let [attach (partial attach-claims (set (map :id drops)) claims)]
                  (-> p
                      (update-in [:changes :fn] changes/revise :id handler attach)
                      (update-in [:changes :fn-version] changes/revise :fn-id handler attach))))
              (changes/install-labels source added idx (mapcat :labels edits))
              (mapcat :claims edits)))))


(defn- check-on-change
  "Reuse only successful checks inside one replay with fixed implementations.
   Compare all frozen dependencies and partitions, including literal kinds.
   Keep the last input per owner, never the compiled closure or its results."
  [check!]
  (let [checked (volatile! {})]
    (fn [id frozen]
      (let [snapshot (dissoc frozen :snapshot-id)
            previous (get @checked id)]
        (when-not (and (= previous snapshot) (migration/same-edn? previous snapshot))
          (check! id frozen)
          (vswap! checked assoc id snapshot))))))


(defn- check-labels!
  [owners labels id analysis]
  (prove! (and (= :checked (:status analysis))
               (or (not (owners id))
                   (= (if (map? labels) (labels id) labels)
                      (mapv :name (get-in analysis [:public-input :root :fields])))))))


(defn- restore
  [source plan {:keys [births graph latest cuts]} original trusted {:keys [operations labels observe-at version-kind partitions companions verify-analysis prepare collect callbacks]}]
  (let [idx (ordinary/index-target source plan)
        owners (merge operations companions)
        declarations (merge owners callbacks)
        birth (one (set (map births (keys declarations))))
        uses (scoped/list-uses source (:by-id idx) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                               (get-in source [:branch 0 :id]))
        observe (fn [t cut] (observe-at t (graph cut) uses original trusted))
        edits (observe idx latest)
        candidate (install source plan idx edits declarations version-kind)
        before (revisions/structured-target-at source plan)
        after (revisions/structured-target-at source candidate)
        check! (when-not (or collect prepare verify-analysis (seq callbacks))
                 (check-on-change
                   (fn [id frozen]
                     (check-labels! owners labels id (:analysis (compile/compile-stored frozen id trusted))))))]
    (prove! (contains? cuts birth))
    (doseq [cut (subseq cuts >= birth)]
      (let [current (ordinary/index-target (after cut) {})
            storage (assoc current :bindings (:by-id current))]
        (prove! (= edits (observe (ordinary/index-target (before cut) {}) cut)))
        (doseq [row (concat (mapcat :labels edits) (mapcat :rows (mapcat :changes edits)) (map (comp second :move) (mapcat :moves edits)))]
          (let [stored (get-in current [:by-id (:id row)])]
            (prove! (= row (select-keys stored (keys row))))
            (inputs/validate-row! storage stored)))
        (doseq [id (distinct (concat (keys owners) (mapcat :callers edits)
                                     (for [[handler _] (mapcat :claims edits)]
                                       (second (one (callback/entries (get-in current [:fns handler])))))))]
          (let [context ((or collect view/collect-frozen) id current)
                parts (when partitions (partitions id context))
                prepared (when prepare (prepare context id trusted))
                frozen (cond-> (or (:context prepared) context) parts (assoc ::routes/partitions parts))]
            (if check!
              (check! id frozen)
              (let [a (:analysis (compile/compile-stored frozen id (or (:trusted prepared) trusted)))]
                (doseq [[callback-id params] callbacks]
                  (prove! (= params (one (for [[[_ via] _ :as address] (keys (:closures a))
                                                :when (= callback-id (get-in a [:scopes via :bindings address :expression :fn-id]))]
                                            (get-in a [:closures address :parameters]))))))
                (when verify-analysis (verify-analysis current (graph cut) uses original id a))
                (check-labels! owners labels id a)))))))
    (update candidate :exceptions #(filterv (fn [{:keys [code id]}]
                                              (not (and (= code :rename-projection-required) (operations id)))) %))))


(defn replay
  "Move equivalent callers onto shared inputs and verify the resulting graph at each archived cut."
  [source plan history original trusted {:keys [operations] :as family}]
  (let [pending (set (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan)))]
    (if (and (:graph history) (= 1 (count (:branch source))) (every? pending (keys operations)))
      (try (restore source plan history original trusted family)
           (catch clojure.lang.ExceptionInfo error
             (if (contains? #{"graphden.input.offline-reader-paths" "graphden.input.source-env-routes"
                              "input" "types" "compile"} (some-> error ex-data :type namespace))
               plan
               (throw error))))
      plan)))
