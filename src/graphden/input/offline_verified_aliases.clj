(ns graphden.input.offline-verified-aliases
  "Recheck outstanding inherited names after the last reader projections are installed."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.offline-forwarded-defaults :as defaults]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-readers :as public]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(defn aliases
  "Collect every inherited alias membership, rejecting incomplete ancestry."
  [{:keys [fn-map slot-map fn-slots-by-fn]} owner]
  (loop [todo [owner] seen #{} found #{}]
    (if-let [id (peek todo)]
      (if (seen id)
        (recur (pop todo) seen found)
        (when-let [f (fn-map id)]
          (recur (into (pop todo) (:parent-ids f)) (conj seen id)
                 (into found (filter #(:source-slot-id (slot-map (:slot-id %)))) (fn-slots-by-fn id)))))
      found)))


(defn- readers
  [idx owner slot]
  (into #{} (for [r (get-in idx [:bindings owner])
                  :when (and (= "projection" (:expression-kind r)) (= [] (:projection-scope-path r))
                             (= [slot] (:projection-path r)))]
              [(:scope-path r) (:target-path r)])))


(defn- matches?
  [idx graph uses owner slot]
  (let [name (keyword (get-in graph [:slot-map slot :name]))
        trace (routes/supplied-reader-ownership graph owner name)
        ports (into #{} (map #(scoped/replay-address uses [(:uses %) [(:slot-id %)]])) (:readers trace))
        installed (readers idx owner slot)]
    (and (seq ports) (= slot (paths/slot idx owner (clojure.core/name name)))
         (or (= ports installed)
             (= installed (into #{} (map (partial paths/alias-source idx)) ports))))))


(defn verified?
  "Check every inherited membership and the complete named surface in one revision."
  [idx graph uses owner members proved original trusted]
  (try
    (and (= members (aliases graph owner))
         (original #(every? (fn [m]
                              (or (proved (:id m))
                                  (and (= owner (:fn-id m)) (matches? idx graph uses owner (:slot-id m))))) members))
         (let [a (:analysis (compile/compile-stored (view/collect-frozen owner idx) owner trusted))
               fields (get-in a [:public-input :root :fields])
               old (original #(surface/surface-names owner graph))]
           (and (= :checked (:status a)) (not-any? (comp seq :fields) fields)
                (= (:names old) (mapv :name fields)) (= (:accepted old) (set (:names old))))))
    (catch clojure.lang.ExceptionInfo error
      (when-not (or (= ::paths/unsupported (:type (ex-data error)))
                    (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                               (some-> error ex-data :type namespace)))
        (throw error))
      false)))


(defn- positions
  "Permute only the existing positions of the named public inputs. Bound
   fields, lexical captures and fields from other owners keep their positions."
  [idx owner names]
  (let [input (get-in idx [:fns owner :input-type-fn-id])
        members (get-in idx [:members input])
        grouped (group-by #(keyword (get-in idx [:fields (:slot-id %) :name])) members)
        selected (mapv #(first (grouped %)) names)
        places (mapv :position selected)]
    (when (and (every? #(= 1 (count (grouped %))) names)
               (every? nat-int? places) (= (count names) (count (set places)))
               (not= places (sort places)))
      (into {} (map (fn [m pos] [(:id m) [m pos]]) selected (sort places))))))


(defn- check-order
  [idx graph uses owner members original trusted]
  (when (every? #(= owner (:fn-id %)) members)
    (let [names (original #(get (surface/surface-names owner graph) :names))
          moves (positions idx owner names)]
      (when moves
        (let [ordered (update-in idx [:members (get-in idx [:fns owner :input-type-fn-id])]
                                 (fn [rows]
                                   (mapv #(if-let [[_ pos] (moves (:id %))] (assoc % :position pos) %) rows)))]
          (when (verified? ordered graph uses owner members #{} original trusted)
            moves))))))


(defn replay
  "Require the same physical alias memberships, archived reader set and
   checked public shape at every cut. A sibling's proof never clears an heir."
  [source plan {:keys [births latest cuts graph]} original trusted]
  (let [pending (into #{} (keep #(when (= :rename-projection-required (:code %)) (:id %))) (:exceptions plan))]
    (if (and (seq pending) graph (= 1 (count (:branch source))))
      (let [before (graph latest)
            target (revisions/structured-target-at source plan)
            idx (ordinary/index-target (target latest) {})
            proved (get-in plan [:mapping :proved-rename-memberships] #{})
            uses (scoped/list-uses source (:by-id idx) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                   (:id (first (:branch source))))
            candidates (into {} (for [id pending
                                      :let [members (aliases before id)]
                                      :when (and (seq members) (births id) (contains? cuts (births id))
                                                 (every? #(or (proved (:id %))
                                                              (and (= id (:fn-id %)) (seq (readers idx id (:slot-id %)))))
                                                         members))]
                                  [id members]))
            verified (reduce
                       (fn [survivors cut]
                         (if (some #(<= (births %) cut) (keys survivors))
                           (let [current (if (= latest cut) idx (ordinary/index-target (target cut) {}))
                                 g (graph cut)]
                             (into {} (filter (fn [[id ms]]
                                                (or (< cut (births id))
                                                    (verified? current g uses id ms proved original trusted)))) survivors))
                           survivors))
                       candidates (rseq cuts))]
        (-> plan
            (update-in [:mapping :proved-rename-memberships] (fnil into #{}) (map :id (mapcat val verified)))
            (update :exceptions #(filterv (fn [{:keys [code id]}]
                                            (not (and (= code :rename-projection-required) (contains? verified id)))) %))))
      plan)))


(defn- local-projections
  [idx graph uses owner members]
  (let [owned (public/list-ownership graph owner (partial ordinary/exact-list-reader? idx graph))
        fields (into {} (map (fn [{:keys [slot-id]}] [(keyword (get-in graph [:slot-map slot-id :name])) slot-id])) members)]
    (paths/prove! (and (seq owned) (= (count members) (count fields)) (= (set (keys fields)) (set (keys owned)))))
    (vec
      (for [[field slot] (sort fields)
            :let [sites (owned field)
                  ports (into #{} (map #(paths/alias-source idx (scoped/replay-address uses [(:uses %) [(:slot-id %)]]))) sites)
                  installed (readers idx owner slot)
                  _ (paths/prove! (and (= slot (paths/slot idx owner (name field)))
                                       (every? #(empty? (:callbacks %)) sites)
                                       (every? ports installed)))]
            port (sort (remove installed ports))]
        (paths/project owner slot port)))))


(def ^:private omitted-nil
  {(ids/slot-id (ids/fn-id "app.marketplace" :moderate-package-version!) :note)
   (ids/fn-id "core.refinements" :nullable-text)
   (ids/slot-id (ids/fn-id "app.editor" :load-fn-change-events) :fn-id)
   (ids/fn-id "core.refinements" :nullable-uuid)})


(defn- optional-fields
  [idx members]
  (into {}
        (for [{:keys [slot-id]} members
              :let [field (get-in idx [:fields slot-id])]
              :when (not (:required field))]
          (do
            (paths/prove! (and (false? (:required field)) (uuid? (:type-fn-id field))
                               (= (omitted-nil slot-id) (:type-fn-id field))))
            [slot-id field]))))


(defn- checked-child?
  [idx trusted id]
  (or (not (get-in idx [:fns id]))
      (and (every? #(empty? (:scope-path %)) (get-in idx [:bindings id]))
           (= :checked (get-in (compile/compile-stored (view/collect-frozen id idx) id trusted) [:analysis :status])))))


(defn- check-family
  [idx graph uses original trusted children {:keys [owner members rows] :as claim}]
  (try
    (let [found (original #(local-projections idx graph uses owner members))
          fields (optional-fields idx members)]
      (when (and (seq found) (or (nil? rows) (and (= rows found) (= fields (:optional claim)))))
        (let [member #(if (fields (:slot-id %)) (assoc % :input-default {:value nil}) %)
              result (-> idx
                         (update-in [:bindings owner] into found)
                         (update :by-id into (map (juxt :id identity) found))
                         (cond-> (seq fields) (update :members update-vals (fn [ms] (mapv member ms)))))]
          (when (and (verified? result graph uses owner members #{} original trusted)
                     (every? (partial checked-child? result trusted) (children owner)))
            (assoc claim :rows found :optional fields)))))
    (catch clojure.lang.ExceptionInfo error
      (when-not (or (= ::paths/unsupported (:type (ex-data error)))
                    (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                               (some-> error ex-data :type namespace)))
        (throw error)))))


(defn- install-family
  [source idx plan {:keys [owner stamp rows members optional]}]
  (let [projected (reduce #(ordinary/append-archived-projection %1 idx stamp %2) plan rows)
        candidate (if (seq optional) (defaults/install-defaults source projected idx optional) projected)]
    (if (and candidate
             (= (count rows) (- (count (get-in candidate [:additions :input-binding]))
                                (count (get-in plan [:additions :input-binding])))))
      (-> candidate
          (update-in [:mapping :proved-rename-memberships] (fnil into #{}) (map :id members))
          (update :exceptions #(filterv (fn [{:keys [code id]}]
                                          (not (and (= code :rename-projection-required) (= owner id)))) %)))
      plan)))


(defn replay-local
  "Recover unbound named fields consumed through nested readers, including
   list constructors. Keep existing scoped overrides and bound aliases intact."
  [source plan {:keys [births latest cuts graph]} original trusted]
  (let [pending (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan))]
    (if (and (seq pending) graph (= 1 (count (:branch source))))
      (let [g (graph latest)
            target (revisions/structured-target-at source plan)
            idx (ordinary/index-target (target latest) {})
            branch (:id (first (:branch source)))
            uses (scoped/list-uses source (:by-id idx) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source)) branch)
            versions (group-by :fn-id (:fn-version source))
            children (reduce (fn [out {:keys [id parent-ids]}]
                               (reduce #(update %1 %2 (fnil conj []) id) out parent-ids)) {} (:fn source))
            referenced (into #{} (keep :ref-fn-id) (vals (:by-id idx)))
            candidates (for [owner (sort pending)
                             :let [members (aliases g owner)
                                   [stamp & later] (versions owner)]
                             :when (and (seq members) stamp (empty? later) (not (:deleted-at stamp))
                                        (= branch (:branch-id stamp)) (= (births owner) (:change-revision stamp))
                                        (contains? cuts (births owner)) (not (referenced owner))
                                        (every? #(and (= owner (:fn-id %))
                                                      (not (get-in g [:binding-by-fn-slot [owner (:slot-id %)]]))) members))]
                         {:owner owner :stamp stamp :members members})
            verified (reduce
                       (fn [claims cut]
                         (if (some #(<= (births (:owner %)) cut) claims)
                           (let [current (if (= latest cut) idx (ordinary/index-target (target cut) {}))]
                             (into [] (keep (fn [{:keys [owner] :as c}]
                                              (if (< cut (births owner)) c
                                                  (check-family current (graph cut) uses original trusted children c)))) claims))
                           claims))
                       candidates (rseq cuts))]
        (reduce (partial install-family source idx) plan verified))
      plan)))


(defn replay-order
  "Restore public field order only when the same permutation and all
   original reader addresses are verified in every revision."
  [source plan {:keys [births latest cuts graph]} original trusted]
  (let [pending (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan))]
    (if (and (seq pending) graph (= 1 (count (:branch source))))
      (let [g (graph latest)
            idx (ordinary/index-target source plan)
            uses (scoped/list-uses source (:by-id idx) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                   (get-in source [:branch 0 :id]))
            target (revisions/structured-target-at source plan)
            candidates (into {} (for [id pending
                                      :let [ms (aliases g id)]
                                      :when (and (seq ms) (births id) (contains? cuts (births id)))
                                      :let [moves (check-order idx g uses id ms original trusted)]
                                      :when moves]
                                  [id [ms moves]]))
            signature (fn [moves] (update-vals moves (fn [[m pos]] [(:slot-id m) (:position m) pos])))
            verified (reduce
                       (fn [claims cut]
                         (if (some #(<= (births %) cut) (keys claims))
                           (let [current (ordinary/index-target (target cut) {})]
                             (into {} (filter (fn [[id [ms moves]]]
                                                (or (< cut (births id))
                                                    (= (signature moves)
                                                       (signature (check-order current (graph cut) uses id ms original trusted))))))
                                   claims))
                           claims))
                       candidates (disj cuts latest))
            edits (for [[_ [_ moves]] verified move moves] {:move move})]
        (if (seq edits)
          (-> (changes/install source plan idx edits [] :ordered-field-version)
              (update-in [:mapping :proved-rename-memberships] (fnil into #{}) (map :id (mapcat first (vals verified))))
              (update :exceptions #(filterv (fn [{:keys [code id]}]
                                              (not (and (= code :rename-projection-required) (contains? verified id)))) %)))
          plan))
      plan)))
