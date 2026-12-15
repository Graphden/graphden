(ns graphden.input.offline-whole-export
  "Restore the whole export's archived secret-path opt-in at each occurrence."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.field-default :as defaults]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-readers :as public-readers]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]))


(def ^:private registry (partial ids/fn-id "app.registry"))
(def ^:private exporter (registry :export-graph))
(def ^:private opt-in :include-secret-paths)
(def ^:private root-field (ids/slot-id exporter opt-in))
(def ^:private optional-field (migration/derived-id :archived-export-opt-in-field root-field))
(def ^:private comparison (registry :_xg-include?))
(def ^:private reader-field (ids/slot-id comparison opt-in))
(def ^:private relay (registry :_xg-ns-sorted))
(def ^:private location (juxt (juxt :fn-id :scope-path) :target-path))


(defn- only
  [[one & more]]
  (when (empty? more) one))


(defn- archived
  [graph]
  (let [arguments (public-readers/ownership graph exporter)
        readers (get arguments opt-in)
        equality (ids/fn-id "core.logic" :equal?)
        right (get-in graph [:binding-by-fn-slot [comparison (ids/slot-id equality :b)]])
        heirs (into #{} (filter #(some #{exporter} (lookups/inheritance-chain* % graph))) (keys (:fn-map graph)))]
    (when (and (= #{opt-in} (set (keys arguments))) (= 3 (count readers))
               (= "true" (:value right)) (true? (:value-present right))
               (= [equality] (get-in graph [:fn-map comparison :parent-ids]))
               (= (ids/slot-id equality :a) (get-in graph [:slot-map reader-field :source-slot-id]))
               (every? #(= [comparison reader-field nil []] (mapv % [:fn-id :slot-id :item-id :callbacks])) readers))
      {:readers readers
       :heirs heirs
       :writes (dissoc (into {} (map #(vector % (get-in graph [:binding-by-fn-slot [% root-field]]))) heirs) exporter)
       :surfaces (into {} (map #(vector % (:accepted (surface/surface-names % graph)))) heirs)})))


(defn- targets
  [source target graph readers]
  (let [relay-row (only (filter #(= [[reader-field] "projection" [] [reader-field]]
                                    ((juxt :target-path :expression-kind :projection-scope-path :projection-path) %))
                                (get-in target [:bindings relay])))
        fragments (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
        list-uses (scoped/list-uses source (:by-id target) fragments (get-in source [:branch 0 :id]))]
    (when (seq (:scope-path relay-row))
      (let [routes (mapv (fn [reader]
                           (when (ordinary/exact-list-reader? target graph reader)
                             (let [[scope] (scoped/replay-address list-uses [(:uses reader) []])
                                   suffix (:scope-path relay-row)
                                   length (- (count scope) (count suffix))]
                               (if (and (pos? length) (= suffix (subvec scope length)))
                                 (let [prefix (subvec scope 0 length)]
                                   (when (= relay (get-in target [:by-id (peek prefix) :ref-fn-id]))
                                     {:path prefix :relayed? true}))
                                 {:path scope}))))
                         readers)]
        (when (and (every? some? routes) (= 1 (count (filter :relayed? routes)))
                   (= (count routes) (count (set (map :path routes)))))
          (mapv :path (sort-by :path routes)))))))


(defn- move-port
  [source plan target {:keys [heirs writes]}]
  (let [original (get-in target [:fields root-field])
        members (filterv #(= root-field (:slot-id %)) (get-in plan [:additions :fn-slot]))
        member-ids (set (map :id members))
        input-types (into #{} (map #(get-in target [:fns % :input-type-fn-id])) heirs)
        writes-by-id (into {} (map (juxt :id identity)) (vals writes))
        binding-ids (set (keys writes-by-id))
        rows (filterv #(some #{root-field} (into (:target-path %) (:projection-path %))) (vals (:by-id target)))
        exact? (fn [row]
                 (let [prev (get writes-by-id (:id row))
                       payload (juxt :ref-fn-id :value-present :value :type-override-fn-id)]
                   (and (= [] (:scope-path row)) (= [root-field] (:target-path row))
                        (= (:fn-id prev) (:fn-id row)) (migration/same-edn? (payload prev) (payload row)))))
        member-versions (group-by :fn-slot-id (get-in plan [:additions :fn-slot-version]))
        row-versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
        stamps {:branch (get-in source [:branch 0 :id])
                :writers (group-by :binding-id (:binding-version source))
                :functions (group-by :fn-id (:fn-version source))}
        stamp (juxt :branch-id :change-id :change-revision)
        match-version? (fn [v old] (and v old (nil? (:deleted-at v)) (= (stamp old) (stamp v))))
        origins (get-in plan [:mapping :binding-origins])]
    (when (and (= [(name opt-in) defaults/nullable-text-id true nil]
                  ((juxt :name :type-fn-id :required :org-id) original))
               (nil? (get-in target [:fields optional-field]))
               (not-any? #(= root-field (:source-slot-id %)) (vals (:fields target)))
               (= (count heirs) (count members) (count input-types))
               (= input-types (set (map :fn-id members)))
               (every? (fn [{:keys [id] :as row}]
                         (let [version (only (member-versions id))
                               key-shape (juxt :slot-id :fn-id :position :input-default :org-id)]
                           (and (nil? (:input-default row)) (= (key-shape row) (key-shape version))
                                (nil? (:deleted-at version))))) members)
               (= binding-ids (set (map :id rows))) (every? exact? rows)
               (every? (fn [row]
                         (let [v (only (row-versions (:id row)))]
                           (and (match-version? v (ordinary/archived-writer-stamp stamps (get writes-by-id (:id row))))
                                (exact? (assoc v :id (:id row)))
                                (= (:id row) (origins (location row)))))) rows))
      (let [move-member (fn [key rows]
                          (mapv #(cond-> % (member-ids (key %))
                                         (assoc :slot-id optional-field :input-default {:value nil})) rows))
            move-binding (fn [key rows]
                           (mapv #(cond-> % (binding-ids (key %))
                                          (assoc :target-path [optional-field])) rows))
            moved (into {} (map (fn [{:keys [id fn-id scope-path]}] [[[fn-id scope-path] [optional-field]] id])) rows)]
        (-> plan
            (update-in [:additions :slot] conj (assoc original :id optional-field :required false))
            (update-in [:additions :fn-slot] (partial move-member :id))
            (update-in [:additions :fn-slot-version] (partial move-member :fn-slot-id))
            (update-in [:additions :input-binding] (partial move-binding :id))
            (update-in [:additions :input-binding-version] (partial move-binding :input-binding-id))
            (assoc-in [:mapping :binding-origins] (into (apply dissoc origins (map location rows)) moved)))))))


(defn- closed-surface?
  [index owner names trusted]
  (try
    (let [{:keys [analysis]} (compile/compile-stored (view/collect-frozen owner index) owner trusted)]
      (and (= :checked (:status analysis))
           (= names (into #{} (map :name) (get-in analysis [:public-input :root :fields])))
           (not-any? (comp seq :external-captures val) (:closures analysis))))
    (catch clojure.lang.ExceptionInfo error
      (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
        (throw error)))))


(defn- checked-owners
  [source plan {:keys [cuts births]} surfaces trusted]
  (let [at (revisions/structured-target-at source plan)
        active (subseq cuts >= (births exporter))]
    (reduce (fn [owners cut]
              (let [index (ordinary/index-target (at cut) {})]
                (filterv #(closed-surface? index % (surfaces %) trusted) owners)))
            (sort (keys surfaces)) active)))


(defn replay
  "Keep the nil default and relay all three reads of the original opt-in."
  [source plan {:keys [graph latest cuts births] :as history} with-original trusted]
  (or (when (and graph (some #(= [:rename-projection-required exporter] ((juxt :code :id) %)) (:exceptions plan))
                 (= 1 (count (:branch source))) (empty? (:branch-merge source)))
        (try
          (let [target (ordinary/index-target source plan)
                original (graph latest)
                stamp (only (filter #(= exporter (:fn-id %)) (:fn-version source)))
                birth (:change-revision stamp)
                {:keys [heirs readers surfaces] :as proof} (with-original #(archived original))]
            (when (and proof (pos-int? birth) (nil? (:deleted-at stamp))
                       (= (:branch-id stamp) (get-in source [:branch 0 :id]))
                       (every? #(= birth (births %)) heirs)
                       (with-original #(every? (fn [cut] (= proof (archived (graph cut))))
                                               (subseq cuts >= birth < latest))))
              (let [paths (targets source target original readers)
                    prepared (when (seq paths) (move-port source plan target proof))]
                (when prepared
                  (let [rows (mapv (fn [path]
                                     {:id (migration/derived-id :archived-whole-export-opt-in exporter path reader-field)
                                      :fn-id exporter :scope-path path :target-path [reader-field]
                                      :expression-kind "projection" :projection-scope-path []
                                      :projection-path [optional-field] :value-present false}) paths)
                        candidate (reduce (fn [stage row]
                                            (ordinary/append-archived-projection stage (ordinary/index-target source stage) stamp row))
                                          prepared rows)
                        origins (get-in candidate [:mapping :binding-origins])]
                    (when (every? #(= (:id %) (origins (location %))) rows)
                      (let [verified (set (checked-owners source candidate history surfaces trusted))]
                        (when (verified exporter)
                          (update candidate :exceptions
                                  #(filterv (fn [{:keys [id code]}]
                                              (not (and (= :rename-projection-required code) (verified id)))) %))))))))))
          (catch clojure.lang.ExceptionInfo error
            (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
              (throw error)))))
      plan))
