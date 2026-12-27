(ns graphden.input.offline-service-indexes
  "Recover the two indexes over one branch-local service function query."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.list-builder :as builder]
    [graphden.input.list-constructor-receipt :as receipt]
    [graphden.input.migration :as migration]
    [graphden.input.offline-form-captures :as forms]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as reader-paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.util.ns-path :as ns-path]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private execution (partial ids/fn-id "app.execution"))
(def ^:private data (execution :_list-services-data))
(def ^:private services (execution :_partial-service-popover-services))
(def ^:private running (execution :enrich-running))
(def ^:private factory (ids/fn-id "app.routes" :api-services-list))
(def ^:private resolver (execution :_list-services-fn-rows))
(def ^:private versions (execution :_list-services-fn-versions))
(def ^:private parent (ids/fn-id "storage.versioned" :resolve-fn-rows))
(def ^:private base (ids/fn-id "storage.versioned" :resolve-versioned-rows))
(def ^:private storage (ids/slot-id (ids/fn-id "storage.protocol" :storage-query-call) :storage-query))
(def ^:private service-id (ids/slot-id running :service-id))
(def ^:private indexes [(execution :_list-services-fn-names) (execution :_list-services-fn-namespaces)])
(def ^:private pairs [(execution :_list-services-fn-id-name-pairs) (execution :_list-services-fn-id-ns-pairs)])
(def ^:private sites {data :storage-query services :storage-query running :service-id})
(def ^:private stamps [:branch-id :change-id :change-revision :created-at :author-id :author-label])
(def ^:private address (juxt (juxt :fn-id :scope-path) :target-path))


(defn- prove!
  [ok]
  (when-not ok (throw (ex-info "Unproved service index" {:type ::unproved}))))


(defn- only
  [[one & more]]
  (prove! (and one (empty? more)))
  one)


