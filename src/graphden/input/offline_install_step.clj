(ns graphden.input.offline-install-step
  "Share the original state and lookup default across recursive install operations."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-aliases :as public]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-shared-readers :as shared]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private operations
  ;; Physical reads of state, reads of default, and caller-supplied nils.
  {(ids/fn-id "app.registry" :_inst-i-materialized?) [5 10 2]
   (ids/fn-id "app.registry" :_inst-i-pin) [2 4 4]
   (ids/fn-id "app.registry" :_inst-resolved) [2 3 10]})


(defn- argument
  [idx graph uses owner label position count-expected]
  (let [input (get-in idx [:fns owner :input-type-fn-id])
        readers (:readers (routes/supplied-reader-ownership graph owner label))
        field (one (set (map :slot-id readers)))
        sites (set (map #(scoped/replay-address uses [(:uses %) [field]]) readers))]
    (prove! (and (= count-expected (count sites)) (every? #(empty? (:callbacks %)) readers)
                 (= (name label) (get-in idx [:fields field :name]))
                 (false? (get-in idx [:fields field :required]))
                 (not-any? #(= field (:slot-id %)) (get-in idx [:members input]))))
    {:member {:fn-id input :slot-id field :id (ids/fn-slot-id input field) :position position}
     :rows (mapv (partial paths/project owner field) (sort sites))}))


(defn- move-default
  [[[_ via] copies]]
  (let [[row & others] (sort-by :id copies)]
    (prove! (and (= "value" (:expression-kind row)) (true? (:value-present row)) (nil? (:value row))
                 (nil? (:ref-fn-id row)) (apply = (map #(dissoc % :scope-path :id) copies))))
    {:move [row (assoc row :scope-path via)] :drop others}))


(defn- proposal
  [idx graph uses owner]
  (let [[state-count defaults-count supplied] (operations owner)
        ms (get-in idx [:members (get-in idx [:fns owner :input-type-fn-id])])
        pos (inc (apply max (map :position ms)))
        state (argument idx graph uses owner :input pos state-count)
        fallback (argument idx graph uses owner :default (inc pos) defaults-count)
        addresses (set (map (juxt :scope-path :target-path) (:rows fallback)))
        mounted (for [r (vals (:by-id idx))
                      [n edge] (map-indexed vector (:scope-path r))
                      :when (= owner (get-in idx [:by-id edge :ref-fn-id]))]
                  (do (prove! (addresses [(subvec (:scope-path r) (inc n)) (:target-path r)]))
                      [[(:fn-id r) (subvec (:scope-path r) 0 (inc n))] (dissoc r :author-id :author-label)]))
        groups (reduce (fn [m [k v]] (update m k (fnil conj []) v)) {} mounted)]
    (prove! (and (= supplied (count mounted)) (empty? (get-in graph [:children-by-fn owner]))
                 (= {:names [:input :default] :accepted #{:input :default}} (surface/surface-names owner graph))))
    {:changes [state fallback] :callers (set (map first (keys groups)))
     :moves (mapv move-default (sort-by key groups))}))


(defn- install
  [source plan idx edits]
  (let [moves (mapcat :moves edits)
        edited (concat (map (comp first :move) moves) (mapcat :drop moves))
        ids (set (map :id edited))]
    (prove! (and (= (count ids) (count edited)) (not-any? (comp ids :id) (:binding source))
                 (not-any? #(some ids (concat (:scope-path %) (:projection-scope-path %))) (vals (:by-id idx)))))
    (changes/install source (reduce public/relocate (shared/prune plan (mapcat :drop moves)) (map :move moves))
                     idx (mapcat :changes edits) (keys operations) :install-step-version)))


(defn- restore
  [source plan {:keys [births graph latest cuts]} original trusted]
  (let [idx (ordinary/index-target source plan)
        birth (one (set (map births (keys operations))))
        uses (scoped/list-uses source (:by-id idx) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                               (get-in source [:branch 0 :id]))
        observe (fn [t cut] (original #(mapv (partial proposal t (graph cut) uses) (keys operations))))
        edits (observe idx latest)
        candidate (install source plan idx edits)
        before (revisions/structured-target-at source plan)
        after (revisions/structured-target-at source candidate)]
    (prove! (contains? cuts birth))
    (doseq [cut (subseq cuts >= birth)]
      (let [current (ordinary/index-target (after cut) {})
            storage (assoc current :bindings (:by-id current))]
        (prove! (= edits (observe (ordinary/index-target (before cut) {}) cut)))
        (doseq [row (concat (mapcat :rows (mapcat :changes edits)) (map (comp second :move) (mapcat :moves edits)))]
          (let [stored (get-in current [:by-id (:id row)])]
            (prove! (= row (select-keys stored (keys row))))
            (inputs/validate-row! storage stored)))
        (doseq [id (concat (keys operations) (set (mapcat :callers edits)))]
          (let [a (:analysis (compile/compile-stored (view/collect-frozen id current) id trusted))]
            (prove! (and (= :checked (:status a))
                         (or (not (operations id)) (= [:input :default] (mapv :name (get-in a [:public-input :root :fields]))))))))))
    (update candidate :exceptions #(filterv (fn [{:keys [code id]}]
                                              (not (and (= code :rename-projection-required) (operations id)))) %))))


(defn replay
  [source plan history original trusted]
  (let [pending (set (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan)))]
    (if (and (:graph history) (= 1 (count (:branch source))) (every? pending (keys operations)))
      (try (restore source plan history original trusted)
           (catch clojure.lang.ExceptionInfo error
             (if (contains? #{"graphden.input.offline-reader-paths" "graphden.input.source-env-routes"
                              "input" "types" "compile"} (some-> error ex-data :type namespace))
               plan
               (throw error))))
      plan)))
