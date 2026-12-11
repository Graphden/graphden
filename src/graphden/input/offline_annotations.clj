(ns graphden.input.offline-annotations
  "Recover the original reference scopes of published type annotations."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-forward-paths :as paths]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-annotations :as annotations]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.types.core :as types]
    [graphden.util.ns-path :as ns-path]))


(def ^:private shape
  [:fn-id :slot-id :type-override-fn-id :description :value-present :value :ref-fn-id
   :required :resolver-fn-id :terminal :list-append :list-closed])


(defn- authored?
  [{:keys [graph declarations prepared paths]} {:keys [fn-id slot-id id type-override-fn-id] :as row}]
  (let [definition (declarations fn-id)
        name (some-> (get-in graph [:slot-map slot-id :name]) keyword)]
    (and definition (uuid? type-override-fn-id)
         (= (:namespace definition) (paths (get-in graph [:fn-map fn-id :namespace-id])))
         (= id (ids/binding-id fn-id slot-id)) (nil? (:org-id row))
         (false? (:value-present row))
         (not-any? some? (map row [:value :ref-fn-id :required :resolver-fn-id :terminal :list-append :list-closed]))
         (annotations/source-form? name (get-in definition [:args name]))
         (try
           (some #(and (= :binding (:kind %)) (= id (:id %))
                       (migration/same-edn? (mapv row shape) (mapv % shape)))
                 (parse/parse-prepared-module (assoc prepared :fn-defs [definition])))
           (catch clojure.lang.ExceptionInfo _ nil)))))


