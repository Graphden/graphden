(ns graphden.input.offline-nested-aliases
  "An inherited rename can target a descendant's field instead of a root member."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-verified-aliases :as aliases]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private address (juxt (juxt :fn-id :scope-path) :target-path))


(defn- destinations
  [graph owner parent label field]
  (let [sites (:readers (routes/supplied-reader-ownership graph owner label))
        inherited (keyword (get-in graph [:slot-map field :name]))
        entries (surface/surface-entries owner graph)
        omitted (set (:readers (routes/absent-reader-ownership graph owner)))
        token (Object.)]
    (prove! (and (seq sites) (= sites (:readers (routes/supplied-reader-ownership graph parent inherited)))))
    (mapv (fn [{:keys [uses slot-id callbacks item-id] :as site}]
            (prove! (and (= field slot-id) (seq uses) (empty? callbacks) (nil? item-id) (omitted site)
                         (every? #(routes/archived-supplied-read? graph owner (surface/translate-arguments entries {label %})
                                                                  field % uses site) [token nil])))
            uses)
          sites)))


(defn- relay
  [index owner via field input-alias row]
  (let [scope (:scope-path row)
        n (- (count scope) (count via))]
    (prove! (and (pos? n) (= via (subvec scope n))
                 (= owner (get-in index [:by-id (scope (dec n)) :ref-fn-id]))
                 (= ["projection" [field] []] (mapv row [:expression-kind :target-path :projection-scope-path]))
                 (= 1 (count (:projection-path row)))
                 (= (get-in index [:fields input-alias :name])
                    (get-in index [:fields (first (:projection-path row)) :name]))))
    (assoc row :scope-path (subvec scope 0 n) :target-path [input-alias])))