(defn- reader-paths
  [graph owner k]
  (let [marker (Object.)
        supplied (surface/translate-arguments (surface/surface-entries owner graph) {k marker})
        readers (:readers (routes/supplied-reader-ownership graph owner k))
        selected (filterv (fn [{:keys [uses slot-id] :as r}]
                            (routes/archived-supplied-read? graph owner supplied slot-id marker uses r)) readers)]
    (prove! (and (= {:names [k] :accepted #{k}} (surface/surface-names owner graph))
                 (= (if (= owner running) 9 5) (count selected))
                 (every? #(and (empty? (:callbacks %)) (= k (:name %))) selected)))
    (set (map (juxt :uses (comp vector :slot-id)) selected))))


(defn- direct
  [index owner key]
  (only (filter #(and (empty? (:scope-path %))
                      (= (name key) (get-in index [:fields (only (:target-path %)) :name])))
                (get-in index [:bindings owner]))))


(defn- shape
  [index]
  (let [edge (partial direct index)
        version (edge resolver :version-rows)
        older (edge parent :version-rows)
        branch (edge resolver :branch-chain)
        where (edge versions :where)
        zip (:ref-fn-id where)
        vals-edge (edge zip :vals)
        list-id (:ref-fn-id vals-edge)
        first-item (edge list-id :item-0)
        second-item (edge list-id :item-1)
        list-input (get-in index [:fns list-id :input-type-fn-id])
        private (into [resolver versions zip] (concat indexes pairs))
        literals [(edge parent :version-data-fields) (edge parent :version-id-field)]
        uses (mapv #(edge % :from) indexes)
        sources (mapv #(edge % :coll) pairs)]
    (prove! (and (= [parent] (get-in index [:fns resolver :parent-ids]))
                 (= [base] (get-in index [:fns parent :parent-ids]))
                 (= versions (:ref-fn-id version))
                 (= (ids/primitive-fn-id :sequence)
                    (get-in index [:fields (only (:target-path version)) :type-fn-id])
                    (get-in index [:fields (only (:target-path older)) :type-fn-id]))
                 (= (ids/fn-id "storage.branches" :current-branch-chain)
                    (:ref-fn-id branch) (:ref-fn-id second-item))
                 (= (execution :_list-services-fn-ids) (:ref-fn-id first-item))
                 (= [:fn-id :branch-id] (:value (edge zip :keys)))
                 (= "fn-version" (:value (edge versions :entity-type)))
                 (= :fn-id (:value (second literals))) (every? :value-present literals)
                 (= pairs (mapv :ref-fn-id uses))
                 (= [resolver resolver] (mapv :ref-fn-id sources))
                 (= [3 2 2 2 2 2 2 2] (mapv #(count (get-in index [:bindings %])) (conj private list-id)))
                 (every? #(and (= "ref" (:expression-kind %)) (not-any? % [:resolver-fn-id :type-override-fn-id :terminal]))
                         (concat uses sources [branch version first-item second-item where vals-edge]))
                 (receipt/append-only? (get-in index [:fns list-id :constraint]))
                 (= (mapv str [zip (only (:target-path vals-edge)) (:id vals-edge)])
                    (mapv (get-in index [:fns list-id :constraint]) [1 2 7]))))
    {:nodes private :list-id list-id :list-input list-input :zip zip :vals-edge vals-edge :literals literals
     :version version :older older :branch branch :where where :first-item first-item :second-item second-item
     :uses uses :sources sources}))


(defn- local
  [id]
  (migration/derived-id :service-index-instance id))


(defn- copy-id
  [id]
  (migration/derived-id :service-index-edge id))


(defn- projection
  [owner via target field]
  {:id (migration/derived-id :service-index-read owner via target)
   :fn-id owner :scope-path via :target-path target :expression-kind "projection"
   :projection-scope-path [] :projection-path [field] :value-present false})


(defn- private-query
  "A caller of resolve-fn-rows would inherit the unfiltered version query.
   Specialize its parent with the two original constants, the service version
   filter, and one shared branch chain. Keep existing parent edges intact."
  [index {:keys [nodes list-id list-input zip vals-edge literals version older branch where first-item second-item sources]}]
  (let [builder-id (:builder-id (builder/origin (local zip) (only (:target-path vals-edge)) (copy-id (:id vals-edge))))
        input-id (:id (migration/input-type-record {:id builder-id}))
        members (get-in index [:members list-input])
        field #(ids/slot-id builder-id (get-in index [:fields % :name]))
        ids (assoc (zipmap nodes (map local nodes)) list-id builder-id list-input input-id)
        copy-fn (fn [id]
                  (cond-> (assoc (get-in index [:fns id]) :id (ids id))
                    (= id resolver) (assoc :parent-ids [base])
                    (= id list-id) (assoc :input-type-fn-id input-id)
                    (= id list-id) (assoc-in [:constraint 1] (str (local zip)))
                    (= id list-id) (assoc-in [:constraint 7] (str (copy-id (:id vals-edge))))
                    (not (#{list-id list-input} id)) (assoc :name (str "_private-service-" id) :anonymous-hash nil)))
        copy-edge (fn [{:keys [id fn-id ref-fn-id] :as row}]
                    (prove! (and (empty? (:scope-path row)) (or ref-fn-id (:value-present row))))
                    (cond-> (assoc row :id (copy-id id) :fn-id (get ids fn-id (local resolver)))
                      (ids ref-fn-id) (assoc :ref-fn-id (ids ref-fn-id))
                      (= row version) (assoc :target-path (:target-path older))
                      (= row first-item) (update :target-path #(mapv field %))))
        originals (concat literals [first-item] (remove (set sources) (mapcat (:bindings index) nodes)))
        link (projection (local resolver) (mapv (comp copy-id :id) [version where vals-edge])
                         [(field (only (:target-path second-item)))] (only (:target-path branch)))]
    {:fn (mapv copy-fn (sort (keys ids)))
     :fn-slot (mapv #(let [slot (field (:slot-id %))]
                       (assoc % :id (ids/fn-slot-id input-id slot) :fn-id input-id :slot-id slot)) members)
     :slot (mapv #(assoc (get-in index [:fields (:slot-id %)]) :id (field (:slot-id %))) members)
     :input-binding (conj (mapv copy-edge originals) link)
     :origins (merge (into {} (map (fn [[a b]] [b a]) ids))
                     (into {} (map #(vector (copy-id (:id %)) (:id %))) originals)
                     {(:id link) (:id second-item)})}))


(defn- service-inputs
  [index lists paths {:keys [uses sources zip list-id]} owner]
  (let [field (ids/slot-id owner :function-rows)
        input (get-in index [:fns owner :input-type-fn-id])
        start (inc (reduce max -1 (map :position (get-in index [:members input]))))
        writer {:id (ids/binding-id owner field) :fn-id owner :scope-path [] :target-path [field]
                :expression-kind "ref" :value-present false :ref-fn-id (local resolver)}
        consumers (mapv #(direct index owner %) [:names :nss])
        prefixes (mapv (fn [a b c] (mapv :id [a b c])) consumers uses sources)
        coll-links (mapv #(projection owner [(first %1) (copy-id (second %1))] (:target-path %2) field)
                         prefixes sources)
        translated (for [[via fields] (paths owner)
                         :let [[path] (scoped/replay-address lists [via fields])
                               prefix (vec (take 3 path))]]
                     (do (prove! (= fields [storage]))
                         (if (some #{prefix} prefixes)
                           (into [(:id writer)] (map #(if (#{resolver versions zip list-id} (get-in index [:by-id % :fn-id]))
                                                        (copy-id %) %)) (drop 3 path))
                           path)))
        storage-paths (frequencies translated)]
    (prove! (and (= indexes (mapv :ref-fn-id consumers))
                 (= [1 2 2] (sort (vals storage-paths)))
                 (= 2 (count (filter #(= (:id writer) (first %)) (keys storage-paths))))))
    {:slot [{:id field :name "function-rows" :type-fn-id (ids/primitive-fn-id :sequence) :required true}]
     :fn-slot (mapv #(hash-map :id (ids/fn-slot-id input %1) :fn-id input :slot-id %1 :position %2)
                    [field storage] [start (inc start)])
     :input-binding (into (conj coll-links writer)
                          (map #(projection owner % [storage] storage)) (sort (keys storage-paths)))}))


(defn- stamped
  [plan {:keys [origins] :as rows} activation]
  (let [row-versions (group-by :fn-id (concat (get-in plan [:changes :fn-version]) (get-in plan [:additions :fn-version])))
        bindings (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
        event (fn [id] (or activation (only (row-versions (get origins id id)))))
        version (fn [type row stamp]
                  (prove! (and (nil? (:deleted-at stamp)) (:change-id stamp)))
                  (assoc (merge (select-keys stamp stamps) row)
                         type (:id row) :id (migration/derived-id :service-index-version type (:id row) (:id stamp))))
        identity-row #(dissoc % :author-id :author-label)
        input (fn [id] (when-let [source (origins id)] (only (bindings source))))]
    (-> rows
        (dissoc :origins)
        (update :fn #(mapv identity-row %))
        (update :fn-slot #(mapv identity-row %))
        (update :input-binding #(mapv identity-row %))
        (assoc :fn-version (mapv #(version :fn-id (dissoc % :namespace-id :org-id :parent-ids :branch-local?) (event (:id %))) (:fn rows))
               :fn-slot-version (mapv #(version :fn-slot-id (dissoc % :org-id) (event (:fn-id %))) (:fn-slot rows))
               :input-binding-version (mapv #(ordinary/projection-version
                                               (or activation (input (:id %)) (event (:fn-id %)))
                                               (dissoc % :org-id)) (:input-binding rows))))))


(defn- install-indexes
  [source plan index paths spec lists activation]
  (let [running-edges (mapv (fn [p]
                              (let [[via target] (scoped/replay-address lists p)]
                                (projection running via target service-id))) (when-not activation (sort (paths running))))
        rows (merge-with into (private-query index spec)
                         (service-inputs index lists paths spec data)
                         (service-inputs index lists paths spec services)
                         {:input-binding running-edges})
        additions (stamped plan rows activation)
        ids (map :id (mapcat val additions))
        added (set ids)
        names (set (keep #(when (:name %) [(:namespace-id %) (:name %)]) (:fn additions)))
        addresses (set (map address (:input-binding additions)))
        redirect (into {} (for [owner [data services] key [:names :nss]
                                :let [edge (direct index owner key)]]
                            [(:id edge) (local (:ref-fn-id edge))]))
        redirected (fn [row] (assoc row :ref-fn-id (redirect (:id row))))
        rewrite (fn [foreign records]
                  (prove! (= 4 (count (filter #(redirect (foreign %)) records))))
                  (mapv #(if-let [id (redirect (foreign %))] (assoc % :ref-fn-id id) %) records))]
    (prove! (and (= (count ids) (count added))
                 (= (count addresses) (count (:input-binding additions)))
                 (not-any? (comp addresses address) (vals (:by-id index)))
                 (not-any? (get-in plan [:mapping :binding-origins]) addresses)
                 (not-any? (comp names (juxt :namespace-id :name)) (vals (:fns index)))
                 (not-any? (comp added :id)
                           (mapcat #(concat (source %) (get-in plan [:additions %])) (keys additions)))))
    (-> plan
        (update-in [:additions :input-binding] #(rewrite :id %))
        (update-in [:additions :input-binding-version]
                   (fn [records]
                     (if activation
                       (into records (map #(ordinary/projection-version activation (redirected (dissoc (get-in index [:by-id %]) :author-id :author-label))))
                             (sort (keys redirect)))
                       (rewrite :input-binding-id records))))
        (update :additions #(merge-with into % additions))
        (update-in [:mapping :binding-origins] into (map (juxt address :id)) (:input-binding additions)))))


(defn- check-compiled!
  [index trusted owner claims]
  (let [{:keys [analysis]} (compile/compile-stored (view/collect-frozen owner index) owner trusted)
        {:keys [public-input scopes]} analysis
        [path leaf] (only (filter #(= :input-field (:kind (val %))) (:routes public-input)))
        expected (if (= owner factory) [:items :item-1 :map :value :handler :data :storage-query] [(sites owner)])]
    (prove! (and (= :checked (:status analysis))
                 (= [[(first expected) true]] (mapv (juxt :name :required-now?) (get-in public-input [:root :fields])))
                 (= path expected) (:whole-bindable? leaf)
                 (= (if (= owner running) service-id storage) (:origin-field-id leaf))))
    (doseq [{:keys [writer member reads]} (filter #(= owner (:owner %)) claims)
            :let [origin [[owner []] [(:slot-id member)]]]]
      (prove! (= writer (get-in scopes [[] :bindings origin :binding-id])))
      (doseq [{:keys [id scope-path target-path]} reads
              :let [node (get-in scopes [scope-path :bindings [[owner scope-path] target-path]])]]
        (prove! (and (= id (:binding-id node)) (= origin (get-in node [:reference :source]))))))))


(defn- archived
  [graph]
  (prove! (= {:names [] :accepted #{}} (surface/surface-names factory graph)))
  (into {} (for [[owner k] sites] [owner (reader-paths graph owner k)])))


(defn- replay-group
  [source plan {:keys [births latest cuts graph] :as history} with-original trusted writers]
  (let [birth (births data)
        before (revisions/structured-target-at source plan)
        index (ordinary/index-target (before latest) {})
        spec (shape index)
        family (into [running data services factory] (:nodes spec))
        paths (with-original #(archived (graph latest)))
        claims (with-original #(forms/unary-reference-claims source index history writers))
        claimed (ordinary/install-group source plan claims some?)]
    (prove! (and claimed (pos-int? birth) (= #{birth} (set (map births family)))
                 (contains? cuts latest) (= 1 (count (:branch source))) (empty? (:branch-merge source))
                 (nil? (get-in source [:branch 0 :base-branch-id]))
                 (every? (comp empty? :heirs) claims)
                 (= {data #{"rows" "names" "nss"} services #{"names" "nss"}}
                    (update-vals (group-by :owner claims) #(set (map :name %))))))
    (let [lists (scoped/list-uses source (:by-id index) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                  (get-in source [:branch 0 :id]))
          candidate (install-indexes source claimed index paths spec lists nil)
          after (revisions/structured-target-at source candidate)
          owners (into family (map :id)
                       (drop (count (get-in plan [:additions :fn])) (get-in candidate [:additions :fn])))]
      (doseq [cut (subseq cuts >= birth)]
        (let [old (if (= cut latest) index (ordinary/index-target (before cut) {}))
              current (ordinary/index-target (after cut) {})
              storage-view (assoc current :bindings (:by-id current))]
          (prove! (and (= paths (with-original #(archived (graph cut))))
                       (= spec (shape old))
                       (= (select-keys (:fns old) family) (select-keys (:fns current) family))))
          (doseq [id owners row (get-in current [:bindings id]) :when (not= row (get-in old [:by-id (:id row)]))]
            (inputs/validate-row! storage-view row))
          (doseq [owner [running data services factory]]
            (check-compiled! current trusted owner claims))))
      candidate)))


(defn replay
  "Restore both service index consumers and their five private writers together.
   A changed archived source or an unverified reader leaves the plan intact."
  [source plan history with-original trusted]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        writers (filterv #(and (#{data services} (:fn-id %)) (pending (:id %))) (:binding source))]
    (if (and (:graph history) (= 5 (count writers)) (every? :ref-fn-id writers))
      (try (replay-group source plan history with-original trusted writers)
           (catch clojure.lang.ExceptionInfo error
             (let [type (:type (ex-data error))]
               (if (or (= ::unproved type) (contains? #{"input" "types" "compile"} (some-> type namespace)))
                 plan
                 (throw error)))))
      plan)))


(def consumers [data services])


(defn- filter-activation
  "The filtered query first exists when both of its list operands
   are present. Reject later changes to the participating readers."
  [{:keys [histories root] :as ctx} closure {:keys [first-item second-item vals-edge version]}]
  (let [events (revisions/closure-events ctx closure)
        item-event (fn [item]
                     (let [e (revisions/single-root-event root (get-in histories [:item (:id item)]))]
                       (when (and e (= (:binding-id e) (:id vals-edge)) (= (:ref-fn-id e) (:ref-fn-id item)))
                         e)))
        first-use (item-event first-item)
        stamp (item-event second-item)
        writer (revisions/single-root-event root (get-in histories [:binding (:id version)]))]
    (when (and stamp first-use writer (pos-int? (:change-revision stamp)) (seq events)
               (= [0 1] (mapv :position [first-use stamp]))
               (= (:created-at first-use) (:created-at stamp))
               (= (:ref-fn-id writer) versions)
               (apply = (map (juxt :change-id :change-revision :author-id :author-label) [writer first-use stamp]))
               (every? #(not (pos? (compare (:created-at %) (:created-at stamp)))) events))
      stamp)))


(defn installed-indexes
  "Restore the installed service filter without changing any prior
   resolver, writer or input version."
  [{:keys [target stock graph list-paths installed original source] :as ctx} plan closure precision]
  (try
    (let [spec (shape target)
          owner (get-in target [:fns resolver])
          input (:input-type-fn-id owner)
          constraint (precision ctx owner (get-in target [:fns input]) (get-in stock [:fns input]))
          stamp (filter-activation ctx closure spec)]
      (when (and stamp constraint
                 (every? (fn [id] (and (installed id) (migration/same-edn? (installed id) (original id))))
                         (concat consumers (:nodes spec) [parent base]))
                 (every? #(empty? (get-in graph [:children-by-fn %])) consumers))
        (let [paths (archived graph)
              version (merge (select-keys stamp stamps)
                             {:fn-id input :constraint constraint
                              :id (migration/derived-id :service-filter-type input (:id stamp))})]
          (-> (install-indexes source plan target paths spec @list-paths stamp)
              (update-in [:additions :fn] changes/revise :id input #(assoc % :constraint constraint))
              (update-in [:additions :fn-version] conj version)))))
    (catch clojure.lang.ExceptionInfo error
      (when-not (= ::unproved (:type (ex-data error)))
        (throw error)))))


(defn- installed-parent
  [source plan receipt]
  (let [owner (only (filter #(= resolver (:id %)) (:fn source)))
        root (only (filter #(nil? (:base-branch-id %)) (:branch source)))
        events-of #(filter (fn [e] (= resolver (:fn-id e))) (:fn-version %))
        [before after :as events] (sort-by :created-at (events-of source))
        input (:id (migration/input-type-record owner))
        current (only (filter #(= resolver (:id %)) (get-in plan [:changes :fn])))
        writer (only (filter #(and (= resolver (:fn-id %)) (= versions (:ref-fn-id %))) (:binding-version source)))]
    (prove! (and (= 2 (count events) (count (events-of (:changes plan))))
                 (= receipt (mapv :id events))
                 (= "main" (:name root)) (nil? (:org-id root)) (empty? (:branch-merge source))
                 (every? #(revisions/single-root-event (:id root) [%]) events)
                 (nil? (:change-id before)) (uuid? (:change-id after))
                 (neg? (compare (:created-at before) (:created-at after)))
                 (= (:change-id after) (:change-id writer)) (= (:change-revision after) (:change-revision writer))
                 (revisions/single-root-event (:id root) [writer])
                 (= [parent] (:parent-ids owner))
                 (= "app.execution" (get (ns-path/path-map (:ns source)) (:namespace-id owner)))
                 (= "_list-services-fn-rows" (:name owner) (:name before) (:name after))
                 (not-any? owner [:org-id :branch-local? :input-type-fn-id])
                 (not-any? #(or (:input-type-fn-id %) (contains? % :parent-ids)) events)
                 (not-any? #(some #{resolver} (:parent-ids %)) (:fn source))
                 (= current (assoc owner :parent-ids [base] :input-type-fn-id input))
                 (= (set (events-of (:changes plan))) (set (map #(assoc % :input-type-fn-id input) events)))))
    resolver))


(defn verified-parent
  "The service resolver replaces the generic version query, so it must
   inherit the unbound resolver and carry the two inherited literals."
  [source plan]
  (when-let [receipt (get-in plan [:mapping :service-resolver])]
    (if (vector? receipt)
      (installed-parent source plan receipt)
      (let [owner (only (filter #(= resolver (:id %)) (:fn source)))
            event (only (filter #(= resolver (:fn-id %)) (:fn-version source)))
            branch (only (:branch source))
            input (:id (migration/input-type-record owner))
            current (only (filter #(= resolver (:id %)) (get-in plan [:changes :fn])))
            version (only (filter #(= resolver (:fn-id %)) (get-in plan [:changes :fn-version])))]
        (prove! (and (= receipt (:id event)) (= [parent] (:parent-ids owner))
                     (= "app.execution" (get (ns-path/path-map (:ns source)) (:namespace-id owner)))
                     (= "_list-services-fn-rows" (:name owner) (:name event))
                     (= "main" (:name branch)) (= (:id branch) (:branch-id event))
                     (not-any? some? [(:base-branch-id branch) (:org-id branch) (:org-id owner) (:deleted-at event)
                                      (:input-type-fn-id owner) (:input-type-fn-id event)])
                     (not (:branch-local? owner)) (not (contains? event :parent-ids))
                     (empty? (:branch-merge source)) (not-any? #(some #{resolver} (:parent-ids %)) (:fn source))
                     (= current (assoc owner :parent-ids [base] :input-type-fn-id input))
                     (= version (assoc event :input-type-fn-id input))))
        resolver))))


(defn- resolver-reads
  [graph lists]
  (let [reads (:readers (routes/supplied-reader-ownership graph resolver :storage-query))]
    (prove! (and (= [:storage-query] (:names (surface/surface-names resolver graph))) (= 2 (count reads))
                 (every? #(and (= storage (:slot-id %)) (empty? (:callbacks %))) reads)))
    (sort (map #(scoped/replay-address lists [(:uses %) [storage]]) reads))))


(defn- public-resolver
  [source plan {:keys [births latest cuts graph]} original trusted]
  (let [index (ordinary/index-target source plan)
        {:keys [version older literals] :as spec} (shape index)
        birth (births resolver)
        id (:id version)
        input (get-in index [:fns resolver :input-type-fn-id])
        position (inc (reduce max -1 (map :position (get-in index [:members input]))))
        event (only (filter #(= resolver (:fn-id %)) (:fn-version source)))
        lists (scoped/list-uses source (:by-id index) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                (:branch-id event))
        paths (original #(resolver-reads (graph latest) lists))
        ;; Reuse the private filter so both the version query and the
        ;; resolver consume the same branch traversal.
        link (only (filter #(seq (:scope-path %)) (get-in index [:bindings (local resolver)])))
        branch (only (:projection-path link))
        path-for (fn [scope]
                   (if (= id (first scope))
                     (into [id] (map #(if (#{versions (:zip spec) (:list-id spec)} (get-in index [:by-id % :fn-id]))
                                        (copy-id %) %)) (rest scope))
                     scope))
        extra (into (conj (mapv #(assoc % :fn-id resolver :id (ids/binding-id resolver (only (:target-path %)))) literals)
                          (projection resolver (assoc (:scope-path link) 0 id) (:target-path link) branch))
                    (map (fn [[scope path]] (projection resolver (path-for scope) path storage))) paths)
        edit (fn [row]
               (prove! (= [resolver [] (:target-path version) "ref" versions]
                          (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id])))
               (assoc row :target-path (:target-path older) :ref-fn-id (local versions)))
        next-address (address (edit version))]
    (prove! (and (= id (ids/binding-id resolver (only (:target-path version))))
                 (= [(copy-id id) (copy-id (:id (:where spec))) (copy-id (:id (:vals-edge spec)))] (:scope-path link))
                 (= [branch] (:target-path (:branch spec)))
                 (contains? cuts birth) (= birth (:change-revision event))
                 (= id (get-in plan [:mapping :binding-origins (address version)]))
                 (not (contains? (get-in plan [:mapping :binding-origins]) next-address))
                 (= 2 (count (set paths))) (get-in index [:fns (local resolver)])))
    (let [prepared (-> plan
                       (assoc-in [:mapping :service-resolver] (:id event))
                       (update-in [:changes :fn] changes/revise :id resolver #(assoc % :parent-ids [base]))
                       (update-in [:additions :input-binding] changes/revise :id id edit)
                       (update-in [:additions :input-binding-version] changes/revise :input-binding-id id edit)
                       (update-in [:mapping :binding-origins] #(assoc (dissoc % (address version)) next-address id)))
          candidate (changes/install source prepared index
                                     [{:member {:id (ids/fn-slot-id input storage) :fn-id input
                                                :slot-id storage :position position}
                                       :rows extra}] [resolver] :service-storage-version)
          at (revisions/structured-target-at source candidate)
          before (revisions/structured-target-at source plan)
          original-shape (shape (ordinary/index-target (before latest) {}))]
      (verified-parent source candidate)
      (doseq [cut (subseq cuts >= birth)]
        (let [current (ordinary/index-target (at cut) {})
              storage-view (assoc current :bindings (:by-id current))
              check (fn [owner] (:analysis (compile/compile-stored (view/collect-frozen owner current) owner trusted)))
              analysis (check resolver)]
          (prove! (and (= original-shape (shape (ordinary/index-target (before cut) {})))
                       (= paths (original #(resolver-reads (graph cut) lists)))
                       (= :checked (:status analysis))
                       (= [:storage-query] (mapv :name (get-in analysis [:public-input :root :fields])))
                       (every? #(= :checked (:status (check %))) indexes)))
          (doseq [row (get-in current [:bindings resolver])]
            (inputs/validate-row! storage-view row))))
      (update candidate :exceptions #(filterv (fn [e] (not= [:cross-reference-input id] ((juxt :code :id) e))) %)))))


(def ^:private version-writer
  (ids/binding-id resolver (ids/slot-id (ids/fn-id "storage.versioned" :_rv-versions-by-eid) :version-rows)))


(defn replay-resolver
  "Restore the public service resolver after both private consumers are checked."
  [source plan history original trusted]
  (if (and (:graph history)
           (some #(= [:cross-reference-input version-writer]
                     ((juxt :code :id) %)) (:exceptions plan)))
    (try (public-resolver source plan history original trusted)
         (catch clojure.lang.ExceptionInfo error
           (let [type (:type (ex-data error))]
             (if (or (= ::unproved type) (= ::reader-paths/unsupported type)
                     (contains? #{"input" "types" "compile"} (some-> type namespace)))
               plan
               (throw error)))))
    plan))


(defn- inherited-query
  "Copy the inherited query and its branch projection for the interval
   preceding the local replacement. The parent itself remains unchanged."
  [query link start stop]
  (prove! (and (= (:id query) (first (:scope-path link)))
               (= "projection" (:expression-kind link))
               (= "ref" (:expression-kind query))
               (neg? (compare (:created-at start) (:created-at stop)))))
  (let [copy #(assoc % :fn-id resolver :id (migration/derived-id :inherited-query resolver (:id %)))
        child (copy query)
        reader (assoc-in (copy link) [:scope-path 0] (:id child))]
    (ordinary/projection-history [start stop] [[0 [child reader]] [1 []]])))


(defn- installed-fields
  [graph]
  (let [entries (surface/public-free-entries resolver graph)
        field (second entries)
        readers (routes/captured-readers graph resolver :default)
        branch (partial ids/fn-id "storage.branches")]
    (prove! (and (= [[:storage-query true] [:default false]] (mapv (juxt :ext-name (comp not :optional?)) entries))
                 (:captured? field) (= #{(:slot-id field)} (set (map :slot-id readers)))
                 (= (set (map branch [:_branch-chain-cur-id :_branch-chain-cur-chain :_branch-chain-result]))
                    (set (map :fn-id readers)))))
    [storage (:slot-id field)]))


(defn- installed-service-plan
  [{:keys [root target projected input-events stock graph list-paths histories member-events source timeline origins]}
   plan {:keys [install analyze resolve-plan]} issues]
  (let [input (get-in target [:fns resolver :input-type-fn-id])
        event #(revisions/single-root-event root (projected (:id %)))
        writer (get-in target [:by-id version-writer])
        stamp (event writer)
        active (revisions/single-root-event root (input-events (local resolver)))
        _ (prove! (and stamp active))
        inherited (get-in target [:bindings parent])
        old (direct target parent :version-rows)
        start (event old)
        link (only (filter :projection-path inherited))
        literals (filter :value-present inherited)
        query (only (filter :projection-path (get-in target [:bindings (local resolver)])))
        paths (resolver-reads graph @list-paths)
        fields (installed-fields graph)
        before ((:graph @timeline) (:created-at active))
        position (inc (reduce max -1 (map :position (get-in target [:members input]))))
        members (mapv (fn [n field] {:id (ids/fn-slot-id input field) :fn-id input :slot-id field :position (+ position n)})
                      (range) fields)
        edit {:ref-fn-id (local versions) :target-path (:target-path old)}
        extra (filterv #(not (get-in target [:by-id (:id %)])) (get-in stock [:bindings resolver]))
        branch (projection resolver (assoc (:scope-path query) 0 version-writer) (:target-path query)
                           (only (:projection-path query)))
        reads (map (fn [[scope path]]
                     (projection resolver (if (= version-writer (first scope))
                                            (into [version-writer] (concat (map copy-id (take 3 (rest scope))) (drop 4 scope)))
                                            scope) path storage)) paths)
        receipt (mapv :id (sort-by :created-at (get-in histories [:fn resolver])))]
    (prove! (and stamp start active (= versions (:ref-fn-id writer))
                 (= [parent] (get-in target [:fns resolver :parent-ids]))
                 (= [base] (get-in target [:fns parent :parent-ids]) (get-in stock [:fns resolver :parent-ids]))
                 (= 4 (count inherited)) (= 2 (count literals))
                 (every? #(= (select-keys start stamps) (select-keys (event %) stamps)) inherited)
                 (= (:change-id stamp) (:change-id active)) (uuid? (:change-id active))
                 (neg? (compare (:created-at stamp) (:created-at active)))
                 (= fields (installed-fields before)) (= paths (resolver-reads before @list-paths))
                 (= 5 (count extra)) (= edit (select-keys (get-in stock [:by-id version-writer]) (keys edit)))
                 (= (set (conj reads branch)) (set (filter :projection-path extra)))
                 (= (set (map (juxt :target-path :value) literals))
                    (set (map (juxt :target-path :value) (filter :value-present extra))))
                 (not-any? #(member-events (:id %)) members)
                 (not-any? #(or (projected (:id %)) (origins (address %))) extra)))
    (let [past (inherited-query old link start stamp)
          frame {:owner resolver :input input :edits {version-writer edit} :events [active] :members members
                 :transition (ordinary/projection-version active (merge (dissoc writer :author-id :author-label) edit))
                 :routes extra :adapter-stamps (into {} (map #(vector (:id %) (if (:value-present %) start active))) extra)}
          candidate (-> (install target plan [frame] issues)
                        (assoc-in [:mapping :service-resolver] receipt)
                        (update-in [:changes :fn] changes/revise :id resolver #(assoc % :parent-ids [base]))
                        (update-in [:additions :input-binding] into (map val (sort-by key (:rows past))))
                        (update-in [:additions :input-binding-version] into (:versions past)))
          resolved (:target (resolve-plan candidate))]
      (prove! (and (verified-parent source candidate)
                   (= [[:storage-query true] [:default false]]
                      (mapv (juxt :name :required-now?) (get-in (analyze resolved resolver) [:public-input :root :fields])))))
      candidate)))


(defn installed-resolver
  [ctx plan ops]
  (let [issues (filterv #(= [:cross-reference-input version-writer] ((juxt :code :id) %)) (:exceptions plan))]
    (or (when (and (= 1 (count issues)) (get-in ctx [:target :fns (local resolver)]))
          (try
            (installed-service-plan ctx plan ops issues)
            (catch clojure.lang.ExceptionInfo error
              (when-not (#{::unproved ::reader-paths/unsupported ::routes/unsupported} (:type (ex-data error)))
                (throw error)))))
        plan)))
