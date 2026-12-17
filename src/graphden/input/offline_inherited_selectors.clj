(ns graphden.input.offline-inherited-selectors
  "Move a packed caller's selection to the alias used by the standalone child."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.callback-map :as callback]
    [graphden.input.callback-storage :as storage]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-verified-aliases :as aliases]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private nullable (ids/fn-id "core.refinements" :nullable-text))
(def ^:private address (juxt (juxt :fn-id :scope-path) :target-path))


(defn- reader
  [graph owner label]
  (let [site (one (:readers (routes/supplied-reader-ownership graph owner label)))
        entries (surface/surface-entries owner graph)
        token (Object.)
        supplied #(surface/translate-arguments entries {label %})]
    (prove! (and (seq (:uses site)) (empty? (:callbacks site)) (nil? (:item-id site))
                 (contains? (set (:readers (routes/absent-reader-ownership graph owner))) site)
                 (every? #(routes/archived-supplied-read? graph owner (supplied %) (:slot-id site) % (:uses site) site)
                         [token nil])))
    site))


(defn- selection
  [declaration {:keys [id fn-id scope-path target-path] :as row} field physical]
  (let [[binding owner carrier locals forwards] (one (callback/entries declaration))
        packed (get-in declaration [:constraint 2])
        [_ preferred secondary fallback] (one (filter #(= (str id) (first %)) packed))
        new-id (migration/derived-id :callback-envelope-lookup fn-id scope-path [field])
        family (fn [key] (into [key] (map #(storage/operand-id key %)) storage/ports))
        before (family id)
        after (family new-id)
        replace-ids (zipmap before after)]
    (prove! (and (callback/packed? declaration) (= callback/selector-id (:ref-fn-id row))
                 (= id (migration/derived-id :callback-envelope-lookup fn-id scope-path target-path))
                 (= ["uuid" (str physical)] preferred) (nil? secondary) (some? fallback)
                 (every? locals before) (not-any? forwards before) (not-any? locals after)))
    (let [receipt (callback/declaration binding owner carrier (map #(get replace-ids % %) locals) forwards)
          encoded (mapv #(if (= (str id) (first %)) (assoc % 0 (str new-id)) %) packed)]
      {:row (assoc row :id new-id :target-path [field])
       :constraint (:constraint (callback/pack {:constraint receipt} encoded))})))


(defn- claim
  [{:keys [fns fields by-id bindings]} graph owner incoming through]
  (let [parent (one (get-in graph [:fn-map owner :parent-ids]))
        members (aliases/aliases graph owner)
        field (:slot-id (one (filter #(= owner (:fn-id %)) members)))
        {:keys [name source-slot-id] :as spec} (fields field)
        label (keyword name)
        inherited (fields source-slot-id)
        physical (:source-slot-id inherited)
        caller (one (incoming owner))
        bound-selector (one (through (:id caller)))
        handler (:fn-id bound-selector)
        local (one (filter #(= [source-slot-id] (:target-path %)) (bindings owner)))
        site (reader graph owner label)]
    (prove! (and (= 1 (count (filter #(= owner (:fn-id %)) members)))
                 (= spec (get-in graph [:slot-map field])) (= field (ids/slot-id owner label))
                 (false? (:required spec)) (nil? (:org-id spec)) (nil? (get-in fns [owner :org-id]))
                 (= (ids/primitive-fn-id :text) (:type-fn-id spec) (:type-fn-id inherited))
                 (= [:union :null :text] (get-in fns [nullable :constraint]))
                 (empty? (get-in graph [:children-by-fn owner]))
                 (= {:names [label] :accepted #{label}} (surface/surface-names owner graph))
                 (= site (reader graph parent (keyword (:name inherited))))
                 (= physical (:slot-id site))
                 (= [(:uses site) [physical]]
                    ((juxt :scope-path :target-path)
                     (one (filter #(and (= "projection" (:expression-kind %))
                                        (= [] (:projection-scope-path %)) (= [source-slot-id] (:projection-path %)))
                                  (bindings parent)))))
                 (= [owner [] nil false nil nil nil]
                    (mapv local [:fn-id :scope-path :expression-kind :value-present :type-override-fn-id :resolver-fn-id :terminal]))
                 (= [source-slot-id] (:target-path bound-selector))
                 (= (:id caller) (peek (:scope-path bound-selector)))
                 (= caller (by-id (:id caller)))))
    {:owner owner :parent parent :members members :name label :field (assoc spec :type-fn-id nullable)
     :selector bound-selector :physical physical :handler handler
     :projection (assoc local :expression-kind "projection" :projection-scope-path [] :projection-path [field])}))


(defn- indexes
  [idx]
  (let [rows (vals (:by-id idx))]
    [idx (group-by :ref-fn-id rows) (group-by (comp peek :scope-path) rows)]))


(defn- check-claim
  [[idx incoming through] graph owner]
  (try
    (when (and (= 1 (count (incoming owner)))
               (some #(= callback/selector-id (:ref-fn-id %)) (through (:id (first (incoming owner))))))
      (claim idx graph owner incoming through))
    (catch clojure.lang.ExceptionInfo error
      (when-not (contains? #{"graphden.input.offline-reader-paths" "graphden.input.source-env-routes"}
                           (some-> error ex-data :type namespace))
        (throw error)))))


(defn- install
  [plan idx claims revision]
  (let [moves (reduce (fn [{:keys [constraints] :as out} {:keys [handler field physical projection] bound-selector :selector}]
                        (let [base (get-in idx [:fns handler])
                              declaration (if-let [c (constraints handler)] (assoc base :constraint c) base)
                              {:keys [row constraint]} (selection declaration bound-selector (:id field) physical)]
                          (prove! (and (nil? (get-in idx [:by-id (:id row)]))
                                       (= (:id bound-selector) (get-in plan [:mapping :binding-origins (address bound-selector)]))
                                       (nil? (get-in plan [:mapping :binding-origins (address row)]))))
                          (-> out
                              (assoc-in [:constraints handler] constraint)
                              (assoc-in [:rows (:id bound-selector)] row)
                              (assoc-in [:rows (:id projection)] projection))))
                      {:constraints {} :rows {}} claims)
        {:keys [constraints rows]} moves
        rewrite (fn [key changes function? records]
                  (let [resolved (group-by key (filter #(changes (key %)) records))]
                    (prove! (= (set (keys changes)) (set (keys resolved))))
                    (doseq [rs (vals resolved)]
                      (let [row (one rs)]
                        (prove! (or (= :id key) (and (= revision (:change-revision row)) (nil? (:deleted-at row)))))))
                    (mapv (fn [r]
                            (if-let [change (changes (key r))]
                              (if function?
                                (assoc r :constraint change)
                                (assoc (merge r (select-keys change [:target-path :projection-path :projection-scope-path :expression-kind]))
                                       key (:id change)))
                              r)) records)))
        owners (set (map :owner claims))]
    (-> plan
        (update-in [:changes :slot] (fnil into []) (map :field claims))
        (update-in [:changes :fn] (partial rewrite :id constraints true))
        (update-in [:changes :fn-version] (partial rewrite :fn-id constraints true))
        (update-in [:additions :input-binding] (partial rewrite :id rows false))
        (update-in [:additions :input-binding-version] (partial rewrite :input-binding-id rows false))
        (update-in [:mapping :binding-origins]
                   #(reduce (fn [origins {bound-selector :selector}]
                              (let [new (rows (:id bound-selector))]
                                (assoc (dissoc origins (address bound-selector)) (address new) (:id new)))) % claims))
        (update-in [:mapping :proved-rename-memberships] (fnil into #{}) (map :id (mapcat :members claims)))
        (update :exceptions #(filterv (fn [{:keys [id code]}]
                                        (not (and (= code :rename-projection-required) (owners id)))) %)))))


(defn- verify!
  [idx trusted {:keys [owner field projection name]}]
  (let [row (get-in idx [:by-id (:id projection)])
        {:keys [analysis]} (compile/compile-stored (view/collect-frozen owner idx) owner trusted)
        input (one (get-in analysis [:public-input :root :fields]))]
    (inputs/validate-row! (assoc idx :bindings (:by-id idx)) row)
    (prove! (and (= :checked (:status analysis))
                 (= projection row)
                 (= [name (:id field) false [:union :null :text]]
                    (mapv input [:name :origin-field-id :required-now? :type]))))))


(defn replay
  "Prove the alias, its inherited projection and the caller's selector together at every cut."
  [source plan {:keys [graph latest cuts births]} original trusted]
  (let [pending (sort (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan)))]
    (or
      (when (and graph (seq pending) (= 1 (count (:branch source))))
        (try
          (let [before (revisions/structured-target-at source plan)
                at #(indexes (ordinary/index-target (before %) {}))
                current (at latest)
                claims (original #(into [] (keep (partial check-claim current (graph latest))) pending))]
            (when (seq claims)
              (let [birth (one (set (map (comp births :owner) claims)))
                    fields (set (map (comp :id :field) claims))
                    _ (prove! (and (contains? cuts birth) (= (count fields) (count claims))
                                   (not-any? (comp fields :id) (get-in plan [:changes :slot]))
                                   (not-any? (comp fields :slot-id) (:binding source))
                                   (= (zipmap fields (repeat 1)) (frequencies (filter fields (map :slot-id (:fn-slot source)))))))
                    uses (scoped/list-uses source (:by-id (first current))
                                           (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                           (:id (first (:branch source))))
                    candidate (install plan (first current) claims birth)
                    after (revisions/structured-target-at source candidate)]
                (doseq [cut (subseq cuts >= birth)]
                  (let [prior (if (= latest cut) current (at cut))
                        target (ordinary/index-target (after cut) {})]
                    (doseq [parent (distinct (map :parent claims))]
                      (prove! (aliases/verified? target (graph cut) uses parent (aliases/aliases (graph cut) parent)
                                                 #{} original trusted)))
                    (doseq [{:keys [owner] :as proof} claims]
                      (prove! (= proof (original #(check-claim prior (graph cut) owner))))
                      (verify! target trusted proof))))
                candidate)))
          (catch clojure.lang.ExceptionInfo error
            (when-not (contains? #{"graphden.input.offline-reader-paths" "input" "types" "compile"}
                                 (some-> error ex-data :type namespace))
              (throw error)))))
      plan)))
