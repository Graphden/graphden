(ns graphden.input.offline-annotations
  "Recover the original reference scopes of published type annotations."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.callback-map :as callback-map]
    [graphden.input.legacy-lookup-reads :as legacy-lookups]
    [graphden.input.migration :as migration]
    [graphden.input.offline-forward-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-types :as offline-types]
    [graphden.input.source-annotations :as annotations]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.field-history :as history]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.types.core :as types]
    [graphden.types.field-receipt :as receipt]
    [graphden.types.nominal :as nominal]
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
  [{:keys [graph versions birth root] descendant-ids :descendants :as ctx} {:keys [fn-id slot-id id] :as row}]
  (let [history (versions id)
        owners (descendant-ids fn-id)]
    (when (and (authored? ctx row) (seq owners) (seq history)
               (every? #(and (= root (:branch-id %)) (nil? (:deleted-at %))
                             (uuid? (:change-id %)) (pos-int? (:change-revision %))
                             (migration/same-edn? (mapv row shape) (mapv % shape))) history))
      (let [cutoff (apply min (map :change-revision history))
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
  [{:keys [graph birth last-birth] :as ctx} owner slot cutoff & [expected-readers]]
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
    (when (and (contains? accepted field)
               (if expected-readers
                 (= expected-readers physical)
                 (and (contains? physical slot) (< 1 (count physical))))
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
  [{:keys [graph versions birth declarations] descendant-ids :descendants :as ctx} rows {:keys [fn-id slot-id id]}]
  (let [name (keyword (get-in graph [:slot-map slot-id :name]))
        type (get-in declarations [fn-id :args name :type])
        history (versions id)
        cutoff (apply min (map :change-revision history))
        owners (descendant-ids fn-id)]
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
  [row entity-id version]
  (assoc (merge (dissoc row :org-id)
                (select-keys version [:branch-id :change-id :change-revision :created-at :author-id :author-label]))
         entity-id (:id row) :id (migration/derived-id :annotated-input-version (:id row) (:id version))))


(def ^:private json-parser (ids/fn-id "web.crud" :parse-json-body))


(def ^:private configuration-result (ids/fn-id "app.ui-components" :configuration-result))


(def ^:private html-error-response (ids/fn-id "web.crud" :html-error-response))


(def ^:private branch-reference (ids/fn-id "app.branches" :resolve-branch-ref))


(def ^:private request-body-field (ids/slot-id (ids/fn-id "web.crud" :_request-body) :request))


(def ^:private request-reader-fields
  #{request-body-field (ids/slot-id (ids/fn-id "web.crud" :_request-content-type) :request)})


(defn- named-reader-trails
  [{:keys [graph birth last-birth] :as ctx} owner pin slot fields]
  (when-let [cutoff (birth owner)]
    (if (:ref-fn-id pin)
      (let [trace (routes/reference-reader-index graph owner pin {})
            readers (into #{} (mapcat val)
                          (filter #(= (:id pin) (:binding-id (key %))) (:readers-by-origin trace)))]
        (when (and (:complete? trace) (every? #(<= (last-birth % Long/MAX_VALUE) cutoff) (:frame-fn-ids trace))
                   (every? #(and (empty? (:callbacks %)) (nil? (:item-id %))
                                 (seq (routes/native-reader-slots graph %))) readers))
          (into #{} (map (fn [reader] [(:slot-id reader) (paths/trail ctx owner reader cutoff)])) readers)))
      (named-record-readers ctx owner slot cutoff fields))))


(defn- json-request-trails
  [ctx owner pin]
  (named-reader-trails ctx owner pin request-body-field request-reader-fields))


(defn- original-template-pin?
  [{:keys [root birth versions]} {:keys [id fn-id org-id] :as pin}]
  (let [[version & later] (versions id)]
    (and (nil? org-id)
         (= id (ids/binding-id fn-id (:slot-id pin)))
         version (empty? later) (= root (:branch-id version)) (nil? (:deleted-at version))
         (= (birth fn-id) (:change-revision version))
         (migration/same-edn? (mapv pin shape) (mapv version shape)))))


(defn- stable-template-pin?
  [ctx expected-type {:keys [ref-fn-id type-override-fn-id value-present] :as pin}]
  (and (false? value-present)
       (not-any? some? (map pin [:value :required :resolver-fn-id :terminal :list-append :list-closed]))
       (or (and (uuid? ref-fn-id) (nil? type-override-fn-id))
           (and (nil? ref-fn-id) (uuid? expected-type) (= expected-type type-override-fn-id)))
       (original-template-pin? ctx pin)))


(defn- literal-template-trails
  [{:keys [graph birth last-birth] :as ctx} owner {:keys [id slot-id] :as pin}]
  (let [cutoff (birth owner)
        entries (surface/surface-entries owner graph)
        accepted (:accepted (surface/surface-names owner graph))
        arguments (surface/translate-arguments entries (zipmap accepted (repeat (Object.))))
        observe (fn [supplied]
                  (let [index (routes/literal-reader-index graph owner pin supplied)
                        [origin & others] (keys (:readers-by-origin index))
                        readers (get-in index [:readers-by-origin origin])]
                    (when (and (:complete? index) (empty? others) (seq readers)
                               (= [:writer :value id [] [] slot-id]
                                  (mapv origin [:kind :writer-kind :binding-id :uses :callbacks :slot-id]))
                               (every? #(<= (last-birth % Long/MAX_VALUE) cutoff) (:frame-fn-ids index))
                               (every? #(and (empty? (:callbacks %)) (nil? (:item-id %))
                                             (seq (routes/native-reader-slots graph %))) readers))
                      (into #{} (map (fn [reader] [(:slot-id reader) (paths/trail ctx owner reader cutoff)])) readers))))
        without-inputs (when cutoff (observe {}))]
    (when (and without-inputs (= without-inputs (observe arguments)))
      without-inputs)))


(defn- plain-form-pin?
  [ctx field {:keys [fn-id value-present value] :as raw} emitted]
  (let [metadata [:org-id :ref-fn-id :resolver-fn-id :type-override-fn-id :required
                  :description :terminal :list-append :list-closed]]
    (and (original-template-pin? ctx raw)
         (not-any? some? (map raw metadata))
         (not-any? some? (map emitted metadata))
         (= [fn-id [] [field] (when value-present "value") value-present]
            (mapv emitted [:fn-id :scope-path :target-path :expression-kind :value-present]))
         (if value-present
           (and (map? value) (migration/same-edn? value (:value emitted)))
           (and (false? value-present) (nil? value) (nil? (:value emitted)))))))


(defn- compatible-template-pin?
  [ctx field raw emitted form-pins? literal-pins?]
  (if (or form-pins? (and literal-pins? (:value-present raw)))
    (plain-form-pin? ctx field raw emitted)
    (and (stable-template-pin? ctx nil raw)
         (= [(:fn-id raw) [] [field] "ref" (:ref-fn-id raw)]
            (mapv emitted [:fn-id :scope-path :target-path :expression-kind :ref-fn-id])))))


(defn- json-request-claims
  [{:keys [graph birth declarations paths] descendant-ids :descendants :as ctx}]
  (let [owners (descendant-ids json-parser)
        declaration (declarations json-parser)
        stored (get-in graph [:fn-map json-parser])
        trails (json-request-trails ctx json-parser nil)
        pins (keep #(get-in graph [:binding-by-fn-slot [% request-body-field]]) owners)
        by-owner (into {} (map (juxt :fn-id identity)) pins)]
    (when (and (birth json-parser) (some #{json-parser} owners) declaration (nil? (:org-id stored))
               (= "web.crud" (:namespace declaration) (paths (:namespace-id stored)))
               (= 3 (count trails)) (= request-reader-fields (into #{} (map first) trails))
               (every? (comp seq second) trails)
               (every? #(stable-template-pin? ctx (ids/fn-id "web.ring-adapter" :ring-request-shape) %) pins)
               (every? #(= trails (json-request-trails ctx % (by-owner %))) (remove #{json-parser} owners))
               (not-any? (fn [owner]
                           (some #(get-in graph [:binding-by-fn-slot [owner %]])
                                 (disj request-reader-fields request-body-field))) owners))
      {:owners owners :trails trails :pins pins})))


(defn- installed-json-request?
  [plan]
  (let [field (migration/derived-id :json-request-field json-parser)]
    (some #(= field (:id %)) (get-in plan [:additions :slot]))))


(defn- published-owner-stamps
  [{:keys [fn-versions root]} owner]
  (let [versions (fn-versions owner)]
    (when (and (seq versions)
               (every? #(and (= root (:branch-id %)) (nil? (:deleted-at %))
                             (uuid? (:change-id %)) (pos-int? (:change-revision %))) versions))
      versions)))


(defn- json-request-adaptations
  [plan pins reader-addresses]
  (let [rows (get-in plan [:additions :input-binding])
        by-id (into {} (map (juxt :id identity)) rows)
        by-owner (group-by :fn-id rows)
        memberships (group-by :fn-id (get-in plan [:additions :fn-slot]))]
    (mapv (fn [{:keys [id fn-id ref-fn-id type-override-fn-id]}]
            (let [saved (by-id id)
                  input-id (:id (migration/input-type-record {:id fn-id}))
                  member (filter #(= request-body-field (:slot-id %)) (memberships input-id))
                  projections (filter #(and (= "projection" (:expression-kind %))
                                            (= [] (:projection-scope-path %))
                                            (= [request-body-field] (:projection-path %))
                                            (reader-addresses ((juxt :scope-path :target-path) %)))
                                      (by-owner fn-id))]
              (when (and (= [fn-id ref-fn-id type-override-fn-id] (mapv saved [:fn-id :ref-fn-id :type-override-fn-id]))
                         (= [] (:scope-path saved)) (= [request-body-field] (:target-path saved))
                         (= (when ref-fn-id "ref") (:expression-kind saved))
                         (if ref-fn-id
                           (and (empty? member) (empty? projections))
                           (and (= 1 (count member)) (= (count reader-addresses) (count projections)))))
                {:pin id :type type-override-fn-id
                 :copies (into #{} (map :id) projections) :members (into #{} (map :id) member)})))
          pins)))


(defn- json-request-members
  [{:keys [graph] :as ctx} plan owners field replaced]
  (let [by-type (group-by :fn-id (get-in plan [:additions :fn-slot]))
        fields (into (:slot-map graph) (map (juxt :id identity)) (get-in plan [:additions :slot]))]
    (mapv (fn [owner]
            (let [input-id (:id (migration/input-type-record {:id owner}))
                  prior (by-type input-id)]
              (when-let [versions (when-not (some #(and (not (replaced (:id %)))
                                                        (= "request" (:name (fields (:slot-id %))))) prior)
                                    (if (:installed? ctx)
                                      ((:fn-versions ctx) owner)
                                      (published-owner-stamps ctx owner)))]
                (let [position (or (some #(when (replaced (:id %)) (:position %)) prior)
                                   (inc (reduce max -1 (keep :position prior))))
                      member {:id (migration/derived-id :json-request-member owner)
                              :fn-id input-id :slot-id field :position position
                              :org-id (get-in graph [:fn-map owner :org-id])}]
                  {:member member :versions (mapv #(projection-version member :fn-slot-id %) versions)}))))
          (sort owners))))


(defn- install-json-request
  [{:keys [graph] :as ctx} plan {:keys [owners trails pins reader-stamps adaptations]} stamps]
  (let [field (migration/derived-id :json-request-field json-parser)
        lineages (into #{} (mapcat #(lookups/inheritance-chain* % graph)) owners)
        projections (mapv (fn [[reader steps]]
                            (let [scope (mapv :id steps)
                                  row {:id (migration/derived-id :json-request-reader json-parser scope reader)
                                       :fn-id json-parser :scope-path scope :target-path [reader] :value-present false
                                       :expression-kind "projection" :projection-scope-path [] :projection-path [field]}]
                              {:row row :steps steps
                               :lineages (into [lineages] (map #(set (lookups/inheritance-chain* (:ref-fn-id %) graph))) steps)}))
                          (sort-by (fn [[reader trail]] [(mapv :id trail) reader]) trails))
        rows (mapv :row projections)
        addresses (into #{} (map (juxt :scope-path :target-path)) rows)
        adaptations (or adaptations (json-request-adaptations plan pins addresses))]
    (if (every? some? adaptations)
      (let [moved (into #{} (map :pin) adaptations)
            typed (into {} (keep (fn [{:keys [pin type]}] (when type [pin type]))) adaptations)
            nullable-id (migration/derived-id :json-request-nullable json-parser)
            nullable-type (when-let [type (first (vals typed))]
                            {:id nullable-id :parent-ids [] :constraint [:union :null [nominal/tag (str type)]]})
            copies (into #{} (mapcat :copies) adaptations)
            old-members (into #{} (mapcat :members) adaptations)
            memberships (json-request-members ctx plan owners field old-members)
            revise (fn [id-key entries]
                     (into [] (comp (remove (comp copies id-key))
                                    (map #(cond-> %
                                            (moved (id-key %)) (assoc :target-path [field])
                                            (typed (id-key %)) (assoc :type-override-fn-id nullable-id)))) entries))
            stored (into (revise :id (get-in plan [:additions :input-binding])) rows)
            at-path (group-by (juxt :scope-path :target-path) stored)]
        (if (and (every? some? memberships) (every? #(paths/visible-trail? at-path %) projections)
                 (every? (fn [{:keys [scope-path target-path id]}]
                           (= [id] (mapv :id (filter #(lineages (:fn-id %)) (at-path [scope-path target-path]))))) rows))
          (-> plan
              (update :exceptions #(filterv (fn [{:keys [code id]}]
                                              (not (and (= :cross-reference-input code) (moved id)))) %))
              (cond-> nullable-type
                (update-in [:additions :fn] conj nullable-type)
                nullable-type (update-in [:additions :fn-version] into
                                         (map (partial projection-version (dissoc nullable-type :parent-ids) :fn-id)) stamps))
              (update-in [:additions :slot] conj {:id field :name "request" :type-fn-id (ids/primitive-fn-id :any) :required false})
              (update-in [:additions :fn-slot] #(into (filterv (comp not old-members :id) %) (map :member) memberships))
              (update-in [:additions :fn-slot-version]
                         #(into (filterv (comp not old-members :fn-slot-id) %)
                                (mapcat :versions) memberships))
              (assoc-in [:additions :input-binding] stored)
              (update-in [:additions :input-binding-version]
                         #(into (revise :input-binding-id %)
                                (for [row rows stamp (if reader-stamps [(reader-stamps (:scope-path row))] stamps)] (projection-version row :input-binding-id stamp))))
              (update-in [:mapping :binding-origins]
                         #(into (into {} (remove (comp (into copies moved) val)) %)
                                (map (fn [{:keys [fn-id scope-path target-path id]}] [[[fn-id scope-path] target-path] id]))
                                (into rows (filter (comp moved :id) stored)))))
          plan))
      plan)))


(defn- install-template-projections
  [plan owners stamps projections renamed]
  (let [rows (mapv :row projections)
        at-path (group-by (juxt :scope-path :target-path) (into (get-in plan [:additions :input-binding]) rows))]
    (if (and (seq projections) (every? some? projections)
             (every? #(paths/visible-trail? at-path %) projections)
             (every? (fn [{:keys [scope-path target-path id]}]
                       (= [id] (mapv :id (filter #(owners (:fn-id %)) (at-path [scope-path target-path]))))) rows))
      (-> plan
          (update :exceptions #(filterv (fn [{:keys [code id]}]
                                          (not (and (= :rename-projection-required code) (renamed id)))) %))
          (update-in [:additions :input-binding] into rows)
          (update-in [:additions :input-binding-version] into
                     (for [row rows stamp stamps] (projection-version row :input-binding-id stamp)))
          (update-in [:mapping :binding-origins] into
                     (map (fn [{:keys [fn-id scope-path target-path id]}] [[[fn-id scope-path] target-path] id])) rows))
      plan)))


(defn- template-projection?
  [row field]
  (and (= ["projection" [] field false]
          (mapv row [:expression-kind :projection-scope-path :projection-path :value-present]))
       (not-any? some? (map row [:org-id :value :ref-fn-id :resolver-fn-id :type-override-fn-id
                                 :required :description :terminal :public-name]))))


(defn- open-template-trail
  [at-path lineage [receiver original]]
  (let [field [receiver]]
    (loop [steps original]
      (let [scope (mapv :id steps)
            occupied (into []
                           (mapcat (fn [from]
                                     (let [owners (set (lineage (:ref-fn-id (nth steps (dec from)))))]
                                       (for [item (filter (comp owners :fn-id) (at-path [(subvec scope from) field]))]
                                         [from item]))))
                           (range 1 (inc (count steps))))
            [[from row] & extra] occupied]
        (cond
          (nil? row) [receiver steps]
          (and (empty? extra) (< from (count steps)) (template-projection? row field))
          (recur (subvec steps 0 from))
          :else nil)))))


(defn- existing-template-relay
  [at-path {:keys [owner field]} [reader steps]]
  (when-let [index (first (keep-indexed #(when (= owner (:ref-fn-id %2)) %1) steps))]
    (let [scope (mapv :id (subvec steps (inc index)))
          [row & others] (filter #(= owner (:fn-id %)) (at-path [scope [reader]]))]
      (when (and (empty? others) (seq scope) (template-projection? row [field]))
        [field (subvec steps 0 (inc index))]))))


(defn- template-alias-pin
  [{:keys [graph birth] :as ctx} template field trails emitted {:keys [id fn-id] :as pin}]
  (let [[member & others] (filter #(= field (get-in graph [:slot-map (:slot-id %) :source-slot-id]))
                                  (get-in graph [:fn-slots-by-fn fn-id]))
        input-alias (:slot-id member)
        slot (get-in graph [:slot-map input-alias])
        row (emitted id)]
    (when (and member (empty? others) (some #{template} (rest (lookups/inheritance-chain* fn-id graph)))
               (= (:type-fn-id slot) (get-in graph [:slot-map field :type-fn-id]))
               (false? (:required slot))
               (plain-form-pin? ctx field pin row)
               (false? (:value-present pin)))
      (let [name (keyword (:name slot))
            readers (:readers (routes/supplied-reader-ownership graph fn-id name))
            observed (into #{} (map (fn [reader] [(:slot-id reader) (paths/trail ctx fn-id reader (birth fn-id))])) readers)]
        (when (and (seq trails) (= (count readers) (count trails)) (= trails observed))
          {:writer id :owner fn-id :field input-alias :membership (:id member)})))))


(defn- attach-template-aliases
  [plan aliases]
  (let [project (fn [writer-key row]
                  (if-let [field (get-in aliases [(writer-key row) :field])]
                    (assoc row :expression-kind "projection" :projection-scope-path [] :projection-path [field])
                    row))]
    (-> plan
        (update-in [:additions :input-binding] #(mapv (partial project :id) %))
        (update-in [:additions :input-binding-version] #(mapv (partial project :input-binding-id) %))
        (update-in [:mapping :proved-rename-memberships]
                   #(into (or % #{}) (map :membership) (vals aliases))))))


(defn- drop-equivalent-template-captures
  "An authenticated alias makes the inherited projection read the same cell
   as a local callback capture. Remove only generated, unreferenced copies."
  [ctx plan by-id aliases projections]
  (let [versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
        captures (into #{}
                       (keep (fn [[{:keys [writer owner field]} {:keys [row]}]]
                               (let [{:keys [scope-path target-path]} row
                                     id (migration/derived-id :callback-envelope-original-read owner scope-path target-path)
                                     capture (by-id id)
                                     [version & later] (versions id)
                                     alias-version (first (get-in ctx [:versions writer]))]
                                 (when (and row (callback-map/original-capture? capture)
                                            (= [[] [field]] (mapv capture [:projection-scope-path :projection-path]))
                                            (not (get-in ctx [:bindings-by-id id]))
                                            (not (contains? (:existing-input-ids ctx) id))
                                            version (empty? later) (= (:root ctx) (:branch-id version))
                                            (nil? (:deleted-at version)) (pos-int? (:change-revision version))
                                            (<= (:change-revision alias-version) (:change-revision version))
                                            (= capture (select-keys (assoc version :id id) (keys capture))))
                                   id))))
                       (for [input-alias (vals aliases) projection projections] [input-alias projection]))
        paths (juxt :scope-path :target-path :projection-scope-path :projection-path)]
    (if (and (seq captures)
             (not-any? #(some captures (mapcat identity (paths %)))
                       (concat (get-in plan [:additions :input-binding])
                               (get-in plan [:additions :input-binding-version])))
             (not-any? #(some captures (tree-seq coll? seq (:constraint %)))
                       (concat (get-in plan [:changes :fn]) (get-in plan [:additions :fn]))))
      (-> plan
          (update-in [:additions :input-binding] #(filterv (complement (comp captures :id)) %))
          (update-in [:additions :input-binding-version] #(filterv (complement (comp captures :input-binding-id)) %))
          (update-in [:mapping :binding-origins] #(into {} (remove (comp captures val)) %)))
      plan)))


(defn- install-template-input
  [{:keys [graph declarations paths] descendant-ids :descendants :as ctx} plan
   {:keys [template argument annotation? physical-type source-field readers reader-count projection-kind
           follow-projections? form-pins? literal-pins? renamed-pins? relay]}]
  (let [field (ids/slot-id template argument)
        owner (get-in graph [:fn-map template])
        declaration (declarations template)
        slot (get-in graph [:slot-map field])
        owners (descendant-ids template)
        stamps (published-owner-stamps ctx template)]
    (if (and stamps (some #{template} owners) declaration (nil? (:org-id owner))
             (= (:namespace declaration) (paths (:namespace-id owner)))
             (annotation? (get-in declaration [:args argument]))
             (= physical-type (:type-fn-id slot))
             (= source-field (:source-slot-id slot)))
      (let [trails (named-reader-trails ctx template nil field readers)
            lineage (fn [id] (lookups/inheritance-chain* id graph))
            pin (fn [id] (some #(get-in graph [:binding-by-fn-slot [% field]]) (lineage id)))
            pins (into #{} (keep pin) owners)
            by-id (into {} (map (juxt :id identity)) (get-in plan [:additions :input-binding]))
            aliases (when renamed-pins?
                      (into {} (comp (keep (partial template-alias-pin ctx template field trails by-id))
                                     (map (juxt :writer identity))) pins))]
        (if (and (= reader-count (count trails))
                 (= readers (into #{} (map first) trails))
                 (every? (comp seq second) trails)
                 (every? #(or (contains? aliases (:id %))
                              (compatible-template-pin? ctx field % (by-id (:id %)) form-pins? literal-pins?)) pins)
                 (every? (fn [id]
                           (let [row (pin id)]
                             (or (and (= id (:fn-id row)) (contains? aliases (:id row)))
                                 (= trails (if (and (or form-pins? literal-pins?) (:value-present row))
                                             (literal-template-trails ctx id row)
                                             (named-reader-trails ctx id row field readers))))))
                         (remove #{template} owners)))
          (let [adapted (if (seq aliases) (attach-template-aliases plan aliases) plan)
                lineages (into #{} (mapcat lineage) owners)
                proved (get-in adapted [:mapping :proved-rename-memberships] #{})
                renamed (into #{} (filter (fn [id]
                                            (every? (fn [member]
                                                      (let [slot (:slot-id member)]
                                                        (or (= field slot) (proved (:id member))
                                                            (nil? (get-in graph [:slot-map slot :source-slot-id])))))
                                                    (mapcat #(get-in graph [:fn-slots-by-fn %]) (lineage id))))) owners)
                trails (if follow-projections?
                         (let [at-path (group-by (juxt :scope-path :target-path) (vals by-id))
                               lowered (mapv #(or (open-template-trail at-path lineage %)
                                                  (when relay (existing-template-relay at-path relay %))) trails)]
                           (if relay (distinct lowered) lowered))
                         trails)
                projections (mapv (fn [[reader steps]]
                                    (when (seq steps)
                                      (let [scope (mapv :id steps)
                                            row {:id (migration/derived-id projection-kind template scope reader)
                                                 :fn-id template :scope-path scope :target-path [reader] :value-present false
                                                 :expression-kind "projection" :projection-scope-path [] :projection-path [field]}]
                                        {:row row :steps steps
                                         :lineages (into [lineages] (map #(set (lineage (:ref-fn-id %)))) steps)})))
                                  (sort-by (fn [[reader steps]] [(mapv :id steps) reader]) trails))
                [member & others] (filter #(= field (:slot-id %)) (get-in graph [:fn-slots-by-fn template]))
                adapted (if (seq aliases)
                          (drop-equivalent-template-captures ctx adapted by-id aliases projections)
                          adapted)
                projected (install-template-projections adapted lineages stamps projections renamed)]
            (if (identical? adapted projected)
              plan
              (cond-> projected
                (and member (empty? others))
                (update-in [:mapping :proved-rename-memberships] (fnil conj #{}) (:id member)))))
          plan))
      plan)))


(defn- install-configuration-outcome
  [ctx plan]
  (let [module "app.ui-components"]
    (install-template-input ctx plan
                            {:template configuration-result :argument :outcome :reader-count 14
                             :annotation? #{{:type :_configuration-outcome}}
                             :physical-type (ids/fn-id module :_configuration-outcome)
                             :source-field (ids/slot-id (ids/fn-id module :_configuration-succeeded?) :outcome)
                             :projection-kind :configuration-outcome-reader
                             :readers (into #{} (map #(ids/slot-id (ids/fn-id module %) :outcome))
                                            [:_configuration-succeeded? :_configuration-value
                                             :_configuration-failure-type :_configuration-failure-reason])})))


(defn- install-response-signature
  [ctx plan]
  (install-template-input ctx plan
                          {:template legacy-lookups/response-signature :argument :resp :reader-count 6
                           :annotation? #(= [:any false] ((juxt :type :required) %))
                           :physical-type (ids/primitive-fn-id :jsonb)
                           :source-field #uuid "6b18030a-3772-579c-bdf0-33e42e3fcaa6"
                           :projection-kind :response-signature-reader
                           :readers (set (keys legacy-lookups/response-ports))}))


(defn- same-template-reader?
  [graph owner binding field]
  (let [entries (surface/surface-entries owner graph)
        accepted (:accepted (surface/surface-names owner graph))
        arguments #(surface/translate-arguments entries %)
        observations (fn [args]
                       (let [trace (routes/reference-reader-index graph owner binding (arguments args))]
                         (when (:complete? trace)
                           (into #{} (mapcat val)
                                 (filter #(= (:id binding) (:binding-id (key %))) (:readers-by-origin trace))))))]
    (and (= #{:resp} accepted)
         (every? #(= #{{:fn-id owner :slot-id field :name :default :callbacks [] :uses []}} (observations %))
                 [{} {:resp nil} {:resp (Object.)}]))))


(defn- response-defaults
  [{:keys [graph birth last-birth reference-users list-uses versions item-versions fn-versions] :as ctx} plan]
  (let [lookup (ids/fn-id "core.collections" :get-in)
        coalesce (ids/fn-id "core.logic" :coalesce)
        original-field (ids/slot-id lookup :default)
        field (ids/slot-id coalesce :default)
        value-field (ids/slot-id coalesce :value)
        items (mapcat val (:items-by-binding graph))
        by-callee (group-by :ref-fn-id items)
        list-slot (ids/slot-id (ids/fn-id "core.collections" :vec) :coll)
        list-id (ids/binding-id legacy-lookups/response-signature list-slot)
        parents #(get-in graph [:fn-map % :parent-ids])
        raw #(get-in graph [:binding-by-fn-slot [%1 %2]])
        rows (get-in plan [:additions :input-binding])
        signature-field legacy-lookups/response-field
        signature-proven? (some (fn [{:keys [id fn-id expression-kind scope-path target-path projection-path]}]
                                  (and (= legacy-lookups/response-signature fn-id) (= "projection" expression-kind)
                                       (= [signature-field] projection-path)
                                       (= id (migration/derived-id :response-signature-reader fn-id scope-path (first target-path)))))
                                rows)
        occupied (set (map (juxt :fn-id :scope-path :target-path) rows))
        pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        claims (into #{}
                     (keep (fn [{:keys [id fn-id scope-path target-path ref-fn-id expression-kind]}]
                             (let [binding (raw fn-id original-field)
                                   head (:ref-fn-id (raw fn-id value-field))
                                   [item & others] (by-callee fn-id)]
                               (when (and signature-proven? (pending id) (= id (:id binding)) (= [] scope-path)
                                          (= [original-field] target-path) (= "ref" expression-kind)
                                          (= [coalesce] (parents fn-id))
                                          (= [lookup] (parents head) (parents ref-fn-id))
                                          (= list-id (:binding-id item)) (empty? others) (list-uses (:id item))
                                          (empty? (reference-users fn-id))
                                          (empty? (get-in graph [:children-by-fn fn-id]))
                                          (not-any? #(= fn-id (:ref-fn-id %)) (mapcat val versions))
                                          (not-any? #(some #{fn-id} (:parent-ids %)) (mapcat val fn-versions))
                                          (not-any? #(and (= fn-id (:ref-fn-id %)) (not= (:id item) (:item-id %))) item-versions)
                                          (birth fn-id) (<= (last-birth fn-id Long/MAX_VALUE) (birth fn-id))
                                          (stable-template-pin? ctx nil binding)
                                          (not (occupied [fn-id [] [field]]))
                                          (same-template-reader? graph fn-id binding field))
                                 id))))
                     rows)
        relocate (fn [key rows]
                   (mapv #(cond-> % (claims (key %)) (assoc :target-path [field])) rows))]
    (if (seq claims)
      (-> plan
          (update :exceptions #(filterv (fn [{:keys [id code]}]
                                          (not (and (= :cross-reference-input code) (claims id)))) %))
          (update-in [:additions :input-binding] (partial relocate :id))
          (update-in [:additions :input-binding-version] (partial relocate :input-binding-id))
          (update-in [:mapping :binding-origins]
                     #(into {} (map (fn [[[[owner scope] path] id]]
                                      [[[owner scope] (if (claims id) [field] path)] id])) %)))
      plan)))


(defn- list-input-reads
  [graph owner arguments fields]
  (let [entries (surface/surface-entries owner graph)
        trace (routes/forwarding-origin-index graph owner (surface/translate-arguments entries arguments))]
    (when (:complete? trace)
      (let [reads (filter #(fields (get-in % [:reader :slot-id])) (:reads trace))]
        (when (and (= fields (set (map (comp :slot-id :reader) reads)))
                   (= (count fields) (count reads)))
          (into {} (map (juxt (comp :slot-id :reader) identity)) reads))))))


(defn- html-response-reader
  [{:keys [graph list-rows bindings-by-id last-birth] :as ctx} owners cutoff source-field reader]
  (let [{:keys [fn-id slot-id item-id item-owner callbacks]} reader
        item (list-rows item-id)
        [list-edge & more] (:scope-path item)
        binding (bindings-by-id list-edge)]
    (when (and (= fn-id item-owner (:fn-id item))
               (= "projection" (:expression-kind item)) (= [slot-id] (:projection-path item))
               (empty? (:projection-scope-path item)) (empty? callbacks)
               (uuid? list-edge) (empty? more) (:list-append binding)
               (<= (last-birth fn-id Long/MAX_VALUE) cutoff))
      (when-let [steps (not-empty (paths/trail ctx html-error-response reader cutoff))]
        (let [scope (mapv :id steps)
              row {:id (migration/derived-id :html-error-input html-error-response scope slot-id)
                   :fn-id html-error-response :scope-path scope :target-path [slot-id] :value-present false
                   :expression-kind "projection" :projection-scope-path [] :projection-path [source-field]}]
          {:row row :steps steps
           :lineages (into [owners] (map #(set (lookups/inheritance-chain* (:ref-fn-id %) graph))) steps)})))))


(defn- domain-entry
  [graph {:keys [slot-id id position]}]
  (let [field (get-in graph [:slot-map slot-id])
        {:keys [before-id after before-required]} (history/revision field)
        token (when after (history/token (with-meta field {::history/logical-type after})))]
    (when (and token (= before-id (:type-fn-id field))
               (or (nil? before-required) (= before-required (:required field))))
      [(str slot-id) (str before-id) (str id) position token])))


(defn- append-domains
  [row domains]
  (if (seq domains)
    (update row :constraint
            (fn [constraint]
              (let [entries (into (vec (get constraint 1)) domains)]
                (assoc (or constraint [receipt/tag []]) 1 (vec (sort-by #(nth % 3) (distinct entries)))))))
    row))


(defn- install-html-error-domains
  [{:keys [graph fn-versions declarations last-birth birth root]} plan original fields readers]
  (let [id html-error-response
        output (get-in graph [:fn-map id :return-type-fn-id])
        output-row (get-in graph [:fn-map output])
        output-history (fn-versions output)
        output-members (get-in graph [:fn-slots-by-fn output])
        output-fields (into #{} (map #(ids/slot-id output %)) [:status :headers])
        output-domains (mapv (partial domain-entry graph) (filter (comp output-fields :slot-id) output-members))
        input-fields (into (set (keys fields)) readers)
        input-members (filterv (comp input-fields :slot-id) (get-in plan [:additions :fn-slot]))
        input-domains (group-by :fn-id input-members)
        input-types (into {} (map (juxt :id identity)) (get-in plan [:additions :fn]))
        root-members (into #{} (keep (fn [{:keys [id slot-id]}] (when (fields slot-id) id))) input-members)
        rewrite-members (fn [key rows]
                          (mapv #(cond-> % (root-members (key %)) (assoc :input-default {:value nil})) rows))
        append-inputs (fn [key row] (append-domains row (map (partial domain-entry graph) (input-domains (key row)))))]
    (if (and (not= plan original) (= #uuid "c26b7aaf-8e65-55ed-878f-fb15864d1415" output)
             (= {:status :int :headers :text-map :body :text} (:return-type (declarations id)))
             (= 3 (count output-members)) (= 2 (count output-domains)) (every? some? output-domains)
             (= input-fields (set (map :slot-id input-members)))
             (every? some? (map (partial domain-entry graph) input-members))
             (every? (fn [type-id]
                       (let [row (input-types type-id)]
                         (and row (or (nil? (:constraint row)) (receipt/receipt? (:constraint row))))))
                     (keys input-domains))
             (not-any? #(and (= output (:return-type-fn-id %)) (not= id (:id %))) (vals (:fn-map graph)))
             (not-any? #(= output (:type-fn-id %)) (vals (:slot-map graph)))
             (not-any? #(= output (:id %)) (get-in plan [:changes :fn]))
             (nil? (:constraint output-row)) (seq output-history)
             (every? #(= root (:branch-id %)) output-history)
             (<= (last-birth output Long/MAX_VALUE) (birth id)))
      (-> plan
          (update-in [:additions :fn] #(mapv (partial append-inputs :id) %))
          (update-in [:additions :fn-version] #(mapv (partial append-inputs :fn-id) %))
          (update-in [:additions :fn-slot] (partial rewrite-members :id))
          (update-in [:additions :fn-slot-version] (partial rewrite-members :fn-slot-id))
          (update-in [:changes :fn] conj (append-domains output-row output-domains))
          (update-in [:changes :fn-version] into (map #(append-domains % output-domains) output-history)))
      original)))


(defn- install-html-error-inputs
  [{:keys [graph declarations paths birth last-birth] descendant-ids :descendants :as ctx} plan]
  (let [owner html-error-response
        declaration (declarations owner)
        roots (descendant-ids owner)
        stamps (published-owner-stamps ctx owner)
        arguments {:status :int :reason :text}
        fields (into {} (map (fn [name] [(ids/slot-id owner name) name])) (keys arguments))
        source-fields (into {} (map (fn [field] [(get-in graph [:slot-map field :source-slot-id]) field])) (keys fields))
        readers (set (keys source-fields))
        markers (into {} (map (fn [name] [name (Object.)])) (keys arguments))
        lineage #(lookups/inheritance-chain* % graph)
        owners (into #{} (mapcat lineage) roots)]
    (if (and (seq stamps) (some #{owner} roots) (= 2 (count readers)) (every? uuid? readers)
             (= "web.crud" (:namespace declaration) (paths (get-in graph [:fn-map owner :namespace-id])))
             (nil? (get-in graph [:fn-map owner :org-id]))
             (every? (fn [[field name]]
                       (and (= (arguments name) (get-in declaration [:args name :type]))
                            (= (ids/primitive-fn-id (arguments name)) (get-in graph [:slot-map field :type-fn-id]))))
                     fields))
      (let [supplied (list-input-reads graph owner markers readers)
            omitted (list-input-reads graph owner {} readers)
            nil-input (list-input-reads graph owner (zipmap (keys arguments) (repeat nil)) readers)
            originals (update-vals supplied :reader)]
        (if (and supplied omitted nil-input
                 (= originals (update-vals omitted :reader) (update-vals nil-input :reader))
                 (every? (fn [[slot {:keys [reader origin]}]]
                           (and (= :supplied (:kind origin)) (= slot (:input-key origin))
                                (identical? (markers (:name reader)) (:value origin))
                                (= :absent (get-in omitted [slot :origin :kind]))
                                (= :supplied (get-in nil-input [slot :origin :kind]))
                                (= slot (get-in nil-input [slot :origin :input-key]))
                                (nil? (get-in nil-input [slot :origin :value]))))
                         supplied)
                 (every? (fn [inheritor]
                           (and (birth inheritor)
                                (every? #(<= (last-birth % Long/MAX_VALUE) (birth inheritor)) (lineage inheritor))
                                (= originals (some-> (list-input-reads graph inheritor {} readers) (update-vals :reader)))))
                         roots))
          (let [projections (mapv (fn [[slot reader]] (html-response-reader ctx owners (birth owner) (source-fields slot) reader))
                                  (sort-by key originals))
                resolved (into #{} (filter (fn [fn-id]
                                             (every? (fn [{:keys [slot-id]}]
                                                       (or (fields slot-id) (nil? (get-in graph [:slot-map slot-id :source-slot-id]))))
                                                     (mapcat #(get-in graph [:fn-slots-by-fn %]) (lineage fn-id))))) roots)]
            (install-html-error-domains ctx (install-template-projections plan owners stamps projections resolved)
                                        plan fields readers))
          plan))
      plan)))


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


(defn- request-sites
  [graph owner pin]
  (let [bound (:ref-fn-id pin)
        api (surface/surface-names owner graph)
        entries (surface/surface-entries owner graph)
        observe (fn [args]
                  (let [trace (routes/origin-cell-index graph owner (surface/translate-arguments entries args))
                        sites (filter (fn [{:keys [reader origin]}]
                                        (or (request-reader-fields (:slot-id reader))
                                            (= :supplied (:kind origin))
                                            (and bound (= (:id pin) (:binding-id origin))))) (:reads trace))]
                    (when (and (:complete? trace) (= 3 (count sites))
                               (every? (fn [{:keys [reader origin]}]
                                         (and (seq (:uses reader)) (empty? (:callbacks reader)) (nil? (:item-id reader))
                                              (seq (routes/native-reader-slots graph reader))
                                              (cond
                                                bound (and (= :writer (:kind origin)) (= (:id pin) (:binding-id origin)))
                                                (seq args) (and (= :supplied (:kind origin))
                                                                (identical? (:request args) (:value origin)))
                                                :else (= :absent (:kind origin))))) sites))
                      (set (map :reader sites)))))
        empty-sites (observe {})]
    (when (and (= 3 (count empty-sites))
               (= request-reader-fields (set (map :slot-id empty-sites)))
               (if bound
                 (= {:names [] :accepted #{}} api)
                 (and (= {:names [:request] :accepted #{:request}} api)
                      (= empty-sites (observe {:request nil}) (observe {:request (Object.)})))))
      empty-sites)))


(defn- parser-step-stamp
  [{:keys [root projected]} step]
  (let [event (revisions/historical-event root (projected (:id step)))
        fields [:fn-id :ref-fn-id :scope-path :target-path :expression-kind]]
    (when (and event (= "ref" (:expression-kind step)) (uuid? (:ref-fn-id step))
               (= [] (:scope-path step)) (= (mapv step fields) (mapv event fields)))
      event)))


(defn- installed-pin
  [{:keys [root versions projected emitted]} {:keys [id fn-id slot-id type-override-fn-id ref-fn-id] :as pin}]
  (let [raw (revisions/single-root-event root (versions id))
        event (revisions/single-root-event root (projected id))
        stamp (juxt :id :created-at :branch-id :change-id :change-revision :author-id :author-label)
        fields (juxt :fn-id :scope-path :target-path :expression-kind :ref-fn-id :type-override-fn-id)]
    (when (and raw event (nil? (:org-id pin)) (= request-body-field slot-id)
               (= id (:binding-id raw) (ids/binding-id fn-id slot-id))
               (= (stamp raw) (stamp event)) (migration/same-edn? (mapv raw shape) (mapv pin shape))
               (= [fn-id [] [slot-id] (when ref-fn-id "ref") ref-fn-id type-override-fn-id]
                  (fields (emitted id)) (fields event))
               (false? (:value-present pin))
               (not-any? some? (map pin [:value :required :resolver-fn-id :terminal :list-append :list-closed]))
               (or (nil? type-override-fn-id)
                   (and (nil? ref-fn-id)
                        (= type-override-fn-id (ids/fn-id "web.ring-adapter" :ring-request-shape)))))
      raw)))


(defn- installed-owner?
  [{:keys [graph live fn-versions root frames sites] :as ctx} owner]
  (let [birth (revisions/single-root-event root (fn-versions owner))
        [pin & others] (when (not= owner json-parser) (get-in graph [:bindings-by-fn owner]))
        stamp (if pin (installed-pin ctx pin) birth)]
    (and birth stamp (empty? others) (or (= owner json-parser) (frames owner stamp))
         (empty? (get-in graph [:fn-slots-by-fn owner]))
         (or (= owner json-parser) (= [json-parser] (get-in graph [:fn-map owner :parent-ids])))
         (= sites (request-sites graph owner pin) (request-sites live owner pin)))))


(defn- installed-parser-plan
  [{:keys [graph sites emitted list-uses versions] :as ctx} plan owners]
  (let [trails (mapv (fn [{:keys [slot-id uses]}]
                       [slot-id (mapv emitted (first (scoped/replay-address list-uses [uses []])))]) sites)
        stamps (into {} (for [[_ steps] trails
                              :let [events (mapv (partial parser-step-stamp ctx) steps)]
                              :when (every? some? events)]
                          [(mapv :id steps) (last (sort-by :created-at events))]))
        pins (keep #(get-in graph [:binding-by-fn-slot [% request-body-field]]) owners)
        typed (filter :type-override-fn-id pins)
        [read-id text] (json-text-pin ctx json-parser (map #(hash-map :scope-path %) (keys stamps)))
        project (fn [key row] (cond-> row (= read-id (key row)) (assoc :type-override-fn-id text)))]
    (when (and (= 3 (count stamps)) (= 1 (count typed)) read-id
               (every? #(installed-owner? ctx %) owners)
               ((force (:fixed ctx)) json-parser (last (sort-by :created-at (vals stamps)))))
      (let [claims {:owners owners :trails trails :pins pins :reader-stamps stamps
                    :adaptations (mapv #(hash-map :pin (:id %) :type (:type-override-fn-id %)) pins)}
            result (install-json-request ctx plan claims (versions (:id (first typed))))]
        (when (installed-json-request? result)
          (-> result
              (update-in [:additions :input-binding] #(mapv (partial project :id) %))
              (update-in [:additions :input-binding-version] #(mapv (partial project :input-binding-id) %))))))))


(defn replay-installed-parser
  "In an unmerged installation the parser references and list operands
   can arrive in separate batches. Stamp each read when its full path exists."
  [source plan with-schema]
  (if-let [live (when (and (next (:branch source)) (not (installed-json-request? plan))
                           (some #(= json-parser (:id %)) (:fn source)))
                  (revisions/live-root source))]
    (let [root (:id (first (remove :base-branch-id (:branch source))))
          view (fn [s]
                 (lookups/build-lookups {:fns (:fn s) :slots (:slot s) :fn-slots (:fn-slot s)
                                         :bindings (:binding s) :list-items (:binding-list-item s)}))
          graph (view source)
          owners (into #{} (filter #(some #{json-parser} (lookups/inheritance-chain* % graph))) (keys (:fn-map graph)))
          emitted (into {} (map (juxt :id identity)) (get-in plan [:additions :input-binding]))
          lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
          ctx {:graph graph :live (view live) :root root :emitted emitted :installed? true
               :reference-users (group-by :ref-fn-id (:binding source))
               :list-targets (set (keep :ref-fn-id (:binding-list-item source)))
               :fn-versions (group-by :fn-id (:fn-version source))
               :versions (group-by :binding-id (:binding-version source))
               :projected (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
               :list-uses (scoped/historical-list-uses source emitted lists root)
               :frames (revisions/fixed-frames source root)
               :fixed (delay (revisions/fixed-reader-family source root))}]
      (or (with-schema #(when-let [sites (request-sites graph json-parser nil)]
                          (installed-parser-plan (assoc ctx :sites sites) plan owners))) plan))
    plan))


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


(defn- source-context
  [source emitted owners root {:keys [declarations prepared]} history]
  (let [installed-lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
        graph (assoc (lookups/build-lookups {:fns (:fn source) :slots (:slot source) :fn-slots (:fn-slot source)
                                             :bindings (:binding source) :list-items (:binding-list-item source)})
                     :namespace-paths (ns-path/path-map (:ns source)))
        descendant-ids (reduce (fn [found {:keys [id]}]
                                 (reduce #(update %1 %2 (fnil conj []) id)
                                         found (filter owners (lookups/inheritance-chain* id graph))))
                               {} (:fn source))
        fn-versions (group-by :fn-id (:fn-version source))]
    {:graph graph :root (:id root) :descendants descendant-ids :fn-versions fn-versions
     :declarations (into {} (map (juxt :fn-id identity)) declarations)
     :prepared prepared :paths (:namespace-paths graph) :last-birth @history
     :birth (update-vals fn-versions
                         #(when (every? (comp pos-int? :change-revision) %) (apply min (map :change-revision %))))
     :versions (group-by :binding-id (:binding-version source))
     :item-versions (:binding-list-item-version source)
     :reference-users (group-by :ref-fn-id (:binding source))
     :list-targets (into #{} (keep :ref-fn-id) (:binding-list-item source))
     :bindings-by-id (into {} (map (juxt :id identity)) (:binding source))
     :existing-input-ids (into #{} (map :id) (:input-binding source))
     :list-uses (scoped/list-uses source emitted installed-lists (:id root))
     :list-rows emitted}))


(defn replay-branch-reference
  "Retain the original branch ref input after the nested forwarding rows exist."
  [source plan {:keys [prepared] :as field-domains} with-schema history]
  (let [[root & siblings] (:branch source)]
    (if (and prepared history root (empty? siblings) (nil? (:base-branch-id root))
             (empty? (:branch-merge source)) (some (comp #{branch-reference} :id) (:fn source)))
      (let [module "app.branches"
            reader (ids/slot-id (ids/fn-id module :_branch-ref-input) :ref)
            emitted (into {} (map (juxt :id identity)) (get-in plan [:additions :input-binding]))
            ctx (source-context source emitted #{branch-reference} root field-domains history)]
        (with-schema
          #(install-template-input ctx plan
                                   {:template branch-reference :argument :ref :reader-count 5
                                    :annotation? #{{:type :nullable-text :required false}}
                                    :physical-type (ids/fn-id "core.refinements" :nullable-text)
                                    :source-field reader :readers #{reader}
                                    :projection-kind :branch-reference-reader :follow-projections? true})))
      plan)))


(defn replay-branch-row-input
  "Restore the branch serializer's row input and the original aliases of its descendants."
  [source plan {:keys [prepared] :as field-domains} with-schema history]
  (let [[root & siblings] (:branch source)
        module "app.branches"
        template (ids/fn-id module :as-json-branch)
        reader (ids/slot-id (ids/fn-id module :_branch-row-id) :branch-row)]
    (if (and prepared history root (empty? siblings) (nil? (:base-branch-id root))
             (empty? (:branch-merge source)) (some (comp #{template} :id) (:fn source)))
      (let [emitted (into {} (map (juxt :id identity)) (get-in plan [:additions :input-binding]))
            ctx (source-context source emitted #{template} root field-domains history)]
        (with-schema
          #(let [observed (:readers (routes/supplied-reader-ownership (:graph ctx) template :branch-row))]
             (install-template-input ctx plan
                                     {:template template :argument :branch-row :reader-count 16
                                      :annotation? (fn [arg] (= :nullable-keyword-map (:type arg)))
                                      :physical-type (ids/fn-id "core.refinements" :nullable-keyword-map)
                                      :source-field reader :readers (into #{} (map :slot-id) observed)
                                      :projection-kind :branch-row-reader :renamed-pins? true}))))
      plan)))


(def ^:private action-response (ids/fn-id "web.crud" :html-action-response))


(defn- action-result-reader
  [name]
  (ids/slot-id (ids/fn-id "web.crud" name) :result))


(defn- action-response-member
  [{:keys [graph root birth member-versions] :as ctx} emitted [builder port target] position]
  (let [declaring (ids/fn-id "core.system" builder)
        field (ids/slot-id declaring port)
        source (get-in graph [:binding-by-fn-slot [action-response field]])
        [member & others] (filter #(= field (:slot-id %)) (get-in graph [:fn-slots-by-fn declaring]))
        [version & later] (member-versions (:id member))
        row (emitted (:id source))
        columns [:fn-id :slot-id :position :input-default]]
    (when (and member (empty? others) version (empty? later)
               (= root (:branch-id version)) (nil? (:deleted-at version)) (uuid? (:change-id version))
               (pos-int? (:change-revision version)) (birth action-response)
               (<= (:change-revision version) (birth action-response))
               (= (mapv member columns) (mapv version columns))
               (stable-template-pin? ctx nil source)
               (= (ids/fn-id "web.crud" target) (:ref-fn-id source))
               (= [action-response [] [field] "ref" (:ref-fn-id source)]
                  (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id])))
      (assoc (migration/input-membership-record {:id action-response} member) :position position))))


(defn- installed-response-pins
  "The original root writers keep their UUIDs. Once the corresponding
   memberships exist, only matching versioned references are resolved."
  [plan members]
  (let [origins (get-in plan [:mapping :binding-origins])
        fields (into {} (map (fn [{:keys [slot-id]}] [(ids/binding-id action-response slot-id) slot-id])) members)
        rows (get-in plan [:additions :input-binding])
        versions (group-by :input-binding-id (filter #(fields (:input-binding-id %)) (get-in plan [:additions :input-binding-version])))
        local-shape (juxt :fn-id :scope-path :target-path :expression-kind :ref-fn-id :value-present)
        local-installed (into #{} (keep (fn [{:keys [id ref-fn-id] :as row}]
                                          (when-let [field (fields id)]
                                            (let [[version & later] (versions id)]
                                              (when (and (uuid? ref-fn-id) version (empty? later) (nil? (:deleted-at version))
                                                         (= id (get origins [[action-response []] [field]]))
                                                         (= [action-response [] [field] "ref" ref-fn-id false]
                                                            (local-shape row) (local-shape version)))
                                                id))))) rows)]
    (update plan :exceptions
            #(filterv (fn [{:keys [id code]}] (not (and (= :cross-reference-input code) (local-installed id)))) %))))


(defn replay-action-response
  "Retain the original action result readers and bound response fields."
  [source plan {:keys [prepared] :as field-domains} with-schema history]
  (let [[root & siblings] (:branch source)]
    (if (and prepared history root (empty? siblings) (nil? (:base-branch-id root))
             (empty? (:branch-merge source)) (some (comp #{action-response} :id) (:fn source)))
      (let [emitted (into {} (map (juxt :id identity)) (get-in plan [:additions :input-binding]))
            ctx (assoc (source-context source emitted #{action-response} root field-domains history)
                       :member-versions (group-by :fn-slot-id (:fn-slot-version source)))
            input-id (:id (migration/input-type-record {:id action-response}))
            prior (filter #(= input-id (:fn-id %)) (get-in plan [:additions :fn-slot]))
            position (inc (reduce max -1 (keep :position prior)))
            members (mapv #(action-response-member ctx emitted %1 %2)
                          [[:_ring-response--w-headers :headers :_action-headers]
                           [:_ring-response--w-status :status :_action-status]]
                          (range position (+ position 2)))
            stamps (published-owner-stamps ctx action-response)
            headers (:slot-id (first members))
            slot (get-in ctx [:graph :slot-map headers])
            token (when slot (history/token (with-meta slot {::history/logical-type [:union :null [:map :any :any]]})))
            revision (history/resolve-token token)]
        (if (and stamps revision (= (:type-fn-id slot) (:before-id revision)) (every? some? members)
                 (not-any? (set (map :slot-id members)) (map :slot-id prior)))
          (let [projected (with-schema
                            #(install-template-input ctx plan
                                                     {:template action-response :argument :result :reader-count 3
                                                      :annotation? (fn [arg]
                                                                     (= [[:union :null [:map :any :any]] false]
                                                                        ((juxt :type :required) arg)))
                                                      :physical-type (ids/fn-id "web.crud" :_partial-response-shape)
                                                      :source-field (action-result-reader :_action-status)
                                                      :readers (set (map action-result-reader
                                                                         [:_action-status :_action-body :_action-headers-raw]))
                                                      :projection-kind :action-result-reader :literal-pins? true}))]
            (if (identical? plan projected)
              plan
              (-> projected
                  (update-in [:additions :fn-slot] into members)
                  (update-in [:additions :fn-slot-version] into
                             (for [member members stamp stamps] (projection-version member :fn-slot-id stamp)))
                  (offline-types/attach-aliases {headers {:type token :physical (:type-fn-id slot) :declared-input? true}}
                                                {:fields-only? true :field-member? #(= input-id (:fn-id %))})
                  (installed-response-pins members))))
          plan))
      plan)))


(def ^:private form-parser-readers
  [[:parse-ns-from-form 6] [:parse-fn-from-form 35] [:parse-slot-from-form 8]
   [:parse-fn-slot-from-form 6] [:parse-binding-from-form 22] [:parse-binding-list-item-from-form 11]
   [:parse-service-from-form 12] [:parse-service-create-from-form 14]])


(def form-parser-fields
  (into #{} (map (fn [[name]] (ids/slot-id (ids/fn-id "web.crud" name) :form-data))) form-parser-readers))


(defn- form-physical-readers
  [graph owner]
  (let [marker (Object.)
        input (surface/translate-arguments (surface/surface-entries owner graph) {:form-data marker})
        trace (routes/forwarding-origin-index graph owner input)]
    (when (:complete? trace)
      (into #{} (keep (fn [{:keys [reader origin]}]
                        (when (and (= :supplied (:kind origin)) (identical? marker (:value origin)))
                          (:slot-id reader))))
            (:reads trace)))))


(defn replay-form-inputs
  "Place an original form input at its proven parsing readers."
  [source plan {:keys [prepared] :as field-domains} aliases with-schema history]
  (let [[root & siblings] (:branch source)
        module "web.crud"
        id (partial ids/fn-id module)
        counts (mapv (fn [[owner readers]] [(id owner) readers]) form-parser-readers)
        owners (into #{} (map first) counts)]
    (if (and prepared history root (empty? siblings) (nil? (:base-branch-id root))
             (empty? (:branch-merge source)) (some (comp owners :id) (:fn source)))
      (let [emitted (into {} (map (juxt :id identity)) (get-in plan [:additions :input-binding]))
            {:keys [graph] descendant-ids :descendants :as ctx} (source-context source emitted owners root field-domains history)
            service (id :parse-service-from-form)
            copies (frequencies (map (juxt :fn-id :slot-id) (get-in plan [:additions :fn-slot])))
            [result members]
            (with-schema
              #(reduce (fn [[current members :as state] [owner reader-count]]
                         (let [field (ids/slot-id owner :form-data)
                               slot (get-in graph [:slot-map field])
                               policy (history/revision slot)
                               targets (mapv (fn [descendant]
                                               [(:id (migration/input-type-record {:id descendant})) field])
                                             (descendant-ids owner))]
                           (if (and (= :_form-data-shape (:before policy)) (= field (:id slot)) (aliases field)
                                    (every? (fn [target] (= 1 (copies target))) targets))
                             (let [projected (install-template-input ctx current
                                                                     {:template owner :argument :form-data :reader-count reader-count
                                                                      :annotation? (fn [arg] (= :_form-data-shape (:type arg)))
                                                                      :physical-type (id :_form-data-shape) :source-field (:source policy)
                                                                      :readers (form-physical-readers graph owner) :form-pins? true
                                                                      :projection-kind :form-data-reader :follow-projections? true
                                                                      :relay (when (= owner (id :parse-service-create-from-form))
                                                                               {:owner service :field (ids/slot-id service :form-data)})})]
                               (if (identical? current projected)
                                 state
                                 [projected (into members targets)]))
                             state)))
                       [plan #{}] counts))]
        (if (seq members)
          (offline-types/attach-aliases result aliases {:fields-only? true
                                                        :field-member? (comp members (juxt :fn-id :slot-id))})
          result))
      plan)))


(defn replay
  "Place an unchanged type-only binding at each original physical reader."
  [source plan {:keys [prepared] :as field-domains} with-schema history]
  (let [[root & siblings] (:branch source)
        cross (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        candidates (filter #(and (cross (:id %)) (:type-override-fn-id %) (false? (:value-present %))
                                 (nil? (:ref-fn-id %))) (:binding source))]
    (if (and prepared history (or (seq candidates) (some (comp #{json-parser configuration-result legacy-lookups/response-signature html-error-response} :id) (:fn source)))
             root (empty? siblings) (nil? (:base-branch-id root)) (empty? (:branch-merge source)))
      (let [rows (get-in plan [:additions :input-binding])
            emitted (into {} (map (juxt :id identity)) rows)
            owners (into #{json-parser configuration-result legacy-lookups/response-signature html-error-response} (map :fn-id) candidates)
            ctx (source-context source emitted owners root field-domains history)
            paths (with-schema
                    #(reduce (fn [paths {:keys [id fn-id slot-id type-override-fn-id description] :as row}]
                               (let [emission (emitted id)]
                                 (if-let [proof (when (= [fn-id [] [slot-id] nil type-override-fn-id description]
                                                         (mapv emission [:fn-id :scope-path :target-path :expression-kind :type-override-fn-id :description]))
                                                  (claim ctx row))]
                                   (if-let [scopes (transfers ctx (vec (installed rows paths :id)) proof emission)]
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
        (with-schema
          (fn []
            (let [local-installed (reduce (fn [result {:keys [id] :as row}]
                                            (if-let [scopes (paths id)]
                                              (install-root-record ctx result row scopes (emitted id))
                                              result))
                                          annotated (sort-by :id candidates))
                  json-plan (if-let [stamps (when-not (installed-json-request? local-installed)
                                              (published-owner-stamps ctx json-parser))]
                              (if-let [claims (json-request-claims ctx)]
                                (install-json-request ctx local-installed claims stamps)
                                local-installed)
                              local-installed)]
              (->> json-plan
                   (install-configuration-outcome ctx)
                   (install-response-signature ctx)
                   (response-defaults ctx)
                   (install-html-error-inputs ctx))))))
      plan)))
