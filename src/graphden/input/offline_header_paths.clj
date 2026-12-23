(ns graphden.input.offline-header-paths
  "Restore the archived header lookup and encoding choice across their inherited readers."
  (:require
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.type-values :as type-values]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]))


(def ^:private lookup (ids/fn-id "web.http" :header-get))
(def ^:private choice (ids/fn-id "web.http" :pick-encoding))
(def ^:private headers (ids/slot-id lookup :headers))
(def ^:private counts {lookup {:headers 2 :header-name 3} choice {:headers 4}})


(defn- observations
  "Compare absent and supplied inputs. In a child a local writer may
   supply the same readers instead of a public argument."
  [graph root owner]
  (let [markers (zipmap (sort (:accepted (surface/surface-names owner graph))) (repeatedly #(Object.)))
        entries (surface/surface-entries owner graph)
        trace #(routes/forwarding-origin-index graph owner (surface/translate-arguments entries %))
        omitted (trace {})
        supplied (trace markers)
        sites (fn [field]
                (let [slot (ids/slot-id root field)
                      row (get-in graph [:binding-by-fn-slot [owner slot]])
                      writer (:id row)
                      ;; A child can directly bind the renamed native dictionary
                      ;; input. The original resolver then reports only the
                      ;; nested free read, plus the same binding on native get.
                      direct (and writer (= root lookup) (= field :headers)
                                  (some #(and (= row (::bindings/origin (meta %)))
                                              (= (:slot-id %) (get-in graph [:slot-map slot :source-slot-id]))
                                              (= :ref (:kind %)))
                                        (bindings/collect-bindings owner graph)))
                      marker (markers field)
                      selected (fn [origin]
                                 (if writer
                                   (and (= writer (:binding-id origin)) (empty? (:uses origin)))
                                   (and marker (= :supplied (:kind origin)) (identical? marker (:value origin)))))
                      reads (filter #(selected (:origin %)) (:reads supplied))
                      readers (set (map :reader reads))
                      before (into #{} (keep (fn [{:keys [reader origin]}]
                                               (when (and (readers reader)
                                                          (if writer (selected origin) (= :absent (:kind origin))))
                                                 reader))) (:reads omitted))]
                  (when (and (= (boolean writer) (nil? marker))
                             (= readers before) (= (+ (count readers) (if direct 1 0)) (get-in counts [root field]))
                             (every? #(and (empty? (:callbacks %)) (nil? (:item-id %))
                                           (= field (:name %))) readers))
                    [field (cond-> (set (map (juxt :uses (comp vector :slot-id)) readers))
                             direct (conj [[] [slot]]))])))]
    (when (and (:complete? omitted) (:complete? supplied))
      (into {} (keep sites) (keys (counts root))))))


