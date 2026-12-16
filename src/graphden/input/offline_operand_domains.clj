(ns graphden.input.offline-operand-domains
  "Restore authored collection types erased from archived reference operands."
  (:require
    [graphden.input.binding-domains :as domains]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.types.core :as types]
    [graphden.types.field-receipt :as receipt]
    [graphden.util.ns-path :as ns-path]))


(def ^:private json-sequence [:list :jsonb])
(def ^:private sequence-id (ids/primitive-fn-id :sequence))
(def ^:private jsonb-id (ids/primitive-fn-id :jsonb))
(def ^:private revision-stamp (juxt :branch-id :change-id :change-revision))


(def ^:private registry-sequences
  {(ids/fn-id "app.registry" :_fork-owned-names)
   ;; The inherited coalesce accepts nil. This particular writer always
   ;; supplies the non-null list arm, whose physical annotation is sequence.
   {:reader #uuid "f68fdf34-9ef1-5fb2-be3c-8f85570e72c0" :nullable? true :type [:list [:map :keyword :any]]}
   (ids/fn-id "app.registry" :_pub-fn-changes)
   {:reader (ids/fn-id "app.registry" :_compat-old-public) :type [:list [:map :keyword :any]]}
   (ids/fn-id "app.registry" :_pub-dep-changes)
   {:reader (ids/fn-id "app.registry" :_dep-old-map) :type [:list {:name :text :version :text}]}})


(defn- only
  [[value & others]]
  (when (empty? others) value))


(defn- declared-argument
  [canonical-fields definitions parent slot-id registry-reader]
  (let [{:keys [canonical? row membership type]} (canonical-fields slot-id)
        definition (definitions parent)]
    (when (and canonical? definition (= parent (:fn-id definition))
               (= (or registry-reader parent) (:fn-id membership))
               (= slot-id (:id row) (:slot-id membership)))
      {:fn-id parent :name (:name definition) :type type :field-id slot-id :type-id (:type-fn-id row)})))


(defn- fits-native-collection?
  [type {:keys [type-id] contract :type}]
  (let [collection? (cond (types/list-type? type) types/list-type?
                          (types/map-type? type) types/map-type?)]
    (and collection? (uuid? type-id)
         (not (types/type-any? (some-fn types/fn-type? types/type-var?) type))
         (some (fn [arm]
                 (and (collection? arm)
                      (let [fit (types/unify arm type)]
                        (and (map? fit) (types/subtype? type (types/resolve fit arm))))))
               (or (types/union-members contract) [contract])))))


(defn- registry-argument?
  [{:keys [nullable?] domain :type} type argument]
  (and (or (= json-sequence type (:type argument))
           (and domain (= (if nullable? [:union :null type] type) (:type argument))
                (= domain (types/resolve-alias type))))
       (= (if nullable? (ids/primitive-fn-id :any) sequence-id) (:type-id argument))))


(defn- claim
  [{:keys [definitions fns fields trusted paths by-id canonical-fields]} {:keys [fn-id slot-id ref-fn-id id] :as writer}]
  (let [definition (definitions fn-id)
        name (some-> (get-in fields [slot-id :name]) keyword)
        spec (get-in definition [:args name])
        function (fns fn-id)
        parent (only (:parent-ids function))
        signature (get-in trusted [parent :signature])
        type (when (map? spec) (:type spec))
        registry-sequence (registry-sequences fn-id)
        argument (if canonical-fields
                   (when-not signature
                     (declared-argument canonical-fields definitions parent slot-id (:reader registry-sequence)))
                   (merge (get-in signature [:physical-abi :arguments name])
                          (select-keys signature [:fn-id :name])
                          {:type (get-in signature [:args name])}))
        row (by-id id)
        physical (if (types/map-type? type) jsonb-id sequence-id)]
    (when (and (map? spec) (uuid? ref-fn-id)
               (if canonical-fields
                 (registry-argument? registry-sequence type argument)
                 (fits-native-collection? type argument))
               (= physical (:type-override-fn-id writer))
               (keyword? (:ref spec)) (= parent (:fn-id argument))
               (= slot-id (:field-id argument)) (= (:parent definition) (:name argument))
               (= (:namespace definition) (paths (:namespace-id function)))
               (= [id fn-id [] [slot-id] "ref" ref-fn-id physical]
                  ((juxt :id :fn-id :scope-path :target-path :expression-kind :ref-fn-id :type-override-fn-id) row))
               (not-any? some? (map writer [:org-id :resolver-fn-id :terminal :required :list-append :list-closed])))
      (let [domain (types/resolve-alias type)]
        ;; Persist the closed schema when the authored alias expands to the
        ;; exact trusted argument domain, retaining the physical FK.
        {:source writer :row row :definition definition
         :type (if (or (= domain (:type argument)) (= domain (:type registry-sequence))) domain type)}))))


(defn- constraint
  [{:keys [fns versions writes provenance origins]} owner claims]
  (let [input-id (:id (migration/input-type-record {:id owner}))
        input (fns input-id)
        birth (only (versions input-id))
        prior (:constraint input)
        fixed? (fn [{:keys [source row]}]
                 (let [id (:id row)
                       event (only (writes id))
                       stamp (ordinary/archived-writer-stamp provenance source)]
                   (and stamp (= (revision-stamp stamp) (revision-stamp birth) (revision-stamp event))
                        (= (:id stamp) (:id event)) (nil? (:deleted-at event))
                        (= id (origins [[owner []] (:target-path row)]))
                        (= (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id :type-override-fn-id])
                           (mapv event [:fn-id :scope-path :target-path :expression-kind :ref-fn-id :type-override-fn-id])))))]
    (when (and birth (nil? (:deleted-at birth)) (= prior (:constraint birth))
               (= input-id (get-in fns [owner :input-type-fn-id]))
               (= input-id (:id input)) (empty? (:parent-ids input))
               (not-any? input [:return-type-fn-id :base-fn-id :element-fn-id :input-type-fn-id])
               (or (nil? prior) (= {} prior) (receipt/receipt? prior))
               (every? fixed? claims))
      (let [policies (into {} (map (fn [{:keys [row type]}]
                                     [(:id row) {:row row :type type :type-override-fn-id (:type-override-fn-id row)
                                                 :target-path (:target-path row)}])) claims)
            installed (set (map :id (receipt/bindings prior)))]
        (when (not-any? installed (keys policies))
          (let [candidate [receipt/binding-tag (vec (second prior))
                           (into (vec (nth prior 2 [])) (domains/authored owner (mapv :row claims) policies identity))]]
            (try
              (receipt/bindings candidate)
              [input-id candidate]
              (catch clojure.lang.ExceptionInfo error
                (when-not (= :types/field-receipt (:type (ex-data error)))
                  (throw error))))))))))


