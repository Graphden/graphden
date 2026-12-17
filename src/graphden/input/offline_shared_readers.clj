(ns graphden.input.offline-shared-readers
  "Lift direct aliases to their common declaration, preserving mounted overrides."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.callback-map :as callback]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-aliases :as public]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-request-aliases :as request]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-verified-aliases :as aliases]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private address (juxt (juxt :fn-id :scope-path) :target-path))


(defn- direct
  [idx graph owner {:keys [slot-id fn-id]}]
  (let [{:keys [name source-slot-id]} (get-in idx [:fields slot-id])
        {:keys [uses callbacks item-id] :as site}
        (one (:readers (routes/supplied-reader-ownership graph owner (keyword name))))]
    (prove! (and (= owner fn-id) (= slot-id (paths/slot idx owner name))
                 (= source-slot-id (:slot-id site)) (uuid? source-slot-id)
                 (empty? callbacks) (nil? item-id) (= 1 (count uses))
                 (get-in idx [:by-id (first uses) :ref-fn-id])))
    (assoc (paths/project owner slot-id [uses [source-slot-id]])
           :id (migration/derived-id :forwarded-field owner uses source-slot-id))))


(defn- matches-at
  [idx owner via path]
  (filter #(= [[owner via] path] (address %)) (get-in idx [:bindings owner])))


(defn- claim
  [idx {:keys [fn-id scope-path target-path id ref-fn-id]} via port]
  (let [decl (get-in idx [:fns fn-id])
        [_ _ _ locals prior] (one (callback/entries decl))
        [_ preferred secondary fallback] (one (filter #(= (str id) (first %)) (get-in decl [:constraint 2])))
        [offset field] fallback
        writer (one (matches-at idx (get-in idx [:by-id (first via) :ref-fn-id])
                                (subvec via 1) (:projection-path port)))]
    (prove! (and (callback/packed? decl) (locals id) (= (:id port) (get prior id (:id port)))
                 (= callback/selector-id ref-fn-id)
                 (= id (migration/derived-id :callback-envelope-lookup fn-id scope-path target-path))
                 (= ["uuid" (str (one target-path))] preferred) (nil? secondary)
                 (= 1 offset) (= 2 (count fallback)) (uuid? (parse-uuid field))
                 (callback/exact-projection-fallback? [] [(parse-uuid field)] writer)))
    [:claim [fn-id id (:id port)]]))


(defn- override
  [idx {:keys [fn-id projection-path projection-scope-path] :as row} via port]
  (if (:ref-fn-id row)
    (claim idx row via port)
    (let [prior (matches-at idx fn-id via (:projection-path port))]
      (prove! (and (< (count projection-scope-path) (count via))
                   (= projection-scope-path (subvec via 0 (count projection-scope-path)))
                   (callback/exact-projection-fallback? projection-scope-path projection-path row)))
      (if (seq prior)
        (do (prove! (callback/exact-projection-fallback? projection-scope-path projection-path (one prior)))
            [:drop (dissoc row :author-id :author-label)])
        [:move [row (assoc row :scope-path via :target-path (:projection-path port))]]))))


(defn- proposal
  [idx graph family owner]
  (let [members (aliases/aliases graph owner)
        rows (mapv #(direct idx graph owner %) (sort-by :id members))
        ports (into {} (map (juxt (juxt :scope-path :target-path) identity)) rows)
        names (into {} (map #(vector % (:names (surface/surface-names % graph)))) family)
        duplicates (for [child (disj family owner)
                         row (get-in idx [:bindings child])
                         :let [port (ports [(:scope-path row) (:target-path row)])]
                         :when port]
                     (do (prove! (callback/exact-projection-fallback? [] (:projection-path port) row))
                         [:drop (dissoc row :author-id :author-label)]))
        mounted (for [row (vals (:by-id idx))
                      :let [scope (:scope-path row) n (- (count scope) 2)]
                      :when (and (<= 0 n) (family (get-in idx [:by-id (nth scope n) :ref-fn-id])))
                      :let [via (subvec scope 0 (inc n))
                            port (ports [(subvec scope (inc n)) (:target-path row)])]
                      :when port]
                  (override idx (dissoc row :author-id :author-label) via port))
        edits (reduce (fn [m [k v]] (update m k (fnil conj #{}) v)) {} (concat duplicates mounted))]
    (prove! (and (= (count rows) (count ports))
                 (= (set (names owner)) (set (map #(keyword (get-in idx [:fields (:slot-id %) :name])) members)))
                 (every? #(every? (aliases/aliases graph %) members) family)))
    (assoc edits :names names :rows rows :members (set (map :id members)))))


(defn- prune-rows
  [plan rows]
  (let [ids (set (map :id rows))
        remove-rows (fn [key copies]
                      (let [found (filter #(ids (key %)) copies)]
                        (prove! (and (= (count ids) (count found)) (= ids (set (map key found)))
                                     (every? #(nil? (:deleted-at %)) found)))
                        (filterv #(not (ids (key %))) copies)))]
    (-> plan
        (update-in [:additions :input-binding] (partial remove-rows :id))
        (update-in [:additions :input-binding-version] (partial remove-rows :input-binding-id))
        (update-in [:mapping :binding-origins] #(reduce dissoc % (map address rows))))))


(defn prune
  "Remove verified redundant projections, including their versions and origins."
  [plan rows]
  (let [origins (get-in plan [:mapping :binding-origins])]
    (prove! (every? #(= (:id %) (origins (address %))) rows))
    (prune-rows plan rows)))


(defn- install
  [source plan idx owner {:keys [move rows] removals :drop writer-claim :claim}]
  (let [edited (set (concat (map :id removals) (map (comp :id first) move)))]
    (prove! (and (= (count edited) (+ (count removals) (count move)))
                 (not-any? (comp edited :id) (:binding source))
                 (not-any? #(some edited (concat (:scope-path %) (:projection-scope-path %))) (vals (:by-id idx)))))
    (reduce (fn [p [id reader dest]]
              (let [attach (partial request/attach {reader dest})]
                (-> p
                    (update-in [:changes :fn] changes/revise :id id attach)
                    (update-in [:changes :fn-version] changes/revise :fn-id id attach))))
            (changes/install source (reduce public/relocate (prune plan removals) move) idx
                             [{:rows rows}] [owner] :shared-reader-version)
            writer-claim)))


(defn- restore
  [source plan {:keys [births latest graph cuts]} original trusted family owner]
  (let [idx (ordinary/index-target source plan)
        observe (fn [index cut] (original #(proposal index (graph cut) family owner)))
        {:keys [members names rows move] removals :drop writer-claim :claim :as edits} (observe idx latest)
        birth (one (set (map births (concat family (map :fn-id removals) (map (comp :fn-id first) move) (map first writer-claim)))))
        candidate (install source plan idx owner edits)
        before (revisions/structured-target-at source plan)
        after (revisions/structured-target-at source candidate)]
    (prove! (contains? cuts birth))
    (doseq [cut (subseq cuts >= birth)]
      (let [current (ordinary/index-target (after cut) {})]
        (prove! (= edits (observe (ordinary/index-target (before cut) {}) cut)))
        (doseq [row (concat rows (map second move))]
          (let [stored (get-in current [:by-id (:id row)])]
            (prove! (= row (select-keys stored (keys row))))
            (inputs/validate-row! (assoc current :bindings (:by-id current)) stored)))
        (prove! (not-any? (comp (:by-id current) :id) removals))
        (doseq [id family]
          (let [a (:analysis (compile/compile-stored (view/collect-frozen id current) id trusted))]
            (prove! (and (= :checked (:status a))
                         (= (names id) (mapv :name (get-in a [:public-input :root :fields])))))))))
    (-> candidate
        (update-in [:mapping :proved-rename-memberships] (fnil into #{}) members)
        (update :exceptions #(filterv (fn [{:keys [code id]}]
                                        (not (and (= :rename-projection-required code) (family id)))) %)))))


(defn replay
  [source plan {:keys [graph latest] :as history} original trusted]
  (if (and graph (= 1 (count (:branch source))))
    (let [g (graph latest)
          children (:children-by-fn g)
          pending (set (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan)))]
      (reduce (fn [p owner]
                (let [family (conj (set (children owner)) owner)
                      members (aliases/aliases g owner)]
                  (if (and (seq (children owner)) (every? pending family)
                           (< 1 (count members)) (every? #(= owner (:fn-id %)) members)
                           (every? #(and (empty? (children %)) (= [owner] (get-in g [:fn-map % :parent-ids])))
                                   (children owner)))
                    (try (restore source p history original trusted family owner)
                         (catch clojure.lang.ExceptionInfo error
                           (if (contains? #{"graphden.input.offline-reader-paths" "graphden.input.source-env-routes"
                                            "input" "types" "compile"} (some-> error ex-data :type namespace))
                             p
                             (throw error))))
                    p)))
              plan (sort pending)))
    plan))


(defn- duplicate-projections
  [idx child field]
  (let [readers (fn [id]
                  (filter #(and (= "projection" (:expression-kind %))
                                (= [] (:projection-scope-path %)) (= [field] (:projection-path %)))
                          (get-in idx [:bindings id])))
        relative (juxt :scope-path :target-path)
        expected (mapv relative (readers child))]
    (when (and (seq expected) (every? (comp seq first) expected))
      (for [{:keys [fn-id id scope-path ref-fn-id]} (vals (:by-id idx))
            :when (and (= child ref-fn-id) (= [] scope-path))
            :let [rows (sort-by :id (map #(dissoc % :author-id :author-label)
                                         (filter #(= id (first (:scope-path %))) (readers fn-id))))
                  destinations (map (fn [[via target]] [(into [id] via) target]) expected)]
            :when (and (= (frequencies destinations) (frequencies (map relative rows)))
                       (every? #(= #{:id :fn-id :scope-path :target-path :expression-kind :value-present
                                     :projection-path :projection-scope-path}
                                   (set (keys %))) rows)
                       (every? (comp false? :value-present) rows))]
        {:move [(first rows) (assoc (first rows) :scope-path [id] :target-path [field])]
         :drop (rest rows)}))))


(defn replay-listing
  "Two publish callers forward the request to every leaf also covered by
   the listing's own shared input. Bind that input once per occurrence."
  [source plan {:keys [births cuts] :as history} with-schema trusted]
  (let [child (ids/fn-id "app.marketplace" :_mkp-listing)]
    (if-not (and history (births child) (= 1 (count (:branch source))))
      plan
      (let [idx (ordinary/index-target source plan)
            field (paths/slot idx child "request")
            edits (duplicate-projections idx child field)]
        (if (empty? edits)
          plan
          (let [old (concat (mapcat :drop edits) (map (comp first :move) edits))
                ids (set (map :id old))
                birth (births child)
                _ (prove! (and (contains? cuts birth)
                               (every? #(= birth (births (:fn-id %))) old)
                               (not-any? (comp ids :id) (:binding source))
                               (not-any? ids (vals (get-in plan [:mapping :binding-origins])))
                               (not-any? #(contains? (get-in plan [:mapping :binding-origins]) (address %)) old)
                               (not-any? #(some ids (concat (:scope-path %) (:projection-scope-path %))) (vals (:by-id idx)))))
                candidate (reduce public/relocate (prune-rows plan (mapcat :drop edits)) (map :move edits))
                before (revisions/structured-target-at source plan)
                after (revisions/structured-target-at source candidate)]
            (doseq [cut (subseq cuts >= birth)]
              (let [prior (ordinary/index-target (before cut) {})
                    current (ordinary/index-target (after cut) {})]
                (prove! (= (set edits) (set (duplicate-projections prior child field))))
                (doseq [[_ moved] (map :move edits)]
                  (inputs/validate-row! (assoc current :bindings (:by-id current)) moved)
                  (let [owner (:fn-id moved)
                        frozen (view/collect-frozen owner current)]
                    (prove! (= :checked (with-schema #(:status (:analysis (compile/compile-stored frozen owner trusted))))))))))
            candidate))))))


(defn- returned-port
  [idx graph uses handler selection]
  (let [{:keys [id target-path scope-path ref-fn-id]} selection
        [entry _ _ locals claims] (one (callback/entries (get-in idx [:fns handler])))
        [_ preferred secondary fallback] (one (filter #(= (str id) (first %)) (get-in idx [:fns handler :constraint 2])))
        [_ field] fallback
        [edge builder item] scope-path
        owner (get-in idx [:by-id edge :ref-fn-id])
        child (get-in idx [:by-id item :ref-fn-id])
        _ (prove! (string? field))
        source (parse-uuid field)
        _ (prove! (uuid? source))
        via [builder item]
        target (one target-path)
        writer (paths/local-row idx owner source)
        reader (one (filter #(= [via target-path] (scoped/replay-address uses [(:uses %) [(:slot-id %)]]))
                            (paths/original-reads graph writer)))
        port (assoc (paths/project owner source [via target-path])
                    :id (migration/derived-id :forwarded-field owner via target))]
    (prove! (and entry (locals id) (not (contains? claims id))
                 (= callback/selector-id ref-fn-id)
                 (= id (migration/derived-id :callback-envelope-lookup handler scope-path target-path))
                 (= ["uuid" (str target)] preferred) (nil? secondary)
                 (= [1 (str source)] fallback)
                 (= [edge builder item] scope-path)
                 (= [handler [] "ref"] (mapv (get-in idx [:by-id edge]) [:fn-id :scope-path :expression-kind]))
                 (= [(ids/fn-id "core.logic" :cond)] (get-in idx [:fns owner :parent-ids]))
                 (= [(ids/fn-id "core.logic" :const)] (get-in idx [:fns child :parent-ids]))
                 (= child (:fn-id reader)) (empty? (:callbacks reader))
                 (= (name (:name reader)) (get-in idx [:fields target :name]) (get-in idx [:fields source :name]))
                 (= "ref" (:expression-kind writer))))
    {:rows [port] :claim [[handler id (:id port)]]}))


(defn- returned-selectors
  [{:keys [fns by-id bindings]}]
  (let [constant (ids/fn-id "core.logic" :const)]
    (for [[handler f] fns :when (callback/packed? f)
          {:keys [scope-path ref-fn-id] :as row} (bindings handler)
          :when (and (= callback/selector-id ref-fn-id) (= 3 (count scope-path))
                     (= [constant] (:parent-ids (fns (:ref-fn-id (by-id (peek scope-path)))))))]
      row)))


(defn replay-returned
  "Restore the cond writer read by a const arm outside a callback.
   Inside the callback the exact selector keeps its priority over the same fallback."
  [source plan {:keys [graph latest cuts births] :as history} original trusted]
  (if-not (and history (= 1 (count (:branch source))))
    plan
    (let [idx (ordinary/index-target source plan)
          uses (delay (scoped/list-uses source (:by-id idx) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                        (get-in source [:branch 0 :id])))]
      (reduce
        (fn [p {:keys [id fn-id]}]
          (try
            (let [observe (fn [index cut]
                            (original #(returned-port index (graph cut) @uses fn-id (get-in index [:by-id id]))))
                  {:keys [rows] :as edits} (observe idx latest)
                  port (one rows)
                  owner (:fn-id port)
                  birth (births owner)
                  _ (prove! (and (contains? cuts birth) (= birth (births fn-id))))
                  candidate (install source p idx owner edits)
                  before (revisions/structured-target-at source p)
                  after (revisions/structured-target-at source candidate)]
              (doseq [cut (subseq cuts >= birth)]
                (let [prior (ordinary/index-target (before cut) {})
                      current (ordinary/index-target (after cut) {})
                      stored (get-in current [:by-id (:id port)])]
                  (prove! (= edits (observe prior cut)))
                  (prove! (= port (select-keys stored (keys port))))
                  (inputs/validate-row! (assoc current :bindings (:by-id current)) stored)
                  (doseq [root [owner fn-id (second (one (callback/entries (get-in current [:fns fn-id]))))]]
                    (prove! (= :checked (get-in (compile/compile-stored (view/collect-frozen root current) root trusted)
                                                [:analysis :status]))))))
              candidate)
            (catch clojure.lang.ExceptionInfo error
              (if (= ::paths/unsupported (:type (ex-data error))) p (throw error)))))
        plan (sort-by :id (returned-selectors idx))))))
