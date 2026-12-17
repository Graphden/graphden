(ns graphden.input.offline-root-readers
  "Recover references written against a nested slot when the archived
   resolver also sent that very writer to a physical root reader."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-readers :as public]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]))


(defn- trace
  [graph owner writer]
  (ordinary/stable-value-readers (fn [_ site] (empty? (:callbacks site))) graph owner writer))


(defn- normalized
  [root sites]
  (frequencies (map #(if (seq (:uses %)) % (assoc % :fn-id root)) sites)))


(defn- claim
  [idx {:keys [births graph latest cuts] :as history} stamps uses {:keys [fn-id slot-id id ref-fn-id] :as writer}]
  (let [g (graph latest)
        row (get-in idx [:by-id id])
        name (get-in idx [:fields slot-id :name])
        root (paths/slot idx fn-id name)
        parent (paths/one (get-in g [:fn-map fn-id :parent-ids]))
        previous (get-in g [:binding-by-fn-slot [fn-id slot-id]])]
    (paths/prove! (and (not= root slot-id) (= root (paths/slot idx parent name))
                       (= [fn-id [] [slot-id] "ref" ref-fn-id]
                          (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
                       (not-any? some? (map writer [:org-id :resolver-fn-id :required :terminal
                                                    :type-override-fn-id :list-append :list-closed]))
                       (ordinary/archived-writer-stamp stamps writer)
                       (= id (:id previous))))
    (let [sites (trace g fn-id previous)
          nested (filter (comp seq :uses) sites)
          owned (fn [cut] (get (public/ownership (graph cut) parent) (keyword name)))
          stamp (when (seq nested) (paths/one (get-in stamps [:functions parent])))]
      (paths/prove! (and (= [fn-id root] ((juxt :fn-id :slot-id) (paths/one (remove (comp seq :uses) sites))))
                         (revisions/same-readers? history fn-id previous sites trace)
                         (or (empty? nested)
                             (and (= (births parent) (births fn-id) (:change-revision stamp))
                                  (nil? (:deleted-at stamp))
                                  (every? #(= (normalized parent sites) (normalized parent (owned %)))
                                          (subseq cuts >= (births parent)))))))
      {:writer id :owner fn-id :from slot-id :root root :parent parent :stamp stamp
       :reads (mapv #(paths/project parent root (scoped/replay-address uses [(:uses %) [(:slot-id %)]]))
                    (sort-by :uses nested))})))


(defn- install
  [idx plan {:keys [writer owner from root reads stamp]}]
  (let [before [[owner []] [from]]
        after [[owner []] [root]]
        origins (get-in plan [:mapping :binding-origins])
        move (fn [key rows]
               (let [row (paths/one (filter #(= writer (key %)) rows))]
                 (paths/prove! (= [owner [] [from]] (mapv row [:fn-id :scope-path :target-path])))
                 (mapv #(if (= writer (key %)) (assoc % :target-path [root]) %) rows)))]
    (paths/prove! (and (= writer (get origins before)) (not (contains? origins after))))
    (reduce (fn [p row]
              (let [next-plan (ordinary/append-archived-projection p idx stamp row)]
                (paths/prove! (not (identical? p next-plan)))
                next-plan))
            (-> plan
                (update-in [:mapping :binding-origins] #(assoc (dissoc % before) after writer))
                (update-in [:additions :input-binding] (partial move :id))
                (update-in [:additions :input-binding-version] (partial move :input-binding-id)))
            reads)))


(defn- public-ports
  [analysis]
  (for [{:keys [kind name] [[_ path] field] :address} (vals (get-in analysis [:public-input :routes]))
        :when (= kind :input-field)]
    [name [path field]]))


(defn- verify!
  [idx trusted g original uses {:keys [owner parent root reads writer]}]
  (let [checked (fn [id]
                  (let [a (:analysis (compile/compile-stored (view/collect-frozen id idx) id trusted))]
                    (paths/prove! (= :checked (:status a)))
                    a))]
    (paths/prove! (= [root] (get-in idx [:by-id writer :target-path])))
    (let [expected (original #(public/ownership g owner))]
      (paths/prove! (and expected
                         (= (frequencies (for [[name sites] expected site sites]
                                           [name (scoped/replay-address uses [(:uses site) [(:slot-id site)]])]))
                            (frequencies (public-ports (checked owner)))))))
    (when (seq reads)
      (paths/prove! (= [[[] [root]]] (map second (public-ports (checked parent)))))
      (doseq [[id f] (:fns idx) :when (and (not= owner id) (some #{parent} (:parent-ids f)))]
        (let [names (original #(:names (surface/surface-names id g)))]
          (paths/prove! (= (frequencies names) (frequencies (map first (public-ports (checked id)))))))))))


(defn- attempt
  [f]
  (try (f)
       (catch clojure.lang.ExceptionInfo error
         (when-not (contains? #{"graphden.input.offline-reader-paths" "input" "types" "compile"
                                "graphden.input.source-env-routes"} (some-> error ex-data :type namespace))
           (throw error)))))


(defn replay
  "Move the live binding, version and origin together. Install shared
   projections only if all affected revisions still compile."
  [source {:keys [graph births cuts] :as history} original trusted plan]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))]
    (if (and graph (seq pending) (= 1 (count (:branch source))))
      (let [idx (ordinary/index-target source plan)
            branch (:id (first (:branch source)))
            stamps {:branch branch :writers (group-by :binding-id (:binding-version source))
                    :functions (group-by :fn-id (:fn-version source))}
            uses (scoped/list-uses source (:by-id idx) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source)) branch)
            recover (fn [row]
                      (when (and (pending (:id row)) (:ref-fn-id row))
                        (attempt #(claim idx history stamps uses row))))
            claims (original #(into [] (keep recover) (:binding source)))]
        (or (when (seq claims)
              (attempt
                (fn []
                  (let [candidate (reduce (partial install idx) plan claims)
                        at (revisions/structured-target-at source candidate)
                        done (set (map :writer claims))]
                    (doseq [cut cuts :let [active (filter #(<= (births (:owner %)) cut) claims)] :when (seq active)]
                      (let [target (ordinary/index-target (at cut) {})]
                        (doseq [c active] (verify! target trusted (graph cut) original uses c))))
                    (update candidate :exceptions
                            #(filterv (fn [{:keys [code id]}] (not (and (= code :cross-reference-input) (done id)))) %))))))
            plan))
      plan)))
