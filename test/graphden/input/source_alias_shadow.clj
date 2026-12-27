(ns graphden.input.source-alias-shadow
  "Replay a renamed inherited field whose original positional and named
   readers use different precedence when both caller values are supplied."
  (:require
    [clojure.edn :as edn]
    [clojure.set :as set]
    [graphden.input.context :as context]
    [graphden.input.inheritance :as inh]
    [graphden.input.migration :as migration]
    [graphden.input.module :as mod]
    [graphden.input.source-mapping :as mapping]
    [graphden.input.source-reader-writers :as writers]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.types.core :as types]))


(defn- reject!
  [owner]
  (throw (ex-info "Cannot prove inherited alias precedence"
                  {:type :input/source-snapshot :code :unproved-inherited-projection :fn-id owner})))


(def ^:private donors
  {["core.logic" :if] ['{:test :any :then a :else b} '[:union a b]]
   ["core.collections" :contains?] ['{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any} :bool]
   ["core.collections" :get] ['{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any} :any]})


(def donor-ids (mapv (partial apply ids/fn-id) (keys donors)))


(defn optional-value-rows
  "Read an optional input through the native lookup's lazy default."
  [row scope path field]
  (let [get-id (ids/fn-id "core.collections" :get)
        input-read (row scope path {:expression-kind "ref" :ref-fn-id get-id})
        usage (conj scope (:id input-read))]
    [input-read
     (row usage [(ids/slot-id get-id :coll)] {:expression-kind "value" :value-present true :value {}})
     (row usage [(ids/slot-id get-id :key)] {:expression-kind "value" :value-present true :value :missing})
     (row usage [(ids/slot-id get-id :default)] {:expression-kind "projection"
                                                 :projection-scope-path [] :projection-path [field]})]))


(defn empty-list-default-rows
  "Deliver an optional list to an original consumer that expects a list."
  [row scope path field]
  (let [coalesce (ids/fn-id "core.logic" :coalesce)
        input (row scope path {:expression-kind "ref" :ref-fn-id coalesce})
        usage (conj scope (:id input))]
    [input
     (row usage [(ids/slot-id coalesce :value)] {:expression-kind "projection"
                                                 :projection-scope-path [] :projection-path [field]})
     (row usage [(ids/slot-id coalesce :default)] {:expression-kind "value" :value-present true :value []})]))


(defn presence-selection-rows
  "Select an already declared value by presence in a record of optional fields."
  [row {:keys [destination record key preferred fallback]}]
  (let [iff (ids/fn-id "core.logic" :if)
        has (ids/fn-id "core.collections" :contains?)
        picker (row [] [destination] {:expression-kind "ref" :ref-fn-id iff})
        parent [(:id picker)]
        probe (row parent [(ids/slot-id iff :test)] {:expression-kind "ref" :ref-fn-id has})
        usage (conj parent (:id probe))
        project (fn [id] {:expression-kind "projection" :projection-scope-path [] :projection-path [id]})]
    (into [picker probe
           (row parent [(ids/slot-id iff :then)] (project preferred))
           (row parent [(ids/slot-id iff :else)] (project fallback))
           (row usage [(ids/slot-id has :key)] {:expression-kind "value" :value-present true :value key})]
          (optional-value-rows row usage [(ids/slot-id has :coll)] record))))


(defn- child-snapshot
  [snapshot graph parent owner supplied ambient occupied {:keys [preferred ambient-fallback?]}]
  (let [pfield (ids/slot-id parent ambient)
        afield (ids/slot-id owner supplied)
        ptype (get-in snapshot [:fields pfield :type-fn-id])
        schild (get-in graph [:fn-map owner])
        source (get-in graph [:slot-map afield])
        input (assoc (migration/input-type-record schild) :kind :fn)
        shadow (ids/slot-id owner :_selected)
        fallback (ids/slot-id owner :_fallback)
        record (ids/slot-id owner :_presence)
        source-type (if-let [n (get-in snapshot [:fns ptype :name])] (keyword n)
                            (some #(when (= ptype (val %)) (key %)) (ids/primitive-fn-ids)))
        shape (array-map :preferred {:type source-type :required false} :tag :bool)
        record-rows (parse/inline-record-rows-for-return-type shape {source-type ptype})
        record-fn (some #(when (= :fn (:kind %)) %) record-rows)
        record-type (:id record-fn)
        member (ids/slot-id record-type :preferred)
        tag (ids/slot-id record-type :tag)
        source-form (fn [id name type] {:id id :kind :slot :name (clojure.core/name name) :type-fn-id type :required false})
        few (cond-> [(source-form fallback :_fallback ptype)]
              ambient-fallback? (conj (source-form shadow :_selected ptype) (source-form record :_presence record-type)))
        get-member (fn [declaring idx field] {:kind :fn-slot :id (ids/fn-slot-id declaring (:id field)) :fn-id declaring :slot-id (:id field) :position idx})
        record-fields (filterv #(= :slot (:kind %)) record-rows)
        child-members (into (get-in graph [:fn-slots-by-fn owner]) (map-indexed #(get-member owner (inc %1) %2) few))
        with-fields (-> snapshot
                        (assoc-in [:fns owner] (assoc schild :input-type-fn-id (:id input)))
                        (assoc-in [:fns (:id input)] input)
                        (cond-> ambient-fallback? (assoc-in [:fns record-type] record-fn))
                        (update :fields into (map (juxt :id identity)) (concat (when ambient-fallback? record-fields) few [source]))
                        (assoc-in [:members owner] child-members)
                        (assoc-in [:members (:id input)]
                                  (mapv (partial migration/input-membership-record schild)
                                        (concat child-members (mapcat #(get-in graph [:fn-slots-by-fn (:id %)])
                                                                      (tree-seq (comp seq :parent-ids)
                                                                                (fn [r] (map #(get-in graph [:fn-map %]) (:parent-ids r)))
                                                                                (get-in graph [:fn-map parent]))))))
                        (cond-> ambient-fallback? (assoc-in [:members record-type] (filterv #(= :fn-slot (:kind %)) record-rows))))
        row (fn [uses dest expr]
              (let [id (cond
                         (empty? uses) (if (= 1 (count dest)) (ids/binding-id owner (first dest)) (migration/derived-id :selection owner uses dest))
                         (= "projection" (:expression-kind expr)) (migration/derived-id :forwarded-field owner uses (first dest))
                         (and (= "value" (:expression-kind expr)) (= 3 (count uses))) (migration/derived-id :scoped-literal-read owner uses (first dest))
                         :else (ids/binding-id owner (first dest)))]
                (merge {:id id :fn-id owner :scope-path uses :target-path dest :kind :input-binding :value-present false} expr)))
        proj (fn [dest] {:expression-kind "projection" :projection-scope-path [] :projection-path [dest]})
        valx (fn [v] {:expression-kind "value" :value-present true :value v})
        anchor (get-in graph [:slot-map pfield])
        origin-row (get-in graph [:binding-by-fn-slot [owner pfield]])
        old-members (get-in graph [:fn-slots-by-fn owner])
        _ (when-not (and (= [parent] (:parent-ids schild))
                         (= [afield (name supplied) pfield] ((juxt :id :name :source-slot-id) source))
                         (= ptype (:type-fn-id source) (:type-fn-id anchor))
                         (false? (:required source)) (= [afield] (mapv :slot-id old-members))
                         (= (ids/fn-slot-id owner afield) (:id (first old-members)))
                         (= [origin-row] (get-in graph [:bindings-by-fn owner]))
                         (= [owner pfield (ids/binding-id owner pfield)] ((juxt :fn-id :slot-id :id) origin-row))
                         (false? (:value-present origin-row))
                         (not-any? some? (map origin-row [:value :type-override-fn-id :ref-fn-id :resolver-fn-id :required :description
                                                          :terminal :list-closed :list-append :override-kind]))
                         (not-any? #(or (get-in graph [:slot-map (:id %)]) (get-in snapshot [:fields (:id %)])) few))
            (reject! owner))
        replacements (for [{:keys [row]} occupied :when (preferred (writers/original-occurrence graph ((juxt :scope-path :target-path) row)))]
                       (-> row (assoc :id (migration/derived-id :forwarded-field owner (:scope-path row) (first (:target-path row)))
                                      :fn-id owner :projection-path [(if ambient-fallback? shadow fallback)])))
        alias-id (ids/binding-id owner pfield)
        rows (concat replacements
                     (optional-value-rows row [] [fallback] afield)
                     [(assoc (row [] [pfield] (dissoc (proj fallback) :expression-kind)) :id alias-id)]
                     (when ambient-fallback?
                       (into [(row [] [record member] (proj afield)) (row [] [record tag] (valx true))]
                             (presence-selection-rows row {:destination shadow :record record :key :preferred
                                                           :preferred fallback :fallback pfield}))))
        extended (update with-fields :bindings into (map (juxt :id identity)) rows)]
    (when-not (and (= (count rows) (count (set (map :id rows))))
                   (every? (fn [table]
                             (every? (fn [[id stored]] (migration/same-edn? stored (get-in extended [table id])))
                                     (get snapshot table))) [:fns :fields :members :bindings]))
      (reject! owner))
    extended))


(defn- source-replay
  [before after parent-entry original graph owner snapshot-id]
  (let [p (:identity parent-entry) form (select-keys original [:name :parent :description :return-type])
        name-of #(keyword (get-in after [:fields % :name]))
        parent-args (get-in parent-entry [:legacy :arguments])
        inherited (into {} (map (fn [proof] [(get-in proof [:row :scope-path]) proof]))
                        (mapcat (fn [{:keys [forwarded-certificates scoped-copies scope-certificate]}]
                                  (or (seq forwarded-certificates) (when scope-certificate (cons scope-certificate scoped-copies)))) parent-args))
        own (get-in after [:fns owner])
        [parent-id] (:parent-ids own)
        _ (when-not (= p parent-id) (reject! owner))
        input-id (:input-type-fn-id own)
        rows (filterv #(= owner (:fn-id %)) (vals (:bindings after)))
        by-id (into {} (map (juxt :id identity)) rows)
        local (into {} (for [r rows :when (empty? (:scope-path r))] [(:target-path r) r]))
        root [owner []]
        paths (fn [r]
                (let [prefix (mapv by-id (:scope-path r))]
                  (if (every? some? prefix)
                    (into (mapv (comp name-of first :target-path) prefix) (map name-of (:target-path r)))
                    (:public-path (inherited (:scope-path r))))))
        names (into {} (for [[id r] (:fns after) :when (and (string? (:namespace-id r)) (:name r))]
                         [(keyword (:namespace-id r) (:name r)) id]))
        refname (set/map-invert names)
        transfer (fn [edge] (assoc-in edge [:from 0 0] owner))
        field-owner (fn [id]
                      (some (fn [[_ m]]
                              (when (some #(and (= id (:slot-id %))
                                                (= id (ids/slot-id (:fn-id %) (name-of id)))) m)
                                (:fn-id (first m)))) (:members after)))
        certs (into {} (for [r rows :when (seq (:scope-path r))
                             :let [path (paths r) uses (:scope-path r)
                                   inherited (inherited uses)
                                   target (first (:target-path r))
                                   edges (if inherited
                                           (mapv transfer (:edges inherited))
                                           (mapv (fn [i bid]
                                                   (let [x (by-id bid)]
                                                     {:from [[owner (subvec uses 0 i)] (:target-path x)] :origin-fn-id owner
                                                      :name (name-of (first (:target-path x))) :target-fn-id (:ref-fn-id x)
                                                      :binding-id (:id x)}))
                                                 (range) uses))
                                   proj (= "projection" (:expression-kind r))]]
                         [path (cond-> {:snapshot-id snapshot-id
                                        :owner-parents [p] :address [[owner uses] [target]]
                                        :public-path path :field-owner (or (:field-owner inherited) (field-owner target))
                                        :edges edges :row r :nested-reader? true}
                                 proj (assoc :source-names (mapv name-of (:projection-path r)))
                                 (and (= "value" (:expression-kind r)) (= 3 (count uses)))
                                 (assoc :copy-of (ids/binding-id owner target)))]))
        inherited-refs (into {} (for [[_ {:keys [edges]}] certs :let [e (first edges)] :when (not= owner (:origin-fn-id e))]
                                  [(:binding-id e) {:fn-id (:origin-fn-id e) :slot-id (first (second (:from e))) :ref-fn-id (:target-fn-id e)}]))
        expr (fn [r]
               (case (:expression-kind r)
                 "value" [:value (:value r)]
                 "ref" [:ref (refname (:ref-fn-id r))]
                 "projection" [:project (mapv name-of (:projection-path r))]
                 nil {:default [:project (mapv name-of (:projection-path r))]}))
        cfg (into {} (for [r rows :when (nil? (:expression-kind r))] [(paths r) (expr r)]))
        draft (reduce (fn [d r]
                        (if-not (:expression-kind r) d
                                (let [path (paths r)]
                                  (if (empty? (:scope-path r))
                                    (assoc-in d (into [:bind] path) (expr r))
                                    (assoc-in d [:bind path] (expr r))))))
                      (assoc form :configure cfg) rows)
        members (get-in after [:members owner])
        domain (fn [id]
                 (let [fk (get-in after [:fields id :type-fn-id]) row (get-in after [:fns fk])]
                   (cond
                     (:name row) (keyword (:name row))
                     (seq (get-in after [:members fk])) (into {} (for [m (get-in after [:members fk])
                                                                       :let [cid (:slot-id m) child-fk (get-in after [:fields cid :type-fn-id])]]
                                                                   [(name-of cid) (let [t (or (some #(when (= child-fk (val %)) (key %)) (ids/primitive-fn-ids))
                                                                                              (keyword (get-in after [:fns child-fk :name])))]
                                                                                    (if (get-in after [:fields cid :required]) t {:type t :required false}))]))
                     :else (some #(when (= fk (val %)) (key %)) (ids/primitive-fn-ids)))))
        draft (assoc draft :input (into {} (for [{:keys [slot-id]} members] [(name-of slot-id) {:type (domain slot-id) :required false}])))
        local-added (vec (concat (for [[id row] (:fns after) :when (not (contains? (:fns before) id))] row)
                                 (for [[id row] (:fields after) :when (not (contains? (:fields before) id))] row)
                                 (for [[id ms] (:members after) :when (not (contains? (:members before) id)) m ms] m)))
        parent-fields (into {} (map (juxt :id identity)) (get-in parent-entry [:v2 :contract :fields]))
        build-field (fn build-field
                      [f decl]
                      (let [t (if (and (map? decl) (contains? decl :type)) (:type decl) decl)]
                        (if (and (map? t) (seq (:fields f)))
                          (let [children (mapv #(build-field % (get t (:name %))) (:fields f))]
                            (assoc f :fields children :declaration decl :type (into {} (map (juxt :name :type)) children)))
                          (assoc f :type t :declaration decl))))
        storage-fields (get-in (inh/declared-view (context/build-context after) owner) [:contract :fields])
        fields (mapv (fn [f] (or (parent-fields (:id f)) (build-field f (get-in draft [:input (:name f)])))) storage-fields)
        contract {:type-id input-id :fields fields :type (into {} (map (juxt :name :type)) fields)}
        old-members (mapcat #(get-in graph [:fn-slots-by-fn %]) (inh/declaration-order (context/build-context after) owner))
        mapping (mapping/identity-mapping {owner old-members} (get-in graph [:bindings-by-fn owner]))
        ctx {:fn-id owner :scope root :input-type-id input-id :contract contract :declaration-records local-added
             :binding-id (fn [scope path] (when (= root scope) (:id (get local path))))
             :origin-ledger {:source-owner owner :mapping mapping} :name->id names :scoped-inputs certs :inherited-scoped-refs inherited-refs}
        options {:context-for (constantly ctx)}
        module {:input-format 2 :namespace (:namespace original) :fns [draft]}
        parsed (mod/parse-module-v2 module options)
        reread (mod/parse-module-v2 (edn/read-string (pr-str (mod/emit-module-v2 parsed options))) options)
        v2 (first (:definitions reread))]
    (when-not (and (= (set (map #(dissoc % :org-id :expression-kind) rows))
                      (set (map #(dissoc % :org-id :expression-kind) (:bindings v2))))
                   (= (mapv :expression-kind (sort-by :id rows)) (mapv :expression-kind (sort-by :id (:bindings v2))))) (reject! owner))
    {:proposed draft :v2 v2}))


(defn prepare
  [package owner definition parent-proof roots freeze]
  (let [graph (:legacy-graph package)
        original (:source definition)
        [[field spec] & more] (:args original)
        exposed (:as spec)
        parent (:identity parent-proof)
        proofs (get-in parent-proof [:v2 :scoped-inputs])
        slot (when (simple-keyword? field) (ids/slot-id parent field))
        fixed (filterv #(= [slot] (get-in % [:row :projection-path])) (vals proofs))
        occurrences (mapv #((juxt :scope-path :target-path) (:row %)) fixed)
        declared (some #(when (= slot (:id %)) %) (get-in parent-proof [:v2 :contract :fields]))]
    (when (and (map? spec) graph declared (empty? more) (seq fixed)
               (= owner (:identity definition) (ids/fn-id (:namespace original) (:name original)))
               (= parent (get-in package [:prepared :name->id (:parent original)]))
               (every? (fn [{:keys [row]}]
                         (and (= parent (:fn-id row)) (= "projection" (:expression-kind row))
                              (seq (:scope-path row)) (= 1 (count (:target-path row))) (= [] (:projection-scope-path row))
                              (not-any? some? (map row [:type-override-fn-id :required :description :terminal])))) fixed)
               (::writers/incoming graph) (empty? (get-in graph [:children-by-fn owner]))
               (= #{:as} (set (keys spec))) (simple-keyword? exposed)
               (simple-keyword? (:type declared))
               (= :authored-source-equivalent (:verification parent-proof))
               (every? #{:namespace :name :parent :description :args :source-file} (keys original))
               (every? (fn [[[ns-name name] wanted]]
                         (let [id (ids/fn-id ns-name name) sig (roots id)]
                           (= [id ns-name name (first wanted) (second wanted) #{}]
                              ((juxt :fn-id :namespace :name :args :return :effects) sig)))) donors))
      (when-let [preferred (writers/split-alias-occurrences graph parent owner exposed field occurrences)]
        (let [frozen (freeze (into [parent] donor-ids))
              ctx (:context frozen)
              type (:type declared)
              fk (get-in graph [:slot-map slot :type-fn-id])
              _ (when-not (and (= fk (:type-id declared) (or (get (ids/primitive-fn-ids) type) (get-in ctx [:alias-ids type])))
                               (context/call-with-types ctx #(types/subtype? :null (types/resolve-alias type))))
                  (reject! owner))
              tables (select-keys ctx [:fns :fields :members :bindings])
              extended (child-snapshot tables graph parent owner exposed field fixed preferred)
              result (source-replay tables extended parent-proof original graph owner (get-in frozen [:context :snapshot-id]))]
          (merge (dissoc definition :blockers) result
                 {:inherited-alias-shadow? true :status :supported :verification :authored-source-equivalent}))))))
