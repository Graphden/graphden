(ns graphden.input.offline-form-aliases
  "Preserve the two caller names of a stored form field when its readers use different priorities."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-alias-shadow :as aliases]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.versioning.storage.input :as inputs]))


(defn- supplied-readers
  [graph owner name]
  (set (:readers (routes/supplied-reader-ownership graph owner name))))


(defn- profiles
  [names markers]
  (reduce (fn [profiles name]
            (into [] (mapcat #(vector % (assoc % name nil) (assoc % name (markers name)))) profiles))
          [{}] (sort names)))


(defn- reader-priorities
  [owner names graph]
  (let [[first-name second-name] names
        accepted (:accepted (surface/surface-names owner graph))
        entries (surface/surface-entries owner graph)]
    (when (and (<= (count accepted) 4) (every? accepted names))
      (let [readers (supplied-readers graph owner first-name)]
        (when (and (seq readers) (= readers (supplied-readers graph owner second-name)))
          (let [markers (zipmap (sort accepted) (repeatedly #(Object.)))
                translate (partial surface/translate-arguments entries)
                keys-by-name (into {} (map #(vector % (set (keys (translate {% (markers %)}))))) accepted)
                named (select-keys markers names)
                sample (routes/forwarding-origin-index graph owner (translate named))
                priorities (into {}
                                 (keep (fn [{:keys [reader origin]}]
                                         (when (readers reader)
                                           [reader (some #(when (identical? (:value origin) (markers %)) %) names)])))
                                 (:reads sample))]
            (when (and (:complete? sample) (= readers (set (keys priorities)))
                       (= (set names) (set (vals priorities)))
                       (= (count (mapcat val keys-by-name)) (count (into #{} (mapcat val) keys-by-name)))
                       (every? (fn [args]
                                 (let [trace (routes/forwarding-origin-index graph owner (translate args))
                                       reads (filter #(readers (:reader %)) (:reads trace))]
                                   (and (:complete? trace) (= (count reads) (count readers))
                                        (every? (fn [{:keys [reader origin]}]
                                                  (let [primary (priorities reader)
                                                        backup (if (= primary first-name) second-name first-name)
                                                        present (some #(when (contains? args %) %) [primary backup])]
                                                    (if present
                                                      (and (= :supplied (:kind origin))
                                                           ((keys-by-name present) (:input-key origin))
                                                           (identical? (args present) (:value origin)))
                                                      (= :absent (:kind origin)))))
                                                reads))))
                               (profiles accepted markers)))
              priorities)))))))


(defn- new-row
  [owner scope path expression]
  (merge {:id (migration/derived-id :archived-form-value-precedence owner scope path)
          :fn-id owner :scope-path scope :target-path path :value-present false}
         expression))


(defn- projection
  [field]
  {:expression-kind "projection" :projection-scope-path [] :projection-path [field]})


(defn- two-selectors
  [target owner input first-field second-name]
  (let [any (ids/primitive-fn-id :any)
        second-field (ids/slot-id owner second-name)
        names [:$form-value :$form-alias :$form-presence :$prefer-form-value :$prefer-form-alias]
        [value alias presence prefer-value prefer-alias :as hidden] (mapv (partial ids/slot-id owner) names)
        declared (array-map :value {:type :any :required false}
                            :alias {:type :any :required false} :tag :bool)
        records (parse/inline-record-rows-for-return-type declared {:any any})
        record-id (:id (some #(when (= :fn (:kind %)) %) records))
        existing (get-in target [:members input])
        position (inc (reduce max -1 (keep :position existing)))
        row (partial new-row owner)
        new-fields (mapv (fn [id field-name type] {:id id :name (name field-name) :type-fn-id type :required false})
                         (conj hidden second-field) (conj names second-name) [any any record-id any any any])
        members (mapv (fn [{:keys [id]} offset]
                        {:id (ids/fn-slot-id input id) :fn-id input :slot-id id :position (+ position offset)})
                      new-fields (range (count new-fields)))
        record-rows (update-vals (group-by :kind records) #(mapv (fn [r] (dissoc r :kind)) %))]
    (when (and record-id
               (not-any? (fn [member] (= (name second-name) (get-in target [:fields (:slot-id member) :name]))) existing)
               (not-any? #(get-in target [:fields %]) (conj hidden second-field)))
      {:selectors [prefer-alias prefer-value]
       :rows (-> record-rows
                 (update :slot into new-fields)
                 (update :fn-slot into members)
                 (assoc :input-binding
                        (into [(row [] [presence (ids/slot-id record-id :value)] (projection second-field))
                               (row [] [presence (ids/slot-id record-id :alias)] (projection first-field))
                               (row [] [presence (ids/slot-id record-id :tag)]
                                    {:expression-kind "value" :value-present true :value true})]
                              (concat (aliases/optional-value-rows row [] [value] second-field)
                                      (aliases/optional-value-rows row [] [alias] first-field)
                                      (aliases/presence-selection-rows row {:destination prefer-value :record presence :key :value
                                                                            :preferred value :fallback alias})
                                      (aliases/presence-selection-rows row {:destination prefer-alias :record presence :key :alias
                                                                            :preferred alias :fallback value})))))})))


(defn- address
  [{:keys [fn-id scope-path target-path]}]
  [[fn-id scope-path] target-path])


(defn- version
  [stamp fk row]
  (assoc (merge (select-keys stamp [:branch-id :change-id :change-revision :created-at :author-id :author-label]) row)
         fk (:id row) :id (migration/derived-id :archived-form-value-precedence-version fk (:id row) (:id stamp))))


(defn install
  "Move the existing policy and version to a proved alias and append its readers."
  [plan target original field stamp additions]
  (let [{:keys [fn-slot input-binding slot]} additions
        functions (:fn additions)
        id (:id original)
        occupied (set (map address (vals (:by-id target))))
        members (into #{} (comp (mapcat val) (map :id)) (:members target))
        origins (get-in plan [:mapping :binding-origins])
        initial (get-in plan [:additions :input-binding])
        original-version (filterv #(= id (:input-binding-id %)) (get-in plan [:additions :input-binding-version]))
        move (fn [id-key rows] (mapv #(cond-> % (= id (id-key %)) (assoc :target-path [field])) rows))
        updated-address [[(:fn-id original) []] [field]]
        generated-addresses (map address input-binding)]
    (when (and (= [original] (filterv #(= id (:id %)) initial))
               (= 1 (count original-version)) (= (:target-path original) (:target-path (first original-version)))
               (= id (origins (address original))) (not (occupied updated-address))
               (= (count generated-addresses) (count (set generated-addresses)))
               (not-any? occupied generated-addresses)
               (not-any? #(get-in target [:fns (:id %)]) functions)
               (not-any? #(get-in target [:fields (:id %)]) slot)
               (not-any? (comp members :id) fn-slot)
               (not-any? #(get-in target [:by-id (:id %)]) input-binding))
      (-> plan
          (update-in [:additions :input-binding] (partial move :id))
          (update-in [:additions :input-binding-version] (partial move :input-binding-id))
          (update :additions #(merge-with into % additions))
          (update-in [:additions :fn-version] into (map #(version stamp :fn-id (dissoc % :org-id :namespace-id :parent-ids))) functions)
          (update-in [:additions :fn-slot-version] into (map #(version stamp :fn-slot-id (dissoc % :org-id))) fn-slot)
          (update-in [:additions :input-binding-version] into (map (partial ordinary/projection-version stamp)) input-binding)
          (update-in [:mapping :binding-origins]
                     #(into (assoc (dissoc % (address original)) updated-address id)
                            (map (juxt address :id)) input-binding))
          (update :exceptions #(filterv (fn [e] (not= [:cross-reference-input id] ((juxt :code :id) e))) %))))))


(defn- verify
  [source candidate owner names trusted rows]
  (let [index (ordinary/index-target source candidate)
        storage (assoc index :bindings (:by-id index))]
    (try
      (doseq [row rows] (inputs/validate-row! storage row))
      (let [{:keys [analysis]} (compile/analyze-stored (view/collect-frozen owner index) owner trusted)
            fields (filter #(contains? (set names) (:name %)) (get-in analysis [:public-input :root :fields]))]
        (and (= :checked (:status analysis))
             (= (set (map #(vector % :any false) names))
                (set (map (juxt :name :type :required) fields)))))
      (catch clojure.lang.ExceptionInfo error
        (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
          (throw error))))))


(defn- replay-one
  [source history trusted stamps approved? destination plan {:keys [fn-id slot-id id type-override-fn-id] :as writer}]
  (let [target (ordinary/index-target source plan)
        input (get-in target [:fns fn-id :input-type-fn-id])
        type (ids/primitive-fn-id :any)
        legacy (get-in target [:fields slot-id])
        [alias & duplicates] (keep (fn [{:keys [slot-id]}]
                                     (let [member (get-in target [:fields slot-id])]
                                       (when (= (:id legacy) (:source-slot-id member)) member)))
                                   (get-in target [:members input]))
        original (get-in target [:by-id id])]
    (if (and original alias (empty? duplicates) (false? (:required alias)) (= type type-override-fn-id (:type-fn-id alias) (:type-fn-id legacy))
             (not= (:name alias) (:name legacy))
             (= [id fn-id [] [slot-id] nil false type]
                (mapv original [:id :fn-id :scope-path :target-path :expression-kind :value-present :type-override-fn-id]))
             (not-any? some? (map writer [:org-id :ref-fn-id :value :resolver-fn-id :required :terminal :list-append :list-closed])))
      (let [names (mapv (comp keyword :name) [alias legacy])
            trace (fn [graph owner _] (reader-priorities owner names graph))
            graph ((:graph history) (:latest history))
            sites (trace graph fn-id writer)
            stamp (ordinary/archived-writer-stamp stamps writer)]
        (if (and stamp sites (every? (partial approved? graph) (keys sites))
                 (revisions/same-readers? history fn-id writer sites trace))
          (if-let [{:keys [selectors rows]} (two-selectors target fn-id input (:id alias) (second names))]
            (let [priority (zipmap names selectors)
                  lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                  list-uses (scoped/list-uses source (:by-id target) lists (:branch stamps))
                  readers (mapv (fn [[reader source-name]]
                                  (let [{:keys [uses slot-id fn-id]} (destination target graph reader)
                                        [scope path] (scoped/replay-address list-uses [uses [slot-id]])]
                                    (when (and (seq scope) (= fn-id (get-in target [:by-id (peek scope) :ref-fn-id])))
                                      (new-row (:fn-id writer) scope path (projection (priority source-name))))))
                                (sort-by (comp (juxt :uses :slot-id) key) sites))]
              (if (and (every? some? readers)
                       (= (count readers) (count (set (map address readers)))))
                (let [additions (update rows :input-binding into readers)
                      candidate (install plan target original (:id alias) stamp additions)]
                  (if (and candidate (verify source candidate fn-id names trusted
                                             (conj (:input-binding additions) (assoc original :target-path [(:id alias)]))))
                    candidate plan))
                plan))
            plan)
          plan))
      plan)))


(defn replay
  "Convert both archived names and keep the original policy row and version."
  [source plan history trusted stamps approved? destination writers]
  (let [parents (into #{} (mapcat :parent-ids) (:fn source))]
    (reduce (partial replay-one source history trusted stamps approved? destination)
            plan (remove (comp parents :fn-id) writers))))


(defn relay-reader
  "Route a caller's entire archived reader set through the callee's restored named input."
  [target graph owner {:keys [slot-id]} readers]
  (let [field (get-in target [:fields slot-id])
        use (when (seq readers) (first (:uses (first readers))))
        callee (get-in target [:by-id use :ref-fn-id])
        source (:source-slot-id field)
        name (some-> field :name keyword)
        policy (when (and (uuid? callee) (uuid? source)) (get-in target [:by-id (ids/binding-id callee source)]))
        input (get-in target [:fns callee :input-type-fn-id])]
    (when (and use name policy
               (contains? #{[source] [slot-id]} (:target-path policy))
               (= [callee [] nil (ids/primitive-fn-id :any)]
                  (mapv policy [:fn-id :scope-path :expression-kind :type-override-fn-id]))
               (some #(= slot-id (:slot-id %)) (get-in target [:members input]))
               (every? (fn [{:keys [uses callbacks item-id]}]
                         (let [[parent _ target edge] (first callbacks)]
                           (and (= use (first uses)) (nil? item-id)
                                (= [owner callee use] [parent target edge]))))
                       readers)
               (= (supplied-readers graph callee name)
                  (into #{} (map #(-> % (update :uses subvec 1) (update :callbacks subvec 1))) readers)))
      #{{:fn-id callee :slot-id slot-id :name name :uses [use] :callbacks (:callbacks (first readers))}})))
