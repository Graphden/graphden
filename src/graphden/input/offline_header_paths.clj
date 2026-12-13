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
    [graphden.packages.records.ids :as ids]))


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


(defn- project
  "A choice branch supplies the lookup's headers once. Its nested lookup
   already forwards that input to the second dictionary read."
  [source history {:keys [root paths]} field]
  (let [slot (ids/slot-id root field)
        member (ids/fn-slot-id root slot)
        [stamp & more] (filter #(= member (:fn-slot-id %)) (:fn-slot-version source))
        targets (filter (fn [[scope path]] (and (seq scope) (or (= root lookup) (= [headers] path)))) (paths field))]
    (when (and (= (if (= root choice) 2 (if (= field :headers) 1 3)) (count targets))
               stamp (empty? more) (nil? (:deleted-at stamp))
               (= [root slot (get-in source [:branch 0 :id]) (get-in history [:births root])]
                  ((juxt :fn-id :slot-id :branch-id :change-revision) stamp)))
      (for [[scope path] (sort targets)]
        (let [row {:id (migration/derived-id :archived-header-reader member scope path)
                   :fn-id root :scope-path scope :target-path path :expression-kind "projection"
                   :projection-scope-path [] :projection-path [slot] :value-present false}]
          [row (ordinary/projection-version stamp row)])))))


(defn- checked?
  [target trusted {:keys [root owners paths]}]
  (every?
    (fn [owner]
      (let [a (:analysis (compile/analyze-stored (view/collect-frozen owner target) owner trusted))
            links (into {} (map (juxt :from :source)) (:projections a))]
        (and (= :checked (:status a))
             (every? (fn [[field readers]]
                       (let [origin [[owner []] [(ids/slot-id root field)]]]
                         (every? (fn [[scope path]]
                                   (loop [at [[owner scope] path] seen #{}]
                                     (or (= at origin)
                                         (and (links at) (not (seen at))
                                              (recur (links at) (conj seen at)))))) readers)))
                     paths))))
    owners))


(defn- install
  [source plan history trusted groups issues]
  (let [pairs (mapcat (fn [{:keys [paths] :as group}]
                        (mapcat #(project source history group %) (sort (keys paths)))) groups)
        rows (mapv first pairs)
        versions (mapv second pairs)
        ids (set (map :id (concat rows versions)))
        address (fn [{:keys [fn-id scope-path target-path]}] [[fn-id scope-path] target-path])
        targets (set (map address rows))
        kinds [:fn :slot :fn-slot :input-binding :input-binding-version]
        current (migration/target-snapshot (select-keys source kinds)
                                           (update-vals (select-keys plan [:changes :additions]) #(select-keys % kinds)))
        index #(into {} (map (juxt :id identity)) (current %))
        target {:fns (index :fn) :fields (index :slot) :members (group-by :fn-id (:fn-slot current))
                :bindings (group-by :fn-id (concat (:input-binding current) rows))}]
    (when (and (= 6 (count rows) (count targets)) (= 12 (count ids))
               (not-any? #(or (targets (address %)) (ids (:id %))) (:input-binding current))
               (not-any? #(or (ids (:id %)) (ids (:input-binding-id %)) (targets (address %))) (:input-binding-version current))
               (not-any? #(contains? (get-in plan [:mapping :binding-origins]) %) targets)
               (every? #(checked? target trusted %) groups))
      (-> plan
          (update-in [:additions :input-binding] into rows)
          (update-in [:additions :input-binding-version] into versions)
          (update-in [:mapping :binding-origins] into (map (juxt address :id)) rows)
          (update :exceptions #(filterv (complement issues) %))))))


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