(defn replay
  "Recover complete authored operand annotations with unchanged binding and version IDs."
  [source plan {:keys [declarations prepared fields]} trusted & [{:keys [graph-arguments?]}]]
  (let [[branch & siblings] (:branch source)]
    (if (and (uuid? (:id branch)) (empty? siblings) (nil? (:base-branch-id branch)) (empty? (:branch-merge source)))
      (let [target (ordinary/index-target source plan)
            context (assoc target :definitions (into {} (map (juxt :fn-id identity)) declarations)
                           :paths (ns-path/path-map (:ns source)) :trusted trusted
                           :canonical-fields (when graph-arguments? fields))
            candidates (into [] (keep (partial claim context)) (:binding source))]
        (if (seq candidates)
          (let [parsed (parse/parse-prepared-module (assoc prepared :fn-defs (vec (distinct (map :definition candidates)))))
                declared (into {} (map (juxt :id identity)) (filter #(= :binding (:kind %)) parsed))
                clean #(into {} (remove (comp nil? val)) %)
                certified (filter (fn [{:keys [source row]}]
                                    (when-let [parsed (declared (:id row))]
                                      (= (clean source) (clean (dissoc parsed :kind))))) candidates)
                stamps {:branch (:id branch) :writers (group-by :binding-id (:binding-version source))
                        :functions (group-by :fn-id (:fn-version source))}
                proof (assoc target :versions (group-by :fn-id (get-in plan [:additions :fn-version]))
                             :writes (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
                             :origins (get-in plan [:mapping :binding-origins]) :provenance stamps)
                constraints (into {} (keep (fn [[owner claims]] (constraint proof owner claims)))
                                  (group-by (comp :fn-id :row) certified))
                attach (fn [id-key rows]
                         (mapv #(if-let [value (constraints (id-key %))] (assoc % :constraint value) %) rows))]
            (if (seq constraints)
              (-> plan
                  (update-in [:additions :fn] (partial attach :id))
                  (update-in [:additions :fn-version] (partial attach :fn-id)))
              plan))
          plan))
      plan)))
