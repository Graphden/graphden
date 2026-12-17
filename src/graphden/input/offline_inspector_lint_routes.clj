(ns graphden.input.offline-inspector-lint-routes
  "Restore archived Inspector lint reads, rendering and versioned writes together."
  (:require
    [graphden.input.binding-domains :as domains]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-header-paths :as headers]
    [graphden.input.offline-inspector-lint-store :as store]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.input.type-values :as type-values]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]
    [graphden.util.ns-path :as ns-path]))


(def ^:private editor (partial ids/fn-id "app.editor"))
(def ^:private suppress (editor :_plint-suppress-applied))
(def ^:private restore (editor :_plint-restore-applied))
(def ^:private reader (editor :_plint-suppressed))
(def ^:private writer (editor :_plint-change-suppressions))
(def ^:private input-id (partial migration/derived-id :input-type))
(def ^:private sequence-id (ids/primitive-fn-id :sequence))
(def ^:private list-id (editor :_lint-suppression-fn-ids))
(def ^:private ensure-id type-values/validator-id)
(def ^:private check-id (migration/derived-id :archived-lint-suppression-check ensure-id))
(def ^:private vec-id (ids/fn-id "core.collections" :vec))
(def ^:private stamp-keys [:branch-id :change-id :change-revision :created-at :author-id :author-label])
(def ^:private ports [:action :rule :fn-ids])
(def ^:private writer-fields (mapv #(ids/slot-id writer %) ports))


(def ^:private handler-ids
  (mapv editor [:api-lint-handler
                :_partial-inspector-lint-suppress-handler
                :_partial-inspector-lint-restore-handler]))


(defn- require-proof!
  [proof]
  (when-not proof (throw (ex-info "Unverified archived Inspector lint" {:type :input/lint-receipt}))))


(defn- only
  [rows]
  (require-proof! (= 1 (count rows)))
  (first rows))


(defn- indexed
  [rows key id]
  (only (filter #(= id (key %)) rows)))


(defn- stamp
  [source owner]
  (let [row (indexed (:fn-version source) :fn-id owner)]
    (require-proof! (and (= (get-in source [:branch 0 :id]) (:branch-id row)) (nil? (:deleted-at row))
                         (uuid? (:change-id row)) (some? (:created-at row))))
    row))


(defn- writer-evidence
  [source owner]
  (let [suppress? (= suppress owner)
        old-parent (if suppress? (ids/fn-id "core.logic" :if) #uuid "c8302464-78eb-5e5b-b22e-dec4c87c66ca")
        old-ports (if suppress? [:test :then :else] [:entity-type :id :data])
        old-fields (mapv #(ids/slot-id old-parent %) old-ports)
        row (indexed (:fn source) :id owner)
        born (stamp source owner)
        writers (filterv #(= owner (:fn-id %)) (:binding source))
        ordered (mapv (partial indexed writers :slot-id) old-fields)
        births (group-by :binding-id (filter #(= owner (:fn-id %)) (:binding-version source)))
        proof {:branch (:branch-id born) :functions {owner [born]} :writers births}
        expected (if suppress?
                   (mapv (fn [id] [false nil id]) (map editor [:_plint-supp-fn-nil? :_plint-supp-create-binding :_plint-supp-update]))
                   [[true "binding" nil] [false nil (editor :_plint-supp-binding-id)]
                    [false nil #uuid "d209203c-ab93-5914-84e4-71c05551ba14"]])]
    (require-proof! (and (= "app.editor" (get (ns-path/path-map (:ns source)) (:namespace-id row)))
                         (= [old-parent] (:parent-ids row)) (nil? (:org-id row)) (not (:branch-local? row))
                         (= (if suppress? "_plint-suppress-applied" "_plint-restore-applied") (:name row) (:name born))
                         (nil? (:input-type-fn-id row)) (nil? (:input-type-fn-id born))
                         (= 3 (count writers))
                         (= expected (mapv (juxt :value-present :value :ref-fn-id) ordered))
                         (every? #(ordinary/archived-writer-stamp proof %) ordered)
                         (not-any? #(some #{owner} (:parent-ids %)) (:fn source))))
    {:owner row :born born :writers ordered :action (if suppress? :suppress :restore)}))


(defn verified-writer-parents
  "Verify the two changed immutable parent relations against their source and exact target rows."
  [source plan]
  (when-let [receipt (get-in plan [:mapping :inspector-lint-writers])]
    (let [evidence (mapv #(writer-evidence source %) [suppress restore])]
      (require-proof! (= receipt (mapv (comp :id :born) evidence)))
      (doseq [{row :owner born :born} evidence]
        (let [id (:id row)]
          (require-proof! (and (= (assoc row :parent-ids [writer] :input-type-fn-id (input-id id))
                                  (indexed (get-in plan [:changes :fn]) :id id))
                               (= (assoc born :input-type-fn-id (input-id id))
                                  (indexed (get-in plan [:changes :fn-version]) :fn-id id))))))
      #{suppress restore})))


(defn- version
  [revision-stamp fk row]
  (merge (select-keys revision-stamp stamp-keys)
         (dissoc row :namespace-id :parent-ids :org-id)
         {fk (:id row) :id (migration/derived-id :archived-lint-version fk (:id row) (:id revision-stamp))}))


(defn- check-declarations
  [index born]
  (let [check {:id check-id :parent-ids [ensure-id] :input-type-fn-id (input-id check-id)}
        functions [check (migration/input-type-record check)]
        fields (get-in index [:members (get-in index [:fns ensure-id :input-type-fn-id])])
        members (mapv #(assoc % :id (ids/fn-slot-id (input-id check-id) (:slot-id %)) :fn-id (input-id check-id)) fields)]
    (require-proof! (and (= #{(ids/slot-id ensure-id :value) type-values/validator-field} (set (map :slot-id fields)))
                         (not-any? #(contains? (:fns index) (:id %)) functions)))
    {:fn functions :fn-version (mapv (partial version born :fn-id) functions)
     :fn-slot members :fn-slot-version (mapv (partial version born :fn-slot-id) members)}))


(defn- declarations
  [index {:keys [signature impl]} {:keys [owner born]}]
  (let [args {:action :keyword :rule [:union :null :text] :fn-ids [:list :text]}
        result [:list {:rule [:union :null :text] :fn-ids [:list :text]}]
        types [(ids/primitive-fn-id :keyword) (ids/fn-id "core.refinements" :nullable-text) list-id]
        slots (mapv (fn [field type name] {:id field :name (clojure.core/name name) :type-fn-id type :required true})
                    writer-fields types ports)
        expected (into {} (map (fn [port slot] [port {:field-id (:id slot) :type-id (:type-fn-id slot) :required true}])
                               ports slots))
        native {:id writer :name "_plint-change-suppressions" :namespace-id (:namespace-id owner)
                :parent-ids [] :input-type-fn-id (input-id writer) :return-type-fn-id sequence-id}
        list-type {:id list-id :name "_lint-suppression-fn-ids" :namespace-id (:namespace-id owner)
                   :parent-ids [] :element-fn-id (ids/primitive-fn-id :text)}
        members (mapv (fn [position field]
                        {:id (ids/fn-slot-id (input-id writer) field) :fn-id (input-id writer)
                         :position position :slot-id field}) (range) writer-fields)
        functions [native (migration/input-type-record native) list-type]]
    (require-proof! (and (fn? impl) (:taint-propagate? signature)
                         (= [writer :_plint-change-suppressions "app.editor" args result #{:db}]
                            (mapv signature [:fn-id :name :namespace :args :return :effects]))
                         (= {:arguments expected :return-type-id sequence-id :nested-fields {}} (:physical-abi signature))
                         (not-any? #(contains? (:fns index) (:id %)) functions)
                         (not-any? #(contains? (:fields index) (:id %)) slots)))
    {:fn functions :fn-version (mapv (partial version born :fn-id) functions)
     :slot slots :fn-slot members :fn-slot-version (mapv (partial version born :fn-slot-id) members)}))


(defn- addr
  [{:keys [fn-id scope-path target-path]}]
  [[fn-id scope-path] target-path])


(defn- data-plan
  [plan edits generated]
  (let [rows (get-in plan [:additions :input-binding])
        originals (filterv #(contains? edits (:id %)) rows)
        edit (fn [row id] (if-let [changed (edits id)] (merge row changed) row))
        generated-rows (mapv first generated)]
    (require-proof! (and (= (set (keys edits)) (set (map :id originals)))
                         (every? (fn [row]
                                   (let [events (filter #(= (:id row) (:input-binding-id %)) (get-in plan [:additions :input-binding-version]))
                                         current (into {} (remove (comp nil? val)) (dissoc row :id :org-id))]
                                     (and (seq events)
                                          (every? (fn [event]
                                                    (and (nil? (:deleted-at event))
                                                         (= current (into {} (remove (comp nil? val))
                                                                          (apply dissoc event :id :input-binding-id :deleted-at stamp-keys)))))
                                                  events)))) originals)
                         (every? #(not-any? (comp #{(:id %)} :id) rows) generated-rows)))
    (let [changed (into (mapv #(edit % (:id %)) originals) generated-rows)]
      (require-proof! (= (count changed) (count (set (map addr changed)))))
      (-> plan
          (update-in [:additions :input-binding] #(into (mapv (fn [row] (edit row (:id row))) %) generated-rows))
          (update-in [:additions :input-binding-version]
                     #(into (mapv (fn [row] (edit row (:input-binding-id row))) %)
                            (map (fn [[row birth]] (ordinary/projection-version birth row))) generated))
          (update-in [:mapping :binding-origins]
                     (fn [origins]
                       (let [vacated (apply dissoc origins (map addr originals))]
                         (require-proof! (not-any? #(contains? vacated (addr %)) changed))
                         (into vacated (map (juxt addr :id)) changed))))))))


(defn- write-plan
  [plan index {:keys [owner born writers action]}]
  (let [id (:id owner)
        input (input-id id)
        new-writers (zipmap (map :id writers)
                            (map (fn [field body] (assoc body :target-path [field]))
                                 writer-fields
                                 [{:expression-kind "value" :value-present true :value action :ref-fn-id nil}
                                  {:expression-kind "ref" :value-present false :value nil :ref-fn-id (editor :_plint-q-rule)}
                                  {:expression-kind "ref" :value-present false :value nil :ref-fn-id (editor :_plint-q-ids)}]))
        members (get-in index [:members input])
        moved (into {} (map-indexed
                         (fn [position raw]
                           (let [member (indexed members :slot-id (:slot-id raw))]
                             [(:id member) {:slot-id (writer-fields position) :position position}]))
                         writers))
        edges (set (keys new-writers))]
    (require-proof! (and (= (assoc owner :input-type-fn-id input) (get-in index [:fns id]))
                         (= 3 (count members) (count moved) (count (get-in index [:bindings id])))
                         (nil? (get-in index [:fns input :constraint]))
                         (not-any? #(or (some edges (:scope-path %)) (some edges (:projection-scope-path %)))
                                   (vals (:by-id index)))
                         (every? (fn [raw]
                                   (let [{:keys [scope-path target-path] :as row} (get-in index [:by-id (:id raw)])]
                                     (and (= [[] [(:slot-id raw)]] [scope-path target-path])
                                          (migration/same-edn? (into {} (remove (comp nil? val)) raw) (into {} (remove (comp nil? val)) (migration/legacy-binding row)))))) writers)
                         (every? (fn [member]
                                   (let [event (indexed (get-in plan [:additions :fn-slot-version]) :fn-slot-id (:id member))
                                         columns [:fn-id :slot-id :position :input-default]]
                                     (and (nil? (:deleted-at event)) (= (:branch-id born) (:branch-id event))
                                          (<= (:change-revision event) (:change-revision born))
                                          (= (mapv member columns) (mapv event columns))))) members)))
    (let [move-members (fn [rows key] (mapv #(merge % (moved (key %))) rows))]
      (-> (data-plan plan new-writers [])
          (update-in [:changes :fn] #(mapv (fn [row] (cond-> row (= id (:id row)) (assoc :parent-ids [writer]))) %))
          (update-in [:additions :fn-slot] move-members :id)
          (update-in [:additions :fn-slot-version] move-members :fn-slot-id)))))


(defn- original-binding
  [source index id]
  (let [raw (indexed (:binding source) :id id)
        row (get-in index [:by-id id])
        born (stamp source (:fn-id raw))
        event (indexed (:binding-version source) :binding-id id)
        proof {:branch (:branch-id born) :functions {(:fn-id raw) [born]} :writers {id [event]}}]
    (require-proof! (and row (= (:fn-id raw) (:fn-id row)) (= [] (:scope-path row))
                         (= (select-keys raw [:value :value-present :ref-fn-id :type-override-fn-id])
                            (select-keys row [:value :value-present :ref-fn-id :type-override-fn-id]))
                         (ordinary/archived-writer-stamp proof raw)))
    [row event]))


(defn- literal-check
  [owner outer domain]
  {:id (migration/derived-id :archived-lint-type-value outer) :fn-id owner :scope-path [outer]
   :target-path [type-values/validator-field] :expression-kind "value" :value-present true :value domain})


(defn- wrap-original
  [source index id owner field domain]
  (let [[row event] (original-binding source index id)
        outer (migration/derived-id :archived-lint-type-check id)
        check {:id outer :fn-id owner :scope-path [] :target-path [field]
               :expression-kind "ref" :value-present false :ref-fn-id ensure-id}
        rebase (fn [path] (when path (into [] (mapcat #(if (= % id) [outer id] [%])) path)))
        paths (fn [binding]
                (into {} (keep (fn [k] (when (some #{id} (k binding)) [k (rebase (k binding))])))
                      [:scope-path :projection-scope-path]))
        descendant-ids (into {} (keep (fn [binding]
                                        (when-let [changed (not-empty (paths binding))]
                                          [(:id binding) changed]))) (vals (:by-id index)))]
    (require-proof! (and (= [owner [field] "ref"] ((juxt :fn-id :target-path :expression-kind) row))
                         (nil? (:type-override-fn-id row))))
    {:edits (assoc descendant-ids id {:scope-path [outer] :target-path [(ids/slot-id ensure-id :value)]})
     :generated [[check event] [(literal-check owner outer domain) event]]}))


(defn- guard-suppressions
  [source index]
  (let [id #uuid "513e062c-9771-5985-a969-7d2fc0323bb2"
        field #uuid "3a04881f-6961-5ad6-9a1c-921caf51b3d2"
        source-field #uuid "aa2316a9-aaac-506c-8af1-94f6a72c5e19"
        owner #uuid "5569e08c-5156-5572-85ac-7a56befd57b2"
        row (get-in index [:by-id id])
        event (stamp source owner)
        value-row {:id (migration/derived-id :archived-lint-projection-value id) :fn-id owner :scope-path [id]
                   :target-path [(ids/slot-id ensure-id :value)] :expression-kind "projection"
                   :value-present false :projection-scope-path [] :projection-path [source-field]}]
    (require-proof! (= [owner [] [field] "projection" sequence-id [] [source-field]]
                       (mapv row [:fn-id :scope-path :target-path :expression-kind
                                  :type-override-fn-id :projection-scope-path :projection-path])))
    ;; The existing type receipt remains bound to the same identity and FK.
    {:edits {id {:expression-kind "ref" :ref-fn-id check-id :projection-scope-path nil :projection-path nil}}
     :generated [[value-row event] [(literal-check owner id [:list :jsonb]) event]]}))


(defn- conditional-header
  [source index trusted]
  (let [owner (editor :_api-lint-if-none-match)
        header-get #uuid "4dd3d3ff-6f11-5c3a-8184-55fc4bcbe845"
        name-port (ids/slot-id header-get :header-name)
        headers-port #uuid "d67221ff-03a4-530c-a0c7-1aff9b57451a"
        [row birth] (original-binding source index (ids/binding-id owner name-port))
        [headers-row] (original-binding source index (ids/binding-id owner headers-port))
        expected {#uuid "646fc965-03d0-5146-8817-3b46715c9961" name-port
                  #uuid "a5dff121-3e09-5f47-8c47-79d35a459214" name-port
                  #uuid "8a545871-03ce-52da-8cbd-4becd16880f6" headers-port}
        analysis (:analysis (compile/analyze-stored (view/collect-frozen owner index) owner trusted))
        reads (into #{}
                    (keep (fn [{:keys [kind whole-bindable? address]}]
                            (let [[[root scope] [field :as path]] address]
                              (when (and (= kind :input-field) whole-bindable? (= owner root)
                                         (seq scope) (= 1 (count path)) (expected field))
                                address))))
                    (vals (get-in analysis [:public-input :routes])))]
    (require-proof! (and (= [header-get] (get-in index [:fns owner :parent-ids]))
                         (= ["value" true "if-none-match"] ((juxt :expression-kind :value-present :value) row))
                         (= [[headers-port] (ids/fn-id "web.ring-adapter" :ring-headers)]
                            ((juxt :target-path :ref-fn-id) headers-row))
                         (or (and (empty? reads) (headers/inherited-readers? analysis owner expected))
                             (and (= 3 (count reads)) (= (set (keys expected)) (set (map (comp first second) reads)))))))
    {:generated
     (into []
           (mapcat (fn [[[owner scope] [field :as path]]]
                     (let [id (migration/derived-id :archived-lint-header-projection owner scope field)
                           projection {:id id :fn-id owner :scope-path scope :target-path path
                                       :expression-kind "projection" :projection-scope-path []
                                       :projection-path [(expected field)] :value-present false}]
                       (if (= headers-port (expected field))
                         (let [child (conj scope id)
                               type-row (literal-check owner id [:union :null [:map [:union :keyword :text] :text]])]
                           [[{:id id :fn-id owner :scope-path scope :target-path path
                              :expression-kind "ref" :ref-fn-id ensure-id :value-present false} birth]
                            [(assoc type-row :scope-path child) birth]
                            [(assoc projection :id (migration/derived-id :archived-lint-header-source id)
                                    :scope-path child :target-path [(ids/slot-id ensure-id :value)]) birth]])
                         [[projection birth]]))))
           (sort reads))}))


(defn- header-literals
  [source index]
  (let [owner (editor :_api-lint-headers)
        assoc-id (ids/fn-id "core.collections" :assoc)
        field (ids/slot-id assoc-id :map)
        id (ids/binding-id owner field)
        raw (indexed (:binding source) :id id)
        row (get-in index [:by-id id])
        birth (stamp source owner)
        events (filter #(= id (:binding-id %)) (:binding-version source))
        field-keys ["Content-Type" "Cache-Control"]
        values ["application/json" "no-cache"]
        zipmap-id (ids/fn-id "core.collections" :zipmap)
        same-map? (fn [value]
                    (and (map? value) (= 2 (count value))
                         (= (zipmap field-keys values) (update-keys value name))))
        write-port (fn [port value]
                     [{:id (migration/derived-id :archived-lint-header-literal id port)
                       :fn-id owner :scope-path [id] :target-path [(ids/slot-id zipmap-id port)]
                       :expression-kind "value" :value-present true :value value} birth])]
    (require-proof! (and (= [assoc-id] (get-in index [:fns owner :parent-ids]))
                         (= [owner [] [field] "value" true nil]
                            (mapv row [:fn-id :scope-path :target-path :expression-kind :value-present :type-override-fn-id]))
                         (= (:value raw) (:value row)) (same-map? (:value row)) (seq events)
                         (every? #(and (= owner (:fn-id %)) (= field (:slot-id %)) (:value-present %)
                                       (nil? (:deleted-at %)) (= (:branch-id birth) (:branch-id %))
                                       (same-map? (:value %))) events)))
    ;; JSONB decoded the original map's string keys as keywords. Lists retain their strings.
    {:edits {id {:expression-kind "ref" :value-present false :value nil :ref-fn-id zipmap-id}}
     :generated [(write-port :keys field-keys) (write-port :vals values)]}))


(defn- render-plan
  [source plan trusted replace-writers?]
  (let [index (ordinary/index-target source plan)
        vec-field (ids/slot-id vec-id :coll)
        wraps (concat
                (map (fn [[owner id field]] (wrap-original source index id (editor owner) field [:map :text :text]))
                     [[:_api-lint-ok #uuid "3223bb99-4fc2-5fd6-99da-25519e65c966" #uuid "f82b6a8a-6202-3453-95df-1371952766ab"]
                      [:_api-lint-not-modified #uuid "ffbac173-634e-5afe-9375-a106cce48b13" #uuid "41fe4522-e677-31f1-b277-5afd444111d8"]])
                (map (fn [owner] (wrap-original source index (ids/binding-id owner vec-field) owner vec-field [:list :any]))
                     (map editor [:_insp-lint-rows :_insp-lint-hidden-rows]))
                [(guard-suppressions source index) (conditional-header source index trusted) (header-literals source index)])
        setters (into {}
                      (map (fn [[id old]]
                             (let [[row] (original-binding source index id)]
                               (require-proof! (= old (:ref-fn-id row)))
                               [id {:ref-fn-id reader}])))
                      [[#uuid "8d47c04e-4d48-5a08-8ae1-bf059d50c4e4" (editor :_plint-supp-appended)]
                       [#uuid "bba4750e-747f-5b25-ba83-168f49da14ca" (editor :_plint-supp-removed)]])]
    (data-plan plan (into (if replace-writers? setters {}) (mapcat :edits) wraps)
               (into [] (mapcat :generated) wraps))))


(defn- checked-handlers?
  [snapshot trusted]
  (let [index (ordinary/index-target snapshot {})]
    (every? (fn [owner]
              (let [{:keys [analysis]} (compile/compile-stored (view/collect-frozen owner index) owner trusted)]
                (= :checked (:status analysis))))
            handler-ids)))


(defn verified-request-handler
  "Verify the archive's single conditionally evaluated request handler."
  [source plan]
  (when-let [receipt (get-in plan [:mapping :inspector-lint-request])]
    (let [handler (first handler-ids)
          old (indexed (:fn source) :id handler)
          event (stamp source handler)
          expected {:input-type-fn-id (input-id handler) :lambda-params ["request"]}]
      (require-proof! (and (= [] (:lambda-params old) (:lambda-params event))
                           (= receipt (:id event))
                           (= (merge old expected) (indexed (get-in plan [:changes :fn]) :id handler))
                           (= (merge event expected) (indexed (get-in plan [:changes :fn-version]) :fn-id handler))))
      handler)))


(defn- declare-request
  [source plan trusted]
  (let [handler (first handler-ids)
        input (input-id handler)
        birth (stamp source handler)
        at (revisions/structured-target-at source plan)
        index (ordinary/index-target (at (:change-revision birth)) {})
        port (ids/slot-id (ids/fn-id "web.ring-adapter" :ring-request) :request)
        shape (ids/fn-id "web.ring-adapter" :ring-request-shape)
        members (get-in index [:members input])
        analysis (:analysis (compile/analyze-stored (view/collect-frozen handler index) handler trusted))
        address (only (into #{}
                            (keep (fn [[path {:keys [address kind whole-bindable?]}]]
                                    (when (= [:request :input-field true] [(peek path) kind whole-bindable?]) address)))
                            (get-in analysis [:public-input :routes])))
        [[owner scope] target] address
        member {:id (ids/fn-slot-id input port) :fn-id input :slot-id port
                :position (inc (reduce max -1 (keep :position members)))}
        projection {:id (migration/derived-id :archived-lint-request handler scope target)
                    :fn-id handler :scope-path scope :target-path target :expression-kind "projection"
                    :projection-scope-path [] :projection-path [port] :value-present false}
        changed (fn [key rows] (mapv #(cond-> % (= handler (key %)) (assoc :lambda-params ["request"])) rows))]
    (require-proof! (and (= [] (get-in index [:fns handler :lambda-params]) (:lambda-params birth))
                         (= owner handler) (seq scope) (= target [port])
                         (= shape (get-in index [:fields port :type-fn-id]))
                         (not-any? #(= "request" (get-in index [:fields (:slot-id %) :name])) members)))
    (-> (data-plan plan {} [[projection birth]])
        (update-in [:additions :fn-slot] conj member)
        (update-in [:additions :fn-slot-version] conj (version birth :fn-slot-id member))
        (update-in [:changes :fn] (partial changed :id))
        (update-in [:changes :fn-version] (partial changed :fn-id))
        (assoc-in [:mapping :inspector-lint-request] (:id birth)))))


(def ^:private renderer (editor :_insp-lint-render-with-suppressions))
(def ^:private suppressed (ids/slot-id (editor :_lint-suppression-keys) :suppressed))


(defn- restore-renderer-domains
  "The suppression parameter is a list of records. Its primitive sequence
   FK loses the element domain on both scoped uses of the same annotation."
  [plan index trusted]
  (let [row (only (get-in index [:bindings renderer]))
        owner (:ref-fn-id row)
        input (input-id owner)
        rows (get-in index [:bindings owner])
        domain (get-in trusted [writer :signature :return])
        policies (into {} (map (fn [r]
                                 [(:id r) {:row r :type domain :address (addr r)
                                           :target-path (:target-path r) :type-override-fn-id sequence-id}])) rows)
        proof [receipt/binding-tag [] (domains/authored owner rows policies identity)]
        attach (fn [key entries]
                 (require-proof! (nil? (:constraint (indexed entries key input))))
                 (mapv #(cond-> % (= input (key %)) (assoc :constraint proof)) entries))]
    (require-proof! (and (= ["suppressed"] (get-in index [:fns renderer :lambda-params]))
                         (= "ref" (:expression-kind row)) (uuid? owner)
                         (= input (get-in index [:fns owner :input-type-fn-id]))
                         (= [:list {:rule [:union :null :text] :fn-ids [:list :text]}] domain)
                         (= 2 (count rows) (count (receipt/bindings proof)))
                         (every? #(and (= [suppressed] (:target-path %)) (seq (:scope-path %))
                                       (nil? (:expression-kind %)) (= sequence-id (:type-override-fn-id %))) rows)))
    (-> plan
        (update-in [:additions :fn] (partial attach :id))
        (update-in [:additions :fn-version] (partial attach :fn-id)))))


(defn- renderer-claim
  [source index trusted]
  (let [input (input-id renderer)
        members (get-in index [:members input])
        a (:analysis (compile/analyze-stored (view/collect-frozen renderer index) renderer trusted))
        readers (for [{:keys [kind name address whole-bindable?]} (vals (get-in a [:public-input :routes]))
                      :when (= [:input-field :suppressed] [kind name])
                      :let [[[id scope] path] address]]
                  (do (require-proof! (and (= id renderer) whole-bindable? (seq scope) (= 1 (count path))))
                      [scope path]))]
    (require-proof! (and (= :checked (:status a)) (= input (get-in index [:fns renderer :input-type-fn-id]))
                         (= 4 (count (set readers)))
                         (= {suppressed 2 (ids/slot-id (editor :_anon-5c2e04105e6160f5) :suppressed) 2}
                            (frequencies (map (comp first second) readers)))))
    {:owner renderer :stamp (stamp source renderer) :name "suppressed"
     :member {:id (ids/fn-slot-id input suppressed) :fn-id input :slot-id suppressed}
     :position (inc (reduce max -1 (keep :position members)))
     :reads (mapv (partial paths/project renderer suppressed) (sort readers))}))


(defn- native-plan
  [source plan {:keys [births cuts]} trusted]
  (let [start (births renderer)
        index (ordinary/index-target source plan)
        guard (check-declarations index (stamp source reader))
        rendered (-> (render-plan source plan trusted false)
                     (update :additions #(merge-with into % guard)))
        typed (restore-renderer-domains rendered (ordinary/index-target source rendered) trusted)
        target (ordinary/index-target source typed)
        claim (renderer-claim source target trusted)
        connected (ordinary/install-group source typed [claim] (constantly true))]
    (require-proof! (and connected (contains? cuts start) (every? #(= start (births %)) handler-ids)))
    (let [candidate (declare-request source connected trusted)
          at (revisions/structured-target-at source candidate)]
      (require-proof! (verified-request-handler source candidate))
      (doseq [cut (subseq cuts >= start)]
        (require-proof! (checked-handlers? (at cut) trusted)))
      candidate)))


(defn replay
  "Install the checked archive only when the full GET and both POST bodies compile at every archived cut."
  [source plan {:keys [cuts births] :as original} trusted]
  (try
    (let [read-plan (store/replay source plan original trusted)]
      (if (store/verified-parent source read-plan)
        (let [index (ordinary/index-target source read-plan)
              proofs (mapv #(writer-evidence source %) [suppress restore])
              start (births reader)
              writers (reduce (fn [candidate proof] (write-plan candidate index proof)) read-plan proofs)
              candidate (-> (render-plan source writers trusted true)
                            (update :additions #(merge-with into % (check-declarations index (:born (first proofs)))))
                            (update :additions #(merge-with into % (declarations index (trusted writer) (first proofs))))
                            (assoc-in [:mapping :inspector-lint-writers] (mapv (comp :id :born) proofs)))
              candidate (declare-request source candidate trusted)
              at (revisions/structured-target-at source candidate)]
          (require-proof! (and (contains? cuts start) (every? #(= start (births %)) (concat handler-ids [suppress restore]))
                               (verified-writer-parents source candidate)
                               (verified-request-handler source candidate)))
          (if (every? #(checked-handlers? (at %) trusted) (subseq cuts >= start)) candidate plan))
        (if (and births (births renderer) (births writer) (births reader)
                 (nil? (get-in plan [:mapping :inspector-lint-request])))
          (native-plan source plan original trusted)
          plan)))
    (catch clojure.lang.ExceptionInfo error
      (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
        plan
        (throw error)))))