(defn- reader-trails
  [{:keys [graph birth last-birth] :as ctx} owner slot cutoff]
  (let [field (keyword (get-in graph [:slot-map slot :name]))
        entries (surface/surface-entries owner graph)
        marker (Object.)
        arguments (surface/translate-arguments entries {field marker})
        run #(routes/forwarding-origin-index graph owner %)
        omitted (run {})
        supplied (delay (run arguments))
        slot-reads (fn [index] (filter #(= slot (get-in % [:reader :slot-id])) (:reads index)))
        reads (slot-reads omitted)
        readers (set (map :reader reads))]
    (when (and (contains? (:accepted (surface/surface-names owner graph)) field)
               (:complete? omitted) (seq readers)
               (every? #(= :absent (get-in % [:origin :kind])) reads)
               (:complete? @supplied)
               (= readers (set (map :reader (slot-reads @supplied))))
               (every? (fn [{:keys [reader origin]}]
                         (and (= slot (:slot-id reader)) (= :supplied (:kind origin))
                              (identical? marker (:value origin))))
                       (filter (fn [{:keys [reader origin]}]
                                 (or (= slot (:slot-id reader)) (= slot (:input-key origin))))
                               (:reads @supplied)))
               (every? #(and (birth %) (<= (last-birth % Long/MAX_VALUE) cutoff))
                       (mapcat (fn [[id]] (lookups/inheritance-chain* id graph))
                               (into (:original-frames omitted) (:original-frames @supplied))))
               (every? #(and (seq (:uses %)) (empty? (:callbacks %)) (nil? (:item-id %))
                             (seq (routes/native-reader-slots graph %))) readers))
      (let [trails (into #{} (map #(paths/trail ctx owner % cutoff)) readers)]
        (when (and (= (count readers) (count trails)) (every? seq trails)) trails)))))


(defn- claim
  [{:keys [graph versions birth descendants root] :as ctx} {:keys [fn-id slot-id id] :as row}]
  (let [history (versions id)
        owners (descendants fn-id)]
    (when (and (authored? ctx row) (seq owners) (seq history)
               (every? #(and (= root (:branch-id %)) (nil? (:deleted-at %))
                             (uuid? (:change-id %)) (pos-int? (:change-revision %))
                             (migration/same-edn? (mapv row shape) (mapv % shape))) history))
      (let [cutoff (reduce min (map :change-revision history))
            readers (reader-trails ctx fn-id slot-id cutoff)]
        (when (and (seq readers)
                   (every? #(and (birth %) (= readers (reader-trails ctx % slot-id (max cutoff (birth %))))) owners))
          {:owners (into #{} (mapcat #(lookups/inheritance-chain* % graph)) owners)
           :trails (sort-by #(mapv :id %) readers)})))))


(defn- installed
  [rows scope-paths id-key]
  (mapcat (fn [{:keys [id] :as row}]
            (if-let [scopes (scope-paths (id-key row))]
              (map-indexed (fn [position scope]
                             (cond-> (assoc row :scope-path scope)
                               (pos? position) (assoc :id (migration/derived-id :scoped-annotation id scope))
                               (and (pos? position) (= :input-binding-id id-key))
                               (assoc :input-binding-id (migration/derived-id :scoped-annotation (id-key row) scope))))
                           scopes)
              [row])) rows))


(defn- transfers
  [{:keys [graph]} existing {:keys [owners trails]} row]
  (let [scoped (map-indexed (fn [position trail]
                              (let [scope (mapv :id trail)
                                    projected (cond-> (assoc row :scope-path scope)
                                                (pos? position) (assoc :id (migration/derived-id :scoped-annotation (:id row) scope)))]
                                {:row projected :steps trail
                                 :lineages (into [owners] (map #(set (lookups/inheritance-chain* (:ref-fn-id %) graph))) trail)}))
                            trails)
        at-path (group-by (juxt :scope-path :target-path) (into existing (map :row) scoped))]
    (when (every? #(paths/visible-trail? at-path %) scoped)
      (mapv (comp :scope-path :row) scoped))))


(defn- named-record-readers
  [{:keys [graph birth last-birth] :as ctx} owner slot cutoff]
  (let [field (keyword (get-in graph [:slot-map slot :name]))
        entries (surface/surface-entries owner graph)
        accepted (:accepted (surface/surface-names owner graph))
        markers (zipmap (disj accepted field) (repeat (Object.)))
        marker (Object.)
        trace #(routes/forwarding-origin-index graph owner (surface/translate-arguments entries %))
        absent (trace {})
        others (trace markers)
        named (trace {field marker})
        full (trace (assoc markers field marker))
        observations (fn [index predicate]
                       (into #{} (keep (fn [{:keys [reader origin]}] (when (predicate origin) reader))) (:reads index)))
        selection #(and (= :supplied (:kind %)) (identical? marker (:value %)))
        readers (observations named selection)
        physical (set (map :slot-id readers))
        frames (into #{} (mapcat :original-frames) [absent others named full])]
    (when (and (contains? accepted field) (contains? physical slot) (< 1 (count physical))
               (every? :complete? [absent others named full])
               (= readers (observations full selection))
               (every? #(and (birth %) (<= (last-birth % Long/MAX_VALUE) cutoff))
                       (mapcat (fn [[id]] (lookups/inheritance-chain* id graph)) frames))
               (every? #(= (name field) (get-in graph [:slot-map % :name])) physical)
               (every? (fn [index]
                         (and (= readers (into #{} (keep #(when (physical (get-in % [:reader :slot-id])) (:reader %)))
                                               (:reads index)))
                              (every? #(= :absent (get-in % [:origin :kind]))
                                      (filter #(physical (get-in % [:reader :slot-id])) (:reads index)))))
                       [absent others])
               (every? #(and (seq (:uses %)) (empty? (:callbacks %)) (nil? (:item-id %))
                             (seq (routes/native-reader-slots graph %))) readers))
      (let [trails (into #{} (map (fn [reader] [(:slot-id reader) (paths/trail ctx owner reader cutoff)])) readers)]
        (when (and (= (count readers) (count trails)) (every? (comp seq second) trails))
          trails)))))


(defn- root-record-projections
  [{:keys [graph descendants versions birth declarations] :as ctx} rows {:keys [fn-id slot-id id]}]
  (let [name (keyword (get-in graph [:slot-map slot-id :name]))
        type (get-in declarations [fn-id :args name :type])
        history (versions id)
        cutoff (reduce min (map :change-revision history))
        owners (descendants fn-id)]
    (when (and (types/record-type? (types/resolve-alias type))
               (= #{fn-id} (set owners)))
      (when-let [trails (seq (named-record-readers ctx fn-id slot-id (max cutoff (birth fn-id))))]
        (let [lineage (set (lookups/inheritance-chain* fn-id graph))
              projections (for [[receiver steps] (sort-by (fn [[slot steps]] [(mapv :id steps) slot]) trails)
                                :let [scope (mapv :id steps)
                                      row {:id (migration/derived-id :annotated-input-projection id scope receiver)
                                           :fn-id fn-id :scope-path scope :target-path [receiver] :value-present false
                                           :expression-kind "projection" :projection-scope-path [] :projection-path [slot-id]}]]
                            {:row row :steps steps
                             :lineages (into [lineage] (map #(set (lookups/inheritance-chain* (:ref-fn-id %) graph))) steps)})
              at-path (group-by (juxt :scope-path :target-path) (into rows (map :row) projections))]
          (when (every? #(paths/visible-trail? at-path %) projections)
            {:rows (mapv :row projections) :history history}))))))


(defn- projection-version
  [row identity version]
  (assoc (merge row (select-keys version [:branch-id :change-id :change-revision :created-at :author-id :author-label]))
         identity (:id row) :id (migration/derived-id :annotated-input-version (:id row) (:id version))))


(defn- json-text-pin
  [{:keys [graph versions reference-users list-targets] :as ctx} owner projections]
  (let [parse-body (ids/fn-id "web.crud" :parse-json-body)
        read-body (ids/fn-id "web.crud" :_request-body)
        choose (ids/fn-id "core.logic" :if)
        then (ids/slot-id choose :then)
        parse-text (ids/fn-id "core.system" :parse-json)
        text-field (ids/slot-id parse-text :string)
        text (ids/primitive-fn-id :text)
        edge (get-in graph [:binding-by-fn-slot [parse-body then]])
        parser (:ref-fn-id edge)
        row (get-in graph [:binding-by-fn-slot [parser text-field]])
        id (:id row)
        stable (versions id)]
    ;; The original JVM reader expects a String only in the selected branch.
    ;; A checked read preserves the transport union and the lazy branch.
    (when (and (some #{parse-body} (lookups/inheritance-chain* owner graph))
               (uuid? parser) (uuid? id) (= [parse-text] (get-in graph [:fn-map parser :parent-ids]))
               (= [edge] (reference-users parser)) (not (list-targets parser))
               (= text (get-in graph [:slot-map text-field :type-fn-id]))
               (= read-body (:ref-fn-id row)) (false? (:value-present row)) (nil? (:type-override-fn-id row))
               (seq stable)
               (every? #(and (= (:root ctx) (:branch-id %)) (nil? (:deleted-at %))
                             (migration/same-edn? (mapv row shape) (mapv % shape))) stable)
               (some #(= [(:id edge) id] (:scope-path %)) projections))
      [id text])))


(defn- install-root-record
  [{:keys [graph] :as ctx} plan {:keys [fn-id slot-id id] :as raw} scopes emission]
  (let [input-id (:id (migration/input-type-record {:id fn-id}))
        field-name (get-in graph [:slot-map slot-id :name])
        members (filter #(= input-id (:fn-id %)) (get-in plan [:additions :fn-slot]))
        copies (set (cons id (map #(migration/derived-id :scoped-annotation id %) (rest scopes))))
        without-copies (filterv #(not (copies (:id %))) (get-in plan [:additions :input-binding]))]
    (if-let [{:keys [rows history]}
             (when-not (some #(= field-name (get-in graph [:slot-map (:slot-id %) :name])) members)
               (root-record-projections ctx without-copies raw))]
      (let [member {:id (migration/derived-id :annotated-input-member fn-id slot-id) :fn-id input-id
                    :slot-id slot-id :position (inc (reduce max -1 (keep :position members)))}
            versions (for [row rows version history] (projection-version row :input-binding-id version))
            root-binding (assoc emission :scope-path [])
            [read-id read-type] (json-text-pin ctx fn-id rows)
            pin (fn [id-key row]
                  (cond-> row (= (id-key row) read-id) (assoc :type-override-fn-id read-type)))]
        (-> plan
            (assoc-in [:additions :input-binding] (into (mapv (partial pin :id) (conj without-copies root-binding)) rows))
            (update-in [:additions :input-binding-version]
                       (fn [original]
                         (into (into []
                                     (keep (fn [{:keys [input-binding-id] :as version}]
                                             (cond
                                               (= id input-binding-id) (assoc version :scope-path [])
                                               (not (copies input-binding-id)) (pin :input-binding-id version))))
                                     original)
                               versions)))
            (update-in [:additions :fn-slot] conj member)
            (update-in [:additions :fn-slot-version] into (map #(projection-version member :fn-slot-id %) history))
            (update-in [:mapping :binding-origins]
                       #(into (into {} (remove (comp copies val)) %)
                              (map (fn [{:keys [fn-id scope-path target-path id]}] [[[fn-id scope-path] target-path] id]))
                              (conj rows root-binding)))))
      plan)))


(defn replay
  "Place an unchanged type-only binding at each original physical reader."
  [source plan {:keys [declarations prepared]} with-schema history]
  (let [[root & siblings] (:branch source)
        cross (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        candidates (filter #(and (cross (:id %)) (:type-override-fn-id %) (false? (:value-present %))
                                 (nil? (:ref-fn-id %))) (:binding source))]
    (if (and prepared history (seq candidates) root (empty? siblings) (nil? (:base-branch-id root)) (empty? (:branch-merge source)))
      (let [rows (get-in plan [:additions :input-binding])
            emitted (into {} (map (juxt :id identity)) rows)
            installed-lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
            graph (assoc (lookups/build-lookups {:fns (:fn source) :slots (:slot source) :fn-slots (:fn-slot source)
                                                 :bindings (:binding source) :list-items (:binding-list-item source)})
                         :namespace-paths (ns-path/path-map (:ns source)))
            owners (set (map :fn-id candidates))
            descendants (reduce (fn [found {:keys [id]}]
                                  (reduce #(update %1 %2 (fnil conj []) id)
                                          found (filter owners (lookups/inheritance-chain* id graph))))
                                {} (:fn source))
            ctx {:graph graph :root (:id root) :descendants descendants
                 :declarations (into {} (map (juxt :fn-id identity)) declarations)
                 :prepared prepared :paths (:namespace-paths graph) :last-birth @history
                 :birth (update-vals (group-by :fn-id (:fn-version source))
                                     #(when (every? (comp pos-int? :change-revision) %) (reduce min (map :change-revision %))))
                 :versions (group-by :binding-id (:binding-version source))
                 :reference-users (group-by :ref-fn-id (:binding source))
                 :list-targets (into #{} (keep :ref-fn-id) (:binding-list-item source))
                 :bindings-by-id (into {} (map (juxt :id identity)) (:binding source))
                 :list-uses (scoped/list-uses source emitted installed-lists (:id root))
                 :list-rows emitted}
            paths (with-schema
                    #(reduce (fn [paths {:keys [id fn-id slot-id type-override-fn-id description] :as row}]
                               (let [emission (emitted id)]
                                 (if-let [proof (when (= [fn-id [] [slot-id] nil type-override-fn-id description]
                                                         (mapv emission [:fn-id :scope-path :target-path :expression-kind :type-override-fn-id :description]))
                                                  (claim ctx row))]
                                   (if-let [scopes (transfers ctx (into [] (installed rows paths :id)) proof emission)]
                                     (assoc paths id scopes)
                                     paths)
                                   paths)))
                             {} (sort-by :id candidates)))
            moved (filter #(paths (:id %)) rows)
            rewritten (vec (installed rows paths :id))
            annotated (-> plan
                          (update :exceptions #(filterv (fn [{:keys [code id]}]
                                                          (not (and (= :cross-reference-input code) (paths id)))) %))
                          (assoc-in [:additions :input-binding] rewritten)
                          (update-in [:additions :input-binding-version] #(vec (installed % paths :input-binding-id)))
                          (update-in [:mapping :binding-origins]
                                     #(into (into {} (remove (comp paths val)) %)
                                            (map (fn [{:keys [id fn-id scope-path target-path]}]
                                                   [[[fn-id scope-path] target-path] id]))
                                            (installed moved paths :id))))]
        (with-schema #(reduce (fn [result {:keys [id] :as row}]
                                (if-let [scopes (paths id)]
                                  (install-root-record ctx result row scopes (emitted id))
                                  result))
                              annotated (sort-by :id candidates))))
      plan)))
