(ns graphden.input.offline-rendered-values
  "Specialize the closed uses of the archived rendered-value template.
   Its unbound invocation renders empty text. Each descendant supplies
   one literal to the same four guarded readers."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.util.ns-path :as ns-path]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private template #uuid "58fa25c0-803d-52d6-a9d8-e8f7f576e4a3")
(def ^:private renderer (ids/fn-id "app.reprs" :render-value-repr))
(def ^:private value-field #uuid "797982bc-b71d-537f-a903-c964a95f46ef")
(def ^:private type-call #uuid "436e705b-c296-544b-940e-1d58ca3da4c4")


(def ^:private path
  [#uuid "6edbc886-edae-52ee-a6d4-6fe2ad1bfd88" #uuid "05a0bee4-fed5-5eb6-9c82-77a70da9e237"
   #uuid "3579cab7-9226-595a-9688-efbb4e789063" #uuid "1d85052f-9b59-57fd-baf4-01d4fdd8ba62"
   #uuid "c0173fba-ad30-526a-ba66-ca04dd64321a" #uuid "3879ec0c-956f-5d85-8809-41a9aa8eb36c"])


(defn- prove!
  [ok]
  (when-not ok (throw (ex-info "Unverified rendered value" {:type ::unsupported}))))


(defn- private-id
  [id]
  (migration/derived-id :rendered-value id))


(defn- program-fingerprint
  "Namespace IDs are allocated at boot. Pin qualified names here while
   preserving physical IDs in the archive and in all emitted rows."
  [source program]
  (let [paths (ns-path/path-map (:ns source) "<missing>")
        qualify (fn [row] (update row :namespace-id paths))]
    (migration/fingerprint (update program :fn #(mapv qualify %)))))


(defn- children
  [source]
  (let [rows (filterv #(some #{template} (:parent-ids %)) (:fn source))
        ids (set (map :id rows))]
    (prove! (and (= 5 (count rows))
                 (every? #(and (= [template] (:parent-ids %)) (nil? (:org-id %)) (nil? (:input-type-fn-id %))
                               (re-matches #"_anon-[0-9a-f]{16}" (or (:name %) ""))) rows)
                 (not-any? #(some ids (:parent-ids %)) (:fn source))
                 (= "1ef78ae63e8c42c554a28e09158324b2fb92057cdb0e40c42b06865dc2ad6599"
                    (program-fingerprint source {:fn rows :binding (filter (comp ids :fn-id) (:binding source))}))))
    (into {} (map (juxt :id identity)) rows)))


(defn verified-parents
  "Permit only the closed literal children to inherit the private copy.
   Recheck both the original and the changed rows on apply and restore."
  [source plan]
  (when-let [receipt (get-in plan [:mapping :rendered-values])]
    (let [rows (children source)
          changed (group-by :id (get-in plan [:changes :fn]))
          parent (private-id template)]
      (prove! (= receipt (vec (sort (keys rows)))))
      (doseq [[id row] rows]
        (prove! (= [(assoc row :parent-ids [parent] :input-type-fn-id (migration/derived-id :input-type id))]
                   (changed id))))
      (set (keys rows)))))


(defn- one
  [xs]
  (prove! (= 1 (count xs)))
  (first xs))


(defn- clean
  [row]
  (dissoc row :author-id :author-label))


(defn- copied-bindings
  [bindings]
  (let [ids (set (map :id bindings))
        relay (migration/derived-id :rendered-type type-call)
        guard (ids/fn-id "core.logic" :assert-some)
        remap (fn [xs]
                (into [] (mapcat #(cond (= type-call %) [(private-id %) relay]
                                        (ids %) [(private-id %)]
                                        :else [%])) xs))
        copy (fn [{:keys [id fn-id ref-fn-id scope-path projection-scope-path] :as row}]
               (let [base (cond-> (assoc row :id (private-id id) :fn-id (private-id fn-id))
                            (some #{id} path) (assoc :ref-fn-id (private-id ref-fn-id))
                            (seq scope-path) (update :scope-path remap)
                            (seq projection-scope-path) (update :projection-scope-path remap)
                            (and (nil? (:expression-kind row)) (= #uuid "42c84213-5f56-5ee1-b1fa-28f54e683833" fn-id)) (assoc :expression-kind "projection"))]
                 (if (= id type-call)
                   ;; Only the true branch of the original type-presence test
                   ;; reaches this second evaluation of the same expression.
                   [[id (assoc base :ref-fn-id guard)]
                    [id (assoc base :id relay :scope-path [(:id base)] :target-path [(ids/slot-id guard :value)])]]
                   [[id base]])))]
    (into [[(first path) {:id (migration/derived-id :unbound-render template)
                          :fn-id template :scope-path [(first path) (private-id (second path))]
                          :target-path [value-field] :expression-kind "value" :value-present true :value nil}]]
          (mapcat copy) bindings)))


(defn- address
  [row]
  [[(:fn-id row) (:scope-path row)] (:target-path row)])


(defn- install
  [source plan target writers born]
  (let [line (mapv #(get-in target [:by-id % :ref-fn-id]) path)
        originals (into [template renderer] line)
        functions (mapv #(clean (get-in target [:fns %])) originals)
        bindings (mapv clean (mapcat (:bindings target) originals))
        ;; Pin the actual guarded program, including the three deferred
        ;; type-expr annotations. Never promote arbitrary annotations.
        _ (prove! (= "ef3d5ed1b24bbbf7fd0568fc693586e1dfb4d7e0d9443a8d84ef227b59964568"
                     (program-fingerprint source {:fn functions :input-binding bindings})))
        stamps (group-by :fn-id (get-in plan [:changes :fn-version]))
        versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
        stamp (fn [xs] (let [v (one xs)] (prove! (= born (:change-revision v))) v))
        clones (mapv (fn [row]
                       (-> row (assoc :name nil :anonymous-hash nil)
                           (update :id private-id)
                           (update :parent-ids (partial mapv #(if (= renderer %) (private-id %) %))))) functions)
        fn-versions (mapv (fn [id]
                            (-> (stamp (stamps id)) (update :id private-id)
                                (assoc :name nil :fn-id (private-id id)))) originals)
        pairs (copied-bindings (mapv #(dissoc % :org-id) bindings))
        edges (mapv second pairs)
        edge-versions (mapv (fn [[id row]] (ordinary/projection-version (stamp (versions id)) row)) pairs)
        ids (set (map :id writers))
        owners (set (map :fn-id writers))
        via (mapv private-id (take 2 path))
        rewrite (fn [k row]
                  (cond (= (first path) (k row)) (assoc row :ref-fn-id (private-id (first line)))
                        (ids (k row)) (assoc row :scope-path via :target-path [value-field])
                        :else row))
        new-rows (concat edges (map #(rewrite :id %) writers))
        origins (into {} (map (juxt address :id)) new-rows)
        remove? #(and (= :cross-reference-input (:code %)) (ids (:id %)))]
    (prove! (and (= ids (set (map :id (filter remove? (:exceptions plan)))))
                 (= (count new-rows) (count origins))
                 (not-any? #(contains? (get-in plan [:mapping :binding-origins]) %) (keys origins))
                 (not-any? (:fns target) (map :id clones))
                 (not-any? (:by-id target) (map :id edges))))
    (-> plan
        (update-in [:changes :fn] (partial mapv #(cond-> % (owners (:id %)) (assoc :parent-ids [(private-id template)]))))
        (update-in [:additions :fn] into clones)
        (update-in [:additions :fn-version] into fn-versions)
        (update-in [:additions :input-binding] #(into (mapv (partial rewrite :id) %) edges))
        (update-in [:additions :input-binding-version] #(into (mapv (partial rewrite :input-binding-id) %) edge-versions))
        (update-in [:mapping :binding-origins] #(merge (apply dissoc % (map address writers)) origins))
        (assoc-in [:mapping :rendered-values] (vec (sort owners)))
        (update :exceptions #(into [] (remove remove?) %)))))


(defn- check-writer!
  [graph current {:keys [fn-id target-path id]}]
  (let [row (get-in graph [:binding-by-fn-slot [fn-id (first target-path)]])
        trace (routes/literal-reader-index graph fn-id row)
        readers (mapcat val (:readers-by-origin trace))]
    (prove! (and (= id (:id row)) (:complete? trace)
                 (= 4 (count (set readers)))
                 (every? #(= (take 2 path) (take 2 (:uses %))) readers)
                 (= [template] (get-in graph [:fn-map fn-id :parent-ids]))
                 (migration/same-edn? (:value row) (get-in current [:by-id id :value]))))))


(defn- recover
  [source plan {:keys [births latest cuts graph]} with-original trusted]
  (let [ids (vec (sort (keys (children source))))
        born (births template)
        before (ordinary/index-target ((revisions/structured-target-at source plan) latest) {})
        writers (mapv #(one (get-in before [:bindings %])) ids)
        candidate (install source plan before writers born)
        at (revisions/structured-target-at source candidate)]
    (prove! (and (= 1 (count (:branch source))) (contains? cuts born) (every? #(= born (births %)) ids)
                 (= (set ids) (verified-parents source candidate))))
    (doseq [cut (subseq cuts >= born)]
      (let [old (graph cut)
            current (ordinary/index-target (at cut) {})
            storage (assoc current :bindings (:by-id current))]
        (with-original #(doseq [writer writers] (check-writer! old current writer)))
        (doseq [id (conj ids template)]
          (let [surface (with-original #(surface/surface-names id old))
                frozen (view/collect-frozen id current)
                analysis (:analysis (compile/compile-stored frozen id trusted))]
            (doseq [row (vals (:bindings frozen))] (inputs/validate-row! storage row))
            (prove! (and (= :checked (:status analysis))
                         (empty? (:accepted surface)) (= [] (:names surface))
                         (empty? (get-in analysis [:public-input :root :fields]))))))))
    candidate))


(defn replay
  "Install all closed calls together only after both dynamic renderers are available."
  [source plan history with-original trusted]
  (if (and (get-in plan [:mapping :list-renderers]) (not (get-in plan [:mapping :rendered-values]))
           (get-in history [:births template]))
    (try
      (recover source plan history with-original trusted)
      (catch clojure.lang.ExceptionInfo e
        (if (or (= ::unsupported (:type (ex-data e)))
                (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                           (some-> e ex-data :type namespace)))
          plan
          (throw e))))
    plan))