(defn- stable?
  [{:keys [births cuts graph]} root owner expected]
  (when-let [birth (births owner)]
    (every? (fn [cut]
              (let [g (graph cut)
                    aliases (for [id (lookups/inheritance-chain* owner g)
                                  {:keys [slot-id]} (get-in g [:fn-slots-by-fn id])
                                  :when (get-in g [:slot-map slot-id :source-slot-id])]
                              slot-id)]
                (and (= (count aliases) (count expected))
                     (= (set aliases) (set (map #(ids/slot-id root %) (keys expected))))
                     (= expected (observations g root owner)))))
            (subseq cuts >= birth))))


(defn- family
  [{:keys [graph latest] :as history} root]
  (let [g (graph latest)
        owners (into #{root} (for [[id row] (:fn-map g) :when (some #{root} (:parent-ids row))] id))
        paths (observations g root root)]
    (when (and (= (counts root) (update-vals paths count))
               (not-any? (fn [[id row]] (and (not (owners id)) (some owners (:parent-ids row)))) (:fn-map g))
               (every? #(stable? history root % paths) owners))
      {:root root :owners owners :paths paths})))


(defn- reader-rows
  [root paths field]
  (let [slot (ids/slot-id root field)
        member (ids/fn-slot-id root slot)
        targets (filter (fn [[scope path]] (and (seq scope) (or (= root lookup) (= [headers] path)))) (paths field))]
    (when (= (if (= root choice) 2 (if (= field :headers) 1 3)) (count targets))
      (for [[scope path] (sort targets)]
        {:id (migration/derived-id :archived-header-reader member scope path)
         :fn-id root :scope-path scope :target-path path :expression-kind "projection"
         :projection-scope-path [] :projection-path [slot] :value-present false}))))


(defn- project
  "A choice branch supplies the lookup's headers once. Its nested lookup
   already forwards that input to the second dictionary read."
  [source history {:keys [root paths]} field]
  (let [slot (ids/slot-id root field)
        member (ids/fn-slot-id root slot)
        [stamp & more] (filter #(= member (:fn-slot-id %)) (:fn-slot-version source))]
    (when (and stamp (empty? more) (nil? (:deleted-at stamp))
               (= [root slot (get-in source [:branch 0 :id]) (get-in history [:births root])]
                  ((juxt :fn-id :slot-id :branch-id :change-revision) stamp)))
      (for [row (reader-rows root paths field)]
        [row (ordinary/projection-version stamp row)]))))


(def ^:private header-domain [:union :null [:map [:union :keyword :text] :text]])
(def ^:private validator-value (ids/slot-id type-values/validator-id :value))


(defn- checked-reader
  "The outer lookup accepts a general map. Only its inner lowercase
   probe requires nullable text headers. Validate at that use."
  [functions bindings [row stamp :as pair]]
  (let [{:keys [fn-id scope-path target-path id]} row
        target (:ref-fn-id (bindings (peek scope-path)))
        carrier (:input-type-fn-id (functions target))
        domain (some #(when (= [(:field-id %)] target-path) (:type %))
                     (receipt/entries (:constraint (functions carrier))))]
    (if (and (= lookup fn-id) (= [headers] (:projection-path row)) (= header-domain domain))
      (let [scope (conj scope-path id)
            check (-> row (dissoc :projection-path :projection-scope-path)
                      (assoc :expression-kind "ref" :ref-fn-id type-values/validator-id))
            source (assoc row :scope-path scope :target-path [validator-value]
                          :id (migration/derived-id :archived-header-source id))
            literal {:fn-id lookup :scope-path scope :target-path [type-values/validator-field]
                     :id (migration/derived-id :archived-header-type id)
                     :expression-kind "value" :value-present true :value domain}]
        (mapv #(vector % (ordinary/projection-version stamp %)) [check source literal]))
      [pair])))


(defn- reader-source
  [analysis links [[owner scope] _ :as address]]
  (or (links address)
      (when-let [id (get-in analysis [:scopes scope :bindings address :binding-id])]
        (let [child (conj scope id)]
          (when (= type-values/validator-id (get-in analysis [:scopes child :fn-id]))
            (links [[owner child] [validator-value]]))))))


(defn inherited-readers?
  "Check whether every requested lookup site already inherits a verified
   projection from header-get, including the typed lowercase probe."
  [analysis owner expected]
  (let [links (into {} (map (juxt :from :source)) (:projections analysis))
        found (for [[scope node] (:scopes analysis)
                    [[_ [field :as path] :as address] binding] (:bindings node)
                    :when (and (seq scope) (= 1 (count path)) (expected field) (= lookup (:origin-fn-id binding)))]
                [field (reader-source analysis links address)])]
    (and (= :checked (:status analysis))
         (= (count expected) (count found))
         (= (update-vals expected #(vector [owner []] [%])) (into {} found)))))


(defn- checked?
  [target trusted {:keys [root owners paths]}]
  (every?
    (fn [owner]
      (let [a (:analysis (compile/analyze-stored (view/collect-frozen owner target) owner trusted))
            links (into {} (map (juxt :from :source)) (:projections a))
            source (partial reader-source a links)]
        (and (= :checked (:status a))
             (every? (fn [[field readers]]
                       (let [origin [[owner []] [(ids/slot-id root field)]]]
                         (every? (fn [[scope path]]
                                   (loop [at [[owner scope] path] seen #{}]
                                     (or (= at origin)
                                         (when-let [following (and (not (seen at)) (source at))]
                                           (recur following (conj seen at)))))) readers)))
                     paths))))
    owners))


(defn- install
  [source plan history trusted groups issues]
  (let [pairs (mapcat (fn [{:keys [paths] :as group}]
                        (mapcat #(project source history group %) (sort (keys paths)))) groups)
        kinds [:fn :slot :fn-slot :input-binding :input-binding-version]
        current (migration/target-snapshot (select-keys source kinds)
                                           (update-vals (select-keys plan [:changes :additions]) #(select-keys % kinds)))
        index #(into {} (map (juxt :id identity)) (current %))
        complete? (= 6 (count pairs))
        pairs (mapcat (partial checked-reader (index :fn) (index :input-binding)) pairs)
        rows (mapv first pairs)
        versions (mapv second pairs)
        ids (set (map :id (concat rows versions)))
        address (fn [{:keys [fn-id scope-path target-path]}] [[fn-id scope-path] target-path])
        targets (set (map address rows))
        target {:fns (index :fn) :fields (index :slot) :members (group-by :fn-id (:fn-slot current))
                :bindings (group-by :fn-id (concat (:input-binding current) rows))}]
    (when (and complete? (#{6 8} (count rows)) (= (count rows) (count targets)) (= (* 2 (count rows)) (count ids))
               (not-any? #(or (targets (address %)) (ids (:id %))) (:input-binding current))
               (not-any? #(or (ids (:id %)) (ids (:input-binding-id %)) (targets (address %))) (:input-binding-version current))
               (not-any? #(contains? (get-in plan [:mapping :binding-origins]) %) targets)
               (every? #(checked? target trusted %) groups))
      (-> plan
          (update-in [:additions :input-binding] into rows)
          (update-in [:additions :input-binding-version] into versions)
          (update-in [:mapping :binding-origins] into (map (juxt address :id)) rows)
          (update :exceptions #(filterv (complement issues) %))))))


(defn- installed-family
  [graph pending root]
  (let [owners (conj (set (get-in graph [:children-by-fn root])) root)
        paths (observations graph root root)]
    (when (and (every? pending owners)
               (= (counts root) (update-vals paths count))
               (every? #(empty? (get-in graph [:children-by-fn %])) (disj owners root))
               (every? #(= paths (observations graph root %)) (disj owners root)))
      {:root root :owners owners :paths paths
       :rows (vec (mapcat (partial reader-rows root paths) (sort (keys paths))))})))


(defn installed-groups
  "Derive paths from the installed anonymous functions. Their identities
   can differ from a fresh install even with identical physical reads."
  [graph pending]
  (when (and (pending lookup) (pending choice))
    (let [groups (mapv (partial installed-family graph pending) [lookup choice])]
      (when (= [4 2] (mapv (comp count :rows) groups)) groups))))


(defn verified?
  [target trusted groups]
  (every? (partial checked? target trusted) groups))


(defn replay
  "Restore complete lookup and encoding families only when every inherited
   reader still reaches its original source."
  [source plan history trusted]
  (let [issue #(hash-map :code :rename-projection-required :entity :fn :id %)
        pending (set (:exceptions plan))]
    (if (and (:graph history) (every? (comp pending issue) [lookup choice]))
      (try
        (let [groups (mapv #(family history %) [lookup choice])
              issues (set (map issue (mapcat :owners groups)))]
          (or (when (and (every? some? groups) (every? pending issues))
                (install source plan history trusted groups issues))
              plan))
        (catch clojure.lang.ExceptionInfo error
          (if (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"} (some-> error ex-data :type namespace))
            plan
            (throw error))))
      plan)))