(defn- claim
  [index graph uses {:keys [fn-id slot-id id] :as writer}]
  (let [parent (one (get-in graph [:fn-map fn-id :parent-ids]))
        member (one (aliases/aliases graph fn-id))
        input-alias (:slot-id member)
        field (get-in index [:fields input-alias])
        label (keyword (:name field))
        raw (get-in index [:by-id id])
        public (surface/surface-names fn-id graph)]
    (prove! (and (= fn-id (:fn-id member)) (= slot-id (:source-slot-id field))
                 (= input-alias (paths/slot index fn-id (:name field)))
                 (= writer (get-in graph [:binding-by-fn-slot [fn-id slot-id]]))
                 (empty? (get-in graph [:children-by-fn fn-id]))
                 (= [fn-id [] [slot-id] false nil nil nil nil nil]
                    (mapv raw [:fn-id :scope-path :target-path :value-present :expression-kind :ref-fn-id :required :terminal :resolver-fn-id]))
                 (= (:type-override-fn-id writer) (:type-override-fn-id raw))
                 (or (nil? (:type-override-fn-id raw)) (= (:type-fn-id field) (:type-override-fn-id raw)))
                 (contains? (:accepted public) label) (= (:accepted public) (set (:names public)))))
    (let [paths (destinations graph fn-id parent label slot-id)
          scopes (sort (map #(first (scoped/replay-address uses [% []])) paths))
          [via & others] scopes
          rows (vals (:by-id index))
          edges (into #{} (keep #(when (= fn-id (:ref-fn-id %)) (:id %))) rows)
          overrides (filter #(and (= [slot-id] (:target-path %)) (some edges (:scope-path %))) rows)]
      (prove! (and (= (count scopes) (count (set scopes))) (or (empty? overrides) (empty? others))))
      {:owner fn-id :member (:id member) :public (:accepted public)
       :moves (into [(assoc raw :expression-kind "projection" :scope-path via
                            :projection-scope-path [] :projection-path [input-alias])]
                    (map (partial relay index fn-id via slot-id input-alias)) (sort-by :id overrides))
       :extra (mapv #(paths/project fn-id input-alias [% [slot-id]]) others)})))


(defn- install
  [plan index claims]
  (let [moved (into {} (map (juxt :id identity)) (mapcat :moves claims))
        origins (get-in plan [:mapping :binding-origins])
        prior (map #(get-in index [:by-id %]) (keys moved))
        free (apply dissoc origins (map address prior))
        rewrite (fn [key rows]
                  (prove! (= (zipmap (keys moved) (repeat 1)) (frequencies (filter moved (map key rows)))))
                  (mapv (fn [r]
                          (if-let [row (moved (key r))]
                            (merge r (select-keys row [:scope-path :target-path :expression-kind :projection-path :projection-scope-path]))
                            r)) rows))]
    (prove! (and (= (count moved) (count (mapcat :moves claims)) (count (set (map address (vals moved)))))
                 (every? #(= (:id %) (origins (address %))) prior)
                 (not-any? (comp free address) (vals moved))))
    (reduce (fn [p {:keys [stamp extra]}]
              (reduce #(ordinary/append-archived-projection %1 index stamp %2) p extra))
            (-> plan
                (assoc-in [:mapping :binding-origins] (into free (map (juxt address :id)) (vals moved)))
                (update-in [:additions :input-binding] (partial rewrite :id))
                (update-in [:additions :input-binding-version] (partial rewrite :input-binding-id)))
            claims)))


(defn- verify!
  [index trusted {:keys [public owner moves extra]}]
  (doseq [row (into moves extra)]
    (let [stored (get-in index [:by-id (:id row)])]
      (prove! (= row (select-keys stored (keys row))))
      (inputs/validate-row! (assoc index :bindings (:by-id index)) stored)))
  (doseq [id (distinct (map :fn-id moves))]
    (let [{:keys [analysis]} (compile/compile-stored (view/collect-frozen id index) id trusted)
          fields (get-in analysis [:public-input :root :fields])]
      (prove! (and (= :checked (:status analysis))
                   (or (not= owner id)
                       (and (= (count public) (count fields)) (= public (set (map :name fields)))
                            (not-any? (comp seq :fields) fields))))))))


(defn replay
  "Reuse the archived metadata row at the first proven use. Additional occurrences
   receive independent projections at the same revision."
  [source plan {:keys [graph latest cuts]} original trusted]
  (let [pending (group-by :code (:exceptions plan))
        owners (set (map :id (:rename-projection-required pending)))
        ids (set (map :id (:cross-reference-input pending)))
        current (when (and graph (seq owners) (seq ids)) (graph latest))
        writers (filter (fn [{:keys [fn-id id slot-id value-present ref-fn-id]}]
                          (and (owners fn-id) (ids id) (not value-present) (nil? ref-fn-id)
                               (some #(= slot-id (get-in current [:slot-map (:slot-id %) :source-slot-id]))
                                     (get-in current [:fn-slots-by-fn fn-id]))))
                        (:binding source))]
    (or
      (when (and graph (seq writers) (= 1 (count (:branch source))))
        (try
          (let [branch (:id (first (:branch source)))
                stamps {:branch branch :writers (group-by :binding-id (:binding-version source))
                        :functions (group-by :fn-id (:fn-version source))}
                before (revisions/structured-target-at source plan)
                at #(ordinary/index-target (before %) {})
                index (at latest)
                uses (scoped/list-uses source (:by-id index) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source)) branch)
                observe (fn [idx g b]
                          (let [stamp (ordinary/archived-writer-stamp stamps b)
                                row (get-in g [:binding-by-fn-slot [(:fn-id b) (:slot-id b)]])]
                            (prove! (and stamp (= b (dissoc row :author-id :author-label))
                                         (contains? cuts (:change-revision stamp))))
                            (assoc (original #(claim idx g uses row)) :stamp stamp)))
                by-id (into {} (map (juxt :id identity)) writers)
                claims (mapv #(observe index current %) (sort-by :id writers))
                candidate (install plan index claims)
                after (revisions/structured-target-at source candidate)
                solved (set (mapcat (fn [{:keys [owner moves]}]
                                      [[:rename-projection-required owner] [:cross-reference-input (:id (first moves))]]) claims))]
            (doseq [cut cuts
                    :let [active (filter #(<= (get-in % [:stamp :change-revision]) cut) claims)]
                    :when (seq active)]
              (let [prior (if (= latest cut) index (at cut))
                    target (ordinary/index-target (after cut) {})]
                (doseq [{:keys [stamp] :as proof} active]
                  (prove! (= proof (observe prior (graph cut) (by-id (:binding-id stamp)))))
                  (verify! target trusted proof))))
            (-> candidate
                (update-in [:mapping :proved-rename-memberships] (fnil into #{}) (map :member claims))
                (update :exceptions #(filterv (fn [issue] (not (solved ((juxt :code :id) issue)))) %))))
          (catch clojure.lang.ExceptionInfo error
            (when-not (contains? #{"graphden.input.offline-reader-paths" "graphden.input.source-env-routes" "input" "types" "compile"}
                                 (some-> error ex-data :type namespace))
              (throw error)))))
      plan)))


(defn- inherited-ports
  [graph target parent]
  (let [rows (get-in target [:bindings parent])
        [edge] (remove :public-root rows)
        ports (filter :public-root rows)]
    (prove! (and (= 3 (count rows)) (= 2 (count ports))
                 (= "ref" (:expression-kind edge)) (= [] (:scope-path edge))
                 (= (:id edge) (:id (one (get-in graph [:bindings-by-fn parent]))))
                 (= (:ref-fn-id edge) (:ref-fn-id (one (get-in graph [:bindings-by-fn parent]))))))
    (doseq [{:keys [scope-path target-path public-name]} ports]
      (let [field (one target-path)
            label (keyword public-name)
            reader (one (:readers (routes/supplied-reader-ownership graph parent label)))]
        (prove! (and (= scope-path [(:id edge)] (:uses reader))
                     (= (:fn-id reader) (:ref-fn-id edge))
                     (= field (:slot-id reader)) (= label (:name reader))
                     (empty? (:callbacks reader)) (nil? (:item-id reader))))))
    ports))


(defn- callback-claim
  [{:keys [graph target projected root histories timeline]} {:keys [id]}]
  (let [{:keys [fn-id target-path] :as row} (get-in target [:by-id id])
        params (get-in target [:fns fn-id :lambda-params])]
    (when (and (= 1 (count params)) (= "ref" (:expression-kind row))
               (= [] (:scope-path row)) (= [row] (get-in target [:bindings fn-id]))
               (empty? (get-in graph [:children-by-fn fn-id])))
      (let [parent (one (get-in target [:fns fn-id :parent-ids]))
            original (one (get-in graph [:bindings-by-fn fn-id]))
            field (one target-path)
            event (fn [key] (revisions/single-root-event root (projected key)))
            stamp (event id)
            signature (juxt :change-id :change-revision :created-at)
            single (fn [owner] (revisions/single-root-event root (get-in histories [:fn owner])))
            ports (inherited-ports graph target parent)
            bound (one (filter #(= target-path (:target-path %)) ports))
            free (one (remove #{bound} ports))
            via (:scope-path bound)
            argument (:target-path free)
            label (keyword (one params))
            entry (one (surface/public-free-entries fn-id graph))]
        (prove! (and (= [parent] (get-in graph [:fn-map fn-id :parent-ids]))
                     (= params (get-in graph [:fn-map fn-id :lambda-params])
                        (get-in graph [:fn-map parent :lambda-params]) (get-in target [:fns parent :lambda-params]))
                     (= id (:id original)) (= field (:slot-id original))
                     (= (signature stamp) (signature (revisions/single-root-event root (get-in histories [:binding id]))))
                     (not-any? row [:public-root :terminal :resolver-fn-id :type-override-fn-id])
                     (or (= (:ref-fn-id original) (:ref-fn-id row))
                         (and (:list-append original) (nil? (:ref-fn-id original))))
                     (= label (:ext-name entry) (keyword (:public-name free)))
                     (= [(:slot-id entry)] argument)
                     (every? (:reader-isolated? @timeline) [fn-id parent])
                     stamp (:change-id stamp)
                     (every? #(= (signature stamp) (signature (event %))) (into via (map :id ports)))
                     (every? #(= (:change-id stamp) (:change-id (single %))) [fn-id parent])))
        {:owner fn-id :stamp stamp :public #{label}
         :moves [(assoc row :scope-path via)]
         :extra [{:id (migration/derived-id :public-root fn-id via argument) :fn-id fn-id
                  :public-root true :public-name (name label) :scope-path via :target-path argument :value-present false}]}))))


(defn callbacks
  "Bind the captured input of a unary callback at its inherited reader.
   Retain the other input as the callback's sole named argument."
  [{:keys [target] :as ctx} plan {:keys [resolve-plan trusted]}]
  (let [unsupported? #(contains? #{::paths/unsupported ::routes/unsupported} (:type (ex-data %)))
        proposal (fn [issue]
                   (when (= :cross-reference-input (:code issue))
                     (try (callback-claim ctx issue)
                          (catch clojure.lang.ExceptionInfo e (when-not (unsupported? e) (throw e))))))
        claims (keep proposal (:exceptions plan))]
    (or (when (seq claims)
          (try
            (let [candidate (install plan target claims)
                  after (:target (resolve-plan candidate))
                  ids (set (map (comp :id first :moves) claims))]
              (prove! after)
              (doseq [proof claims] (verify! after trusted proof))
              (update candidate :exceptions
                      #(filterv (fn [{:keys [code id]}] (not (and (= :cross-reference-input code) (ids id)))) %)))
            (catch clojure.lang.ExceptionInfo e
              (when-not (or (unsupported? e) (#{"input" "types" "compile"} (some-> e ex-data :type namespace)))
                (throw e)))))
        plan)))
