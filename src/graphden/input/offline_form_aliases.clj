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
  (reduce (fn [local-profiles name]
            (into [] (mapcat #(vector % (assoc % name nil) (assoc % name (markers name)))) local-profiles))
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


(defn two-selectors
  "Build both presence orders, optionally retaining an already declared alias."
  [target owner input first-field second-name & [{:keys [reuse-alias?]}]]
  (let [any (ids/primitive-fn-id :any)
        second-field (ids/slot-id owner second-name)
        names [:$form-value :$form-alias :$form-presence :$prefer-form-value :$prefer-form-alias]
        [value input-alias presence prefer-value prefer-alias :as hidden] (mapv (partial ids/slot-id owner) names)
        declared (array-map :value {:type :any :required false}
                            :alias {:type :any :required false} :tag :bool)
        records (parse/inline-record-rows-for-return-type declared {:any any})
        record-id (:id (some #(when (= :fn (:kind %)) %) records))
        existing (get-in target [:members input])
        named (filter #(= (name second-name) (get-in target [:fields (:slot-id %) :name])) existing)
        alias-row (get-in target [:fields second-field])
        retained? (and reuse-alias? (= [second-field] (mapv :slot-id named))
                       (= first-field (:source-slot-id alias-row)) (false? (:required alias-row))
                       (nil? (:input-default (first named))))
        position (inc (reduce max -1 (keep :position existing)))
        row (partial new-row owner)
        new-fields (cond-> (mapv (fn [id field-name type] {:id id :name (name field-name) :type-fn-id type :required false})
                                 hidden names [any any record-id any any])
                     (not retained?) (conj {:id second-field :name (name second-name) :type-fn-id any :required false}))
        members (mapv (fn [{:keys [id]} offset]
                        {:id (ids/fn-slot-id input id) :fn-id input :slot-id id :position (+ position offset)})
                      new-fields (range (count new-fields)))
        record-rows (update-vals (group-by :kind records) #(mapv (fn [r] (dissoc r :kind)) %))]
    (when (and record-id (or retained? (and (empty? named) (nil? alias-row)))
               (not-any? #(get-in target [:fields %]) hidden))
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
                                      (aliases/optional-value-rows row [] [input-alias] first-field)
                                      (aliases/presence-selection-rows row {:destination prefer-value :record presence :key :value
                                                                            :preferred value :fallback input-alias})
                                      (aliases/presence-selection-rows row {:destination prefer-alias :record presence :key :alias
                                                                            :preferred input-alias :fallback value})))))})))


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
             (= (set (for [item names] [item :any false]))
                (set (map (juxt :name :type :required) fields)))))
      (catch clojure.lang.ExceptionInfo error
        (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
          (throw error))))))


(defn- reuse-presence
  "An installed sibling can already own the anonymous presence record.
   Reuse only a complete identical record available in the same change."
  [{:keys [root target input-events member-events]} stamp {functions :fn :keys [slot fn-slot] :as rows}]
  (let [[record & others] functions
        id (:id record)
        members (filterv #(= id (:fn-id %)) fn-slot)
        fields (set (map :slot-id members))
        clean #(dissoc % :author-id :author-label)
        change (juxt :change-id :change-revision)
        same? #(= (change stamp) (change (revisions/single-root-event root %)))]
    (when (and record (empty? others) (seq members) (:change-revision stamp)
               (= record (clean (get-in target [:fns id])))
               (= (sort-by :id members) (sort-by :id (map clean (get-in target [:members id]))))
               (= fields (set (keep #(when (and (fields (:id %)) (= % (clean (get-in target [:fields (:id %)]))))
                                       (:id %)) slot)))
               (same? (input-events id)) (every? #(same? (member-events (:id %))) members))
      (-> rows
          (dissoc :fn)
          (update :slot #(filterv (comp not fields :id) %))
          (update :fn-slot #(filterv (fn [m] (not= id (:fn-id m))) %))))))


(defn- replay-one
  [source history trusted stamps approved? destination installed plan {:keys [fn-id slot-id id type-override-fn-id] :as writer}]
  (let [target (or (:target installed) (ordinary/index-target source plan))
        input (get-in target [:fns fn-id :input-type-fn-id])
        type (ids/primitive-fn-id :any)
        legacy (get-in target [:fields slot-id])
        [input-alias & duplicates] (keep (fn [{:keys [slot-id]}]
                                           (let [member (get-in target [:fields slot-id])]
                                             (when (= (:id legacy) (:source-slot-id member)) member)))
                                         (get-in target [:members input]))
        original (get-in target [:by-id id])]
    (if (and original input-alias (empty? duplicates) (false? (:required input-alias)) (= type type-override-fn-id (:type-fn-id input-alias) (:type-fn-id legacy))
             (not= (:name input-alias) (:name legacy))
             (= [id fn-id [] [slot-id] nil false type]
                (mapv original [:id :fn-id :scope-path :target-path :expression-kind :value-present :type-override-fn-id]))
             (not-any? some? (map writer [:org-id :ref-fn-id :value :resolver-fn-id :required :terminal :list-append :list-closed])))
      (let [names (mapv (comp keyword :name) [input-alias legacy])
            trace (fn [graph owner _] (reader-priorities owner names graph))
            graph ((:graph history) (:latest history))
            sites (trace graph fn-id writer)
            stamp (ordinary/archived-writer-stamp stamps writer)]
        (if (and stamp sites (every? (partial approved? graph) (keys sites))
                 (revisions/same-readers? history fn-id writer sites trace))
          (if-let [{:keys [selectors rows]} (two-selectors target fn-id input (:id input-alias) (second names))]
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
                      generated (if installed (reuse-presence installed stamp additions) additions)
                      current (cond-> original installed (dissoc :author-id :author-label))
                      candidate (when generated (install plan target current (:id input-alias) stamp generated))]
                  (if (and candidate
                           (or installed
                               (verify source candidate fn-id names trusted
                                       (conj (:input-binding additions) (assoc original :target-path [(:id input-alias)])))))
                    candidate plan))
                plan))
            plan)
          plan))
      plan)))


(defn replay
  "Convert both archived names and keep the original policy row and version."
  [source plan history trusted stamps approved? destination writers]
  (let [parents (into #{} (mapcat :parent-ids) (:fn source))]
    (reduce (partial replay-one source history trusted stamps approved? destination nil)
            plan (remove (comp parents :fn-id) writers))))


(defn installed-proposal
  "Build the priority readers for a numbered installation. The caller must
   complete the missing ports and compile the entire group before committing."
  [{:keys [source histories root] :as ctx} plan history writer]
  (let [stamps {:branch root :writers (:binding histories) :functions (:fn histories)}
        direct (fn [_ _ reader] reader)
        approved? (fn [_ {:keys [fn-id callbacks item-id]}]
                    (and (empty? callbacks) (nil? item-id) ((:reader-isolated? @(:timeline ctx)) fn-id)))
        candidate (replay-one source history nil stamps approved? direct ctx plan writer)]
    (when-not (identical? plan candidate) candidate)))


(defn relay-reader
  "Route a caller's entire archived reader set through the callee's restored named input."
  [target graph owner {:keys [slot-id]} readers]
  (let [field (get-in target [:fields slot-id])
        usage (when (seq readers) (first (:uses (first readers))))
        callee (get-in target [:by-id usage :ref-fn-id])
        source (:source-slot-id field)
        name (some-> field :name keyword)
        policy (when (and (uuid? callee) (uuid? source)) (get-in target [:by-id (ids/binding-id callee source)]))
        input (get-in target [:fns callee :input-type-fn-id])]
    (when (and usage name policy
               (contains? #{[source] [slot-id]} (:target-path policy))
               (= [callee [] nil (ids/primitive-fn-id :any)]
                  (mapv policy [:fn-id :scope-path :expression-kind :type-override-fn-id]))
               (some #(= slot-id (:slot-id %)) (get-in target [:members input]))
               (every? (fn [{:keys [uses callbacks item-id]}]
                         (let [[parent _ target edge] (first callbacks)]
                           (and (= usage (first uses)) (nil? item-id)
                                (= [owner callee usage] [parent target edge]))))
                       readers)
               (= (supplied-readers graph callee name)
                  (into #{} (map #(-> % (update :uses subvec 1) (update :callbacks subvec 1))) readers)))
      #{{:fn-id callee :slot-id slot-id :name name :uses [usage] :callbacks (:callbacks (first readers))}})))


(defn- branch-value-readers?
  [callback graph owner writer]
  (let [callee (:ref-fn-id callback)
        edge [owner (:slot-id callback) callee (:id callback)]
        priorities (reader-priorities callee [:current-value :value] graph)
        entries (surface/surface-entries owner graph)
        reader-key (juxt :uses :slot-id :fn-id)
        readers (into #{} (map reader-key) (keys priorities))]
    (and (seq readers) (= #{:input} (:accepted (surface/surface-names owner graph)))
         (= callback (get-in graph [:binding-by-fn-slot [owner (:slot-id callback)]]))
         (every? (fn [args]
                   (let [trace (routes/reference-reader-index graph owner writer (surface/translate-arguments entries args))
                         selected (into #{} (comp (filter #(= (:id writer) (:binding-id (key %)))) (mapcat val))
                                        (:readers-by-origin trace))]
                     (and (:complete? trace)
                          (every? #(and (= [edge] (:callbacks %)) (= (:id callback) (first (:uses %)))) selected)
                          (= readers (into #{} (map #(reader-key (update % :uses subvec 1))) selected)))))
                 [{} {:input nil} {:input (Object.)}]))))


(defn replay-branch-value
  "Give both inputs of the archived union predicate the same deferred current value."
  [source plan {:keys [graph latest] :as history}]
  (if-not graph
    plan
    (let [original (graph latest)
          target (ordinary/index-target source plan)
          active (ids/fn-id "app.forms" :_render-active)
          predicate (ids/fn-id "app.forms" :_render-branch-fits?)
          selection (ids/fn-id "core.hof" :find-first)
          [call & other-calls] (filter #(and (= [] (:scope-path %)) (= "ref" (:expression-kind %))
                                             (= [selection] (get-in target [:fns (:ref-fn-id %) :parent-ids])))
                                       (get-in target [:bindings active]))
          owner (:ref-fn-id call)
          bindings (get-in target [:bindings owner])
          [callback & other-callbacks] (filter #(= [[] [(ids/slot-id selection :pred)] "ref" predicate]
                                                   ((juxt :scope-path :target-path :expression-kind :ref-fn-id) %))
                                               bindings)
          [writer & other-writers] (filter #(and (= [] (:scope-path %)) (= "ref" (:expression-kind %))
                                                 (= (ids/fn-id "app.forms" :_render-value) (:ref-fn-id %))
                                                 (= ["current-value"] (mapv (comp :name (:fields target)) (:target-path %))))
                                           bindings)
          [field] (:target-path writer)
          value (ids/slot-id predicate :value)
          scope [(:id callback)]
          rows (into {} (map (juxt (juxt :scope-path :target-path) identity)) bindings)
          relay (rows [scope [field]])
          row (new-row owner scope [value] (projection field))
          archival (into {} (map (juxt :id identity)) (:binding source))]
      (if (and call callback writer (empty? other-calls) (empty? other-callbacks) (empty? other-writers)
               (every? (comp archival :id) [writer callback])
               (= [owner scope [field] "projection" [] [field]]
                  ((juxt :fn-id :scope-path :target-path :expression-kind :projection-scope-path :projection-path) relay))
               (nil? (rows [scope [value]])))
        (let [original-writer (archival (:id writer))
              stamps {:branch (get-in source [:branch 0 :id])
                      :writers (group-by :binding-id (:binding-version source))
                      :functions (group-by :fn-id (:fn-version source))}
              stamp (ordinary/archived-writer-stamp stamps original-writer)
              trace (partial branch-value-readers? (get-in original [:binding-by-fn-slot [owner (ids/slot-id selection :pred)]]))]
          (if (and stamp (revisions/same-readers? history owner original-writer true trace))
            (ordinary/append-archived-projection plan target stamp row)
            plan))
        plan))))
