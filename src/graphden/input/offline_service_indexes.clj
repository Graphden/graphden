(ns graphden.input.offline-service-indexes
  "Recover the two indexes over one branch-local service function query."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.list-builder :as builder]
    [graphden.input.list-constructor-receipt :as receipt]
    [graphden.input.migration :as migration]
    [graphden.input.offline-form-captures :as forms]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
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


(defn- local [id] (migration/derived-id :service-index-instance id))
(defn- copy-id [id] (migration/derived-id :service-index-edge id))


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
  [plan {:keys [origins] :as rows}]
  (let [versions (group-by :fn-id (concat (get-in plan [:changes :fn-version]) (get-in plan [:additions :fn-version])))
        bindings (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
        event (fn [id] (only (versions (get origins id id))))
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
                                               (or (input (:id %)) (event (:fn-id %)))
                                               (dissoc % :org-id)) (:input-binding rows))))))


(defn- install
  [source plan index paths spec]
  (let [lists (scoped/list-uses source (:by-id index) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                (get-in source [:branch 0 :id]))
        running-edges (mapv (fn [p] (let [[via target] (scoped/replay-address lists p)]
                                      (projection running via target service-id))) (sort (paths running)))
        rows (merge-with into (private-query index spec)
                         (service-inputs index lists paths spec data)
                         (service-inputs index lists paths spec services)
                         {:input-binding running-edges})
        additions (stamped plan rows)
        ids (map :id (mapcat val additions))
        added (set ids)
        names (set (keep #(when (:name %) [(:namespace-id %) (:name %)]) (:fn additions)))
        addresses (set (map address (:input-binding additions)))
        redirect (into {} (for [owner [data services] key [:names :nss]
                                :let [edge (direct index owner key)]]
                            [(:id edge) (local (:ref-fn-id edge))]))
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
        (update-in [:additions :input-binding-version] #(rewrite :input-binding-id %))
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
    (let [candidate (install source claimed index paths spec)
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
