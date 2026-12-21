(ns graphden.input.offline-alias-families
  "Recover public fields when a later installation supplied a complete
   reference graph for an older declaration and its specializations."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-forward-paths :as trails]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-native-links :as native]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-aliases :as public]
    [graphden.input.offline-reader-paths :as paths :refer [prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-typed-aliases :as typed]
    [graphden.input.offline-verified-aliases :as aliases]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.util.ns-path :as ns-path]))


(defn- list-batch
  "An empty constructor has no reader. All operands must arrive together
   after the append, under the same change and author as the append."
  [{:keys [root graph item-versions]} rows append]
  (let [groups (mapv #(get-in graph [:items-by-binding (:id %)]) rows)
        events (mapv #(revisions/single-root-event root (item-versions (:id %))) (mapcat identity groups))
        stamp (juxt :change-id :change-revision :author-id :author-label)
        at (:created-at (first events))]
    (when (and (every? seq groups) (every? some? events)
               (= (class at) (class (:created-at append)))
               (not (neg? (compare at (:created-at append))))
               (every? #(and (= at (:created-at %)) (= (stamp append) (stamp %))) events))
      (first (sort-by :id events)))))


(defn- installation
  [{:keys [root versions functions graph] :as ctx} owner]
  (let [birth (revisions/historical-function root (functions owner))
        rows (get-in graph [:bindings-by-fn owner])
        events (mapv #(revisions/single-root-event root (versions (:id %))) rows)
        stamp (first events)]
    (when (and birth (seq rows) (every? some? events)
               (apply = (map (juxt :change-id :change-revision :created-at :author-id :author-label) events))
               (neg? (compare (:created-at birth) (:created-at stamp))))
      (cond
        (and (every? :ref-fn-id rows) (uuid? (:change-id stamp))) stamp
        (every? :list-append rows) (list-batch ctx rows stamp)))))


(defn- installed-step
  "A reference already moved to its native port keeps its binding ID.
   Recheck that exact port before following the new address."
  [{:keys [graph bindings-by-id list-rows origins]} {:keys [id target-path ref-fn-id] :as step}]
  (let [row (list-rows id)
        path (:target-path row)]
    (prove! (and ref-fn-id (= ref-fn-id (:ref-fn-id row))))
    (if (= target-path path)
      step
      (let [{:keys [fn-id slot-id] :as source} (bindings-by-id id)]
        (prove! (and source (= [slot-id] target-path) (= ref-fn-id (:ref-fn-id source))
                     (= [fn-id [] "ref"] (mapv row [:fn-id :scope-path :expression-kind]))
                     (= id (get origins [[fn-id []] path]))
                     (uuid? (first path)) (= path [(native/direct-native-reader graph fn-id source)])))
        (assoc step :target-path path)))))


(defn- reader-path
  [{:keys [graph] :as ctx} owner source stamp {:keys [fn-id slot-id callbacks] :as reader}]
  (let [steps (mapv (partial installed-step ctx)
                    (or (trails/trail ctx owner reader (:change-revision stamp))
                        (trails/trail ctx owner reader nil)))
        scope (mapv :id steps)]
    (prove! (and (seq steps) (empty? callbacks)))
    {:row (paths/project owner source [scope [slot-id]])
     :steps steps
     :lineages (mapv #(set (lookups/inheritance-chain* % graph)) (cons owner (map :ref-fn-id steps)))
     :type-metadata (trails/receiver-type-metadata graph fn-id slot-id)}))


(defn- observed
  [graph owner field]
  (let [name (keyword (get-in graph [:slot-map field :name]))
        binding (get-in graph [:binding-by-fn-slot [owner field]])]
    (if (:value-present binding)
      (:readers (routes/reader-ownership graph owner binding))
      (:readers (routes/supplied-reader-ownership graph owner name)))))


(defn- checked-analysis
  [{:keys [graph trusted]} target owner]
  (let [old (surface/surface-names owner graph)
        result (compile/compile-stored (view/collect-frozen owner target) owner trusted)
        fields (get-in result [:analysis :public-input :root :fields])]
    (when (and (= :checked (get-in result [:analysis :status]))
               (= (:names old) (mapv :name fields))
               (= (:accepted old) (set (:names old))))
      (:analysis result))))


(defn- child-inputs?
  [{:keys [graph root functions versions original-ports]} owner child fields]
  (let [ports (get-in graph [:bindings-by-fn child])
        shape [:fn-id :slot-id :value-present :value :ref-fn-id :resolver-fn-id :required
               :type-override-fn-id :terminal :list-closed :list-append]]
    (and (= [owner] (get-in graph [:fn-map child :parent-ids]))
         (nil? (get-in graph [:fn-map child :org-id]))
         (revisions/single-root-event root (functions child))
         (= (set (map :id ports)) (set (map :id (original-ports child))))
         (every? (fn [port]
                   (let [event (revisions/single-root-event root (versions (:id port)))]
                     (and event (fields (:slot-id port)) (nil? (:org-id port))
                          (not-any? some? (map port [:ref-fn-id :resolver-fn-id :terminal :list-closed :list-append]))
                          (migration/same-edn? (mapv port shape) (mapv event shape)))))
                 (original-ports child)))))


(defn- check-family
  [{:keys [graph pending by-path index] :as ctx} owner stamp family]
  (let [members (aliases/aliases graph owner)
        fields (set (map :slot-id members))
        sites (into {} (map #(vector % (observed graph owner %))) fields)
        _ (prove! (and (seq fields) (every? seq (vals sites))
                       (every? #(and (= owner (:fn-id %)) (nil? (:input-default %))) members)
                       (every? pending family)))
        claims (for [[field reads] (sort sites) reader (sort-by :uses reads)]
                 (reader-path ctx owner field stamp reader))
        rows (mapv :row claims)
        at-path (merge-with into by-path (group-by (juxt :scope-path :target-path) rows))
        target (-> index
                   (update-in [:bindings owner] into rows)
                   (update :by-id into (map (juxt :id identity) rows)))]
    (prove! (and (= (count rows) (count (set (map :id rows))))
                 (not-any? #((:by-id index) (:id %)) rows)
                 (every? #(trails/visible-trail? at-path %) claims)))
    (doseq [child family]
      (prove! (= members (aliases/aliases graph child)))
      (when-not (= owner child)
        (prove! (and (child-inputs? ctx owner child fields)
                     (every? (fn [[field reads]] (= reads (observed graph child field))) sites))))
      (prove! (checked-analysis ctx target child)))
    {:rows rows :members members :owner owner :family family :stamp stamp}))


(defn- attempt
  [check]
  (try
    (check)
    (catch clojure.lang.ExceptionInfo error
      (when-not (or (= ::paths/unsupported (:type (ex-data error)))
                    (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                               (some-> error ex-data :type namespace)))
        (throw error)))))


(defn- family-claim
  [ctx owner family]
  (when-let [stamp (installation ctx owner)]
    (attempt #(check-family ctx owner stamp family))))


(defn- install
  [{:keys [index fixed]} plan {:keys [owner stamp family rows members]}]
  (if (@fixed owner stamp)
    (let [candidate (reduce #(ordinary/append-archived-projection %1 index stamp %2) plan rows)]
      (if (= (count rows) (- (count (get-in candidate [:additions :input-binding]))
                             (count (get-in plan [:additions :input-binding]))))
        (-> candidate
            (update-in [:mapping :proved-rename-memberships] (fnil into #{}) (map :id members))
            (update :exceptions #(filterv (fn [{:keys [code id]}]
                                            (not (and (= code :rename-projection-required) (family id)))) %)))
        plan))
    plan))


(def ^:private installation-stamp
  (juxt :branch-id :change-id :change-revision :created-at :author-id :author-label))


(defn- installed-child
  [{:keys [graph functions versions root fixed]} members stamp child]
  (let [row (paths/one (get-in graph [:bindings-by-fn child]))
        event (revisions/single-root-event root (versions (:id row)))]
    (prove! (and (uuid? (:ref-fn-id row)) (= (installation-stamp stamp) (installation-stamp event))
                 (revisions/single-root-event root (functions child))
                 (= members (aliases/aliases graph child))
                 (@fixed child event)))
    event))


(defn- inherited-read?
  [idx owner parent writer reader analysis]
  (let [{:keys [uses slot-id callbacks item-id fn-id]} reader
        source [[owner []] [(:slot-id writer)]]
        at [[owner uses] [slot-id]]
        root (get-in analysis [:scopes [] :bindings source])
        bound (get-in analysis [:scopes uses :bindings at])
        projection (get-in idx [:by-id (:binding-id bound)])]
    (and (= 1 (count uses)) (empty? callbacks) (nil? item-id)
         (= fn-id (get-in idx [:by-id (first uses) :ref-fn-id]))
         (= (:id writer) (:binding-id root))
         (= :value (get-in root [:reference :mode]))
         (= {:kind :ref :fn-id (:ref-fn-id writer)} (:expression root))
         (= [parent uses [slot-id] "projection" [] [(:slot-id writer)]]
            (mapv projection [:fn-id :scope-path :target-path :expression-kind :projection-scope-path :projection-path]))
         (= :projection (get-in bound [:reference :mode]))
         (= source (get-in bound [:reference :source]))
         (= [at] (mapv :from (filter #(= source (:source %)) (:projections analysis)))))))


(defn- inherited-writer
  "A leaf can fill the input just installed on its parent. Require the
   original single read and the actual inherited projection to coincide."
  [{:keys [graph]} idx owner analysis]
  (let [[parent] (get-in graph [:fn-map owner :parent-ids])
        [writer] (get-in graph [:bindings-by-fn owner])
        input (get-in idx [:fns parent :input-type-fn-id])]
    (when (and (empty? (get-in graph [:children-by-fn owner]))
               (some #(= (:slot-id writer) (:slot-id %)) (get-in idx [:members input])))
      (let [trace (routes/reference-reader-index graph owner writer {})
            [site & more] (filter #(= (:id writer) (get-in % [:origin :binding-id])) (:reads trace))]
        (when (and (:complete? trace) site (empty? more)
                   (inherited-read? idx owner parent writer (:reader site) analysis))
          (:id writer))))))


(defn- install-level
  [{:keys [source] :as ctx} plan events level]
  (let [idx (ordinary/index-target source plan)
        ports (mapv #(public/installed-port ctx idx %) level)
        candidate (changes/install-at source plan idx ports level :alias-projection events)
        updated (ordinary/index-target source candidate)
        checked (mapv #(checked-analysis ctx updated %) level)]
    (prove! (every? some? checked))
    (let [writers (set (keep identity (map #(inherited-writer ctx updated %1 %2) level checked)))]
      (update candidate :exceptions
              #(filterv (fn [{:keys [code id]}]
                          (not (and (= code :cross-reference-input) (writers id)))) %)))))


(defn- restore-family
  "Replay a single atomic installation from the parent down. A descendant
   can supply the public field exposed by its immediate parent. Never
   publish a partial family when another generation cannot be checked."
  [{:keys [graph root functions fixed pending versions] :as ctx} plan owner family]
  (let [ports (get-in graph [:bindings-by-fn owner])
        events (mapv #(revisions/single-root-event root (versions (:id %))) ports)
        stamp (first events)
        birth (revisions/single-root-event root (functions owner))
        batch (juxt :change-id :change-revision :author-id :author-label)]
    (when (and (next family) (every? pending family) birth stamp (uuid? (:change-id stamp))
               (= (batch birth) (batch stamp)) (every? :ref-fn-id ports)
               (apply = (map installation-stamp events))
               (@fixed owner stamp))
      (let [claim (check-family ctx owner stamp #{owner})
            heirs (disj family owner)
            events (into {} (map #(vector % (installed-child ctx (:members claim) stamp %))) heirs)
            initial (install ctx plan claim)]
        (prove! (not (identical? initial plan)))
        (loop [candidate initial remaining heirs parents #{owner}]
          (if (seq remaining)
            (let [level (sort (filter #(parents (paths/one (get-in graph [:fn-map % :parent-ids]))) remaining))]
              (prove! (seq level))
              (recur (install-level ctx candidate events level)
                     (reduce disj remaining level) (set level)))
            (update candidate :exceptions #(filterv (fn [{:keys [code id]}]
                                                      (not (and (= code :rename-projection-required)
                                                                (heirs id)))) %))))))))


(defn- replay-installed
  [ctx plan [owner family]]
  (or (attempt #(restore-family ctx plan owner family)) plan))


(defn replay
  "Install a family only after checking every specialization in the same graph."
  [source plan trusted]
  (let [pending (into #{} (keep #(when (= :rename-projection-required (:code %)) (:id %))) (:exceptions plan))]
    (if-let [live (and (seq pending) (some #(nil? (:change-revision %)) (:fn-version source))
                       (revisions/live-root source))]
      (let [root (:id (first (remove :base-branch-id (:branch source))))
            graph (assoc (lookups/build-lookups {:fns (:fn live) :slots (:slot live) :fn-slots (:fn-slot live)
                                                 :bindings (:binding live) :list-items (:binding-list-item live)})
                         :namespace-paths (ns-path/path-map (:ns source)))
            families (reduce (fn [out {:keys [id]}]
                               (reduce #(update %1 %2 (fnil conj #{}) id) out
                                       (filter pending (lookups/inheritance-chain* id graph))))
                             (sorted-map) (:fn source))
            index (ordinary/index-target source plan)
            emitted (:by-id index)
            lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding live))
            ctx {:graph graph :root root :source source :pending pending :index index :trusted trusted
                 :fixed (delay (revisions/fixed-reader-family source root))
                 :origins (get-in plan [:mapping :binding-origins])
                 :original-ports (group-by :fn-id (:binding source))
                 :versions (group-by :binding-id (:binding-version source))
                 :functions (group-by :fn-id (:fn-version source))
                 :item-versions (group-by :item-id (:binding-list-item-version source))
                 :by-path (group-by (juxt :scope-path :target-path) (vals emitted))
                 :bindings-by-id (into {} (map (juxt :id identity)) (:binding live))
                 :list-rows emitted :list-uses (merge (scoped/list-uses source emitted lists root)
                                                      (scoped/historical-list-uses source emitted lists root))}
            claims (keep (fn [[owner family]] (family-claim ctx owner family)) families)
            restored (reduce (partial install ctx) plan claims)
            installed (if (next (:branch source)) (reduce (partial replay-installed ctx) restored families) restored)]
        (typed/replay-installed ctx installed))
      plan)))
