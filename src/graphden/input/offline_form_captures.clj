(ns graphden.input.offline-form-captures
  "Recover archived form readers of stored list operands and their scoped defaults."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-form-aliases :as form-aliases]
    [graphden.input.offline-form-records :as form-records]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-positional-callbacks :as positional]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(defn- supplied-profiles
  [entries markers fields]
  (map (fn [args] [args (surface/translate-arguments entries args)])
       (reduce (fn [profiles field]
                 (mapcat #(vector % (assoc % field nil) (assoc % field (markers field))) profiles))
               [{}] fields)))


(defn- disjoint-names?
  [entries fields]
  (let [paths (mapcat #(keys (surface/translate-arguments entries {% true})) fields)]
    (= (count paths) (count (set paths)))))


(defn- read-mode
  [graph owner writer entries markers profiles {:keys [name uses] :as reader}]
  (let [field-keys (keys (surface/translate-arguments entries {name (markers name)}))
        writer-origin? (fn [[_ args]] (routes/archived-reference-read? graph owner args [] writer reader))]
    (cond
      (every? writer-origin? profiles) :projection
      (and (contains? markers name)
           (every? (fn [[args translated :as profile]]
                     (if-let [value (find args name)]
                       (some #(routes/archived-supplied-read? graph owner translated % (val value) uses reader) field-keys)
                       (writer-origin? profile)))
                   profiles))
      :default)))


(defn- relay-path
  [target callee slot-id]
  (let [input-type (get-in target [:fns callee :input-type-fn-id])
        [member & duplicate] (filter #(= slot-id (:slot-id %)) (get-in target [:members input-type]))
        [relay & others] (filter #(= ["projection" [] [slot-id]]
                                     ((juxt :expression-kind :projection-scope-path :projection-path) %))
                                 (get-in target [:bindings callee]))]
    (when (and member (empty? duplicate) (nil? (:input-default member)) relay (empty? others)
               (= [[slot-id] false] (mapv relay [:target-path :value-present]))
               (not-any? some? (map relay [:type-override-fn-id :resolver-fn-id :required :terminal])))
      (not-empty (:scope-path relay)))))


(defn- relay-chain?
  [target start slot-id uses]
  (loop [callee start remaining uses]
    (when-let [path (relay-path target callee slot-id)]
      (when (and (<= (count path) (count remaining)) (= path (subvec remaining 0 (count path))))
        (or (= path remaining)
            (recur (get-in target [:by-id (peek path) :ref-fn-id]) (subvec remaining (count path))))))))


(defn- relay-entry
  [target graph {:keys [fn-id slot-id uses item-id]} chain? depth]
  (let [prefix (subvec uses 0 depth)
        suffix (subvec uses depth)
        callee (get-in target [:by-id (peek prefix) :ref-fn-id])
        field (some-> (get-in target [:fields slot-id :name]) keyword)]
    (when (and field (if chain? (relay-chain? target callee slot-id suffix) (= suffix (relay-path target callee slot-id))))
      (let [{:keys [accepted]} (surface/surface-names callee graph)
            entries (surface/surface-entries callee graph)
            observed (when (disjoint-names? entries accepted)
                       (:readers (routes/supplied-reader-ownership graph callee field)))]
        (when (= #{[fn-id slot-id suffix [] item-id]}
                 (into #{} (map (juxt :fn-id :slot-id :uses :callbacks :item-id)) observed))
          [callee prefix])))))


(defn- type-port-destination
  [target graph {:keys [uses] :as reader}]
  (if-let [[callee prefix] (some (partial relay-entry target graph reader true) (range 1 (count uses)))]
    (assoc reader :fn-id callee :uses prefix)
    reader))


(defn- capture-destination
  [target graph {:keys [uses] :as reader}]
  (if-let [[callee prefix] (when-not (::ordinary/default-source? reader)
                             (some (partial relay-entry target graph reader false) (reverse (range 1 (count uses)))))]
    (assoc reader :fn-id callee :uses prefix)
    reader))


(defn- original-readers
  [writer trace]
  (when (:complete? trace)
    (into #{} (comp (filter #(= (:id writer) (:binding-id (key %)))) (mapcat val)) (:readers-by-origin trace))))


(defn- proven-reader?
  [target approved? graph {:keys [fn-id slot-id uses item-id] :as reader}]
  (let [input-type (get-in target [:fns fn-id :input-type-fn-id])]
    (and (seq uses) (approved? graph reader)
         (some #(= slot-id (:slot-id %)) (get-in target [:members input-type]))
         (if item-id (ordinary/exact-list-reader? target graph reader)
             (seq (routes/native-reader-slots graph reader))))))


(defn public-arguments
  "Describe archived argument names and their omitted, nil and supplied profiles."
  [graph owner]
  (let [fields (sort (:accepted (surface/surface-names owner graph)))
        entries (surface/surface-entries owner graph)]
    (when (and (<= (count fields) 4) (disjoint-names? entries fields))
      (let [markers (zipmap fields (repeatedly #(Object.)))]
        {:entries entries :markers markers :profiles (vec (supplied-profiles entries markers fields))}))))


(defn- reference-sites
  [reader-shape? target approved? destination graph owner writer]
  (let [selected (original-readers writer (routes/reference-reader-index graph owner writer {}))]
    (when (and (seq selected) (reader-shape? selected) (every? (partial proven-reader? target approved? graph) selected))
      (when-let [{:keys [entries markers profiles]} (public-arguments graph owner)]
        (let [sites (mapv (fn [reader]
                            (when-let [mode (read-mode graph owner writer entries markers profiles reader)]
                              (cond-> reader (= :default mode) (assoc ::ordinary/default-source? true))))
                          selected)]
          (when (every? some? sites) (into #{} (map (partial destination graph)) sites)))))))


(defn- literal-sites
  [target approved? destination graph owner writer]
  (let [selected #(original-readers writer (routes/literal-reader-index graph owner writer %))
        missing (selected {})]
    (when (and (seq missing) (every? (partial proven-reader? target approved? graph) missing))
      (when-let [{:keys [profiles]} (public-arguments graph owner)]
        (when (every? #(= missing (selected (second %))) profiles)
          (into #{} (map (partial destination graph)) missing))))))


(defn- restored-alias-sites
  [target approved? _destination graph owner writer]
  (let [field (get-in target [:fields (:slot-id writer)])]
    (when (and (uuid? (:source-slot-id field)) (false? (:required field))
               (= (ids/primitive-fn-id :any) (:type-fn-id field)))
      (when-let [readers (reference-sites (constantly true) target approved? (fn [_ reader] reader) graph owner writer)]
        (form-aliases/relay-reader target graph owner writer readers)))))


(defn- initializer-profile
  [graph owner writer field supplied-keys [args translated]]
  (let [trace (routes/forwarding-origin-index graph owner translated)
        picked (filter (fn [{:keys [origin]}]
                         (and (= :supplied (:kind origin)) (supplied-keys (:input-key origin))))
                       (:reads trace))]
    (when (:complete? trace)
      (if-let [value (find args field)]
        (let [[{:keys [reader origin]} & others] picked]
          (when (and reader (empty? others) (identical? (val value) (:value origin))
                     (= [(:ref-fn-id writer) [(:id writer)] [] nil]
                        (mapv reader [:fn-id :uses :callbacks :item-id])))
            (:slot-id reader)))
        (when (empty? picked) :omitted)))))


(defn- initializer-sites
  [target approved? destination graph owner writer]
  (let [field (some-> (get-in target [:fields (:slot-id writer) :name]) keyword)]
    (when (and field (contains? (:accepted (surface/surface-names owner graph)) field))
      (when-let [{:keys [entries markers profiles]} (public-arguments graph owner)]
        (let [trace #(original-readers writer (routes/reference-reader-index graph owner writer %))
              missing (trace {})
              supplied-keys (set (keys (surface/translate-arguments entries {field (markers field)})))]
          (when (and (seq missing) (every? (partial proven-reader? target approved? graph) missing)
                     (every? #(= missing (trace (second %))) profiles))
            (let [origins (into #{} (map (partial initializer-profile graph owner writer field supplied-keys)) profiles)
                  initializer (first (disj origins :omitted))]
              (when (and (= origins #{:omitted initializer}) (uuid? initializer))
                (into #{} (map #(assoc (destination graph %) ::ordinary/initializer-field initializer)) missing)))))))))


(defn- supplied-profile?
  [graph owner field source-keys selected sole? [args translated]]
  (if-let [value (find args field)]
    (let [trace (routes/forwarding-origin-index graph owner translated)]
      (if (:complete? trace)
        (= selected (into #{}
                          (keep (fn [{:keys [reader origin]}]
                                  (when (and (= :supplied (:kind origin)) (source-keys (:input-key origin))
                                             (identical? (val value) (:value origin)))
                                    reader)))
                          (:reads trace)))
        (and sole?
             (every? (fn [reader]
                       (some #(routes/archived-supplied-read? graph owner translated % (val value) (:uses reader) reader) source-keys))
                     selected))))
    true))


(defn- type-port-sites
  [target approved? destination graph owner {:keys [slot-id type-override-fn-id]}]
  (let [field (some-> (get-in target [:fields slot-id :name]) keyword)]
    (when (and field (or (get-in graph [:slot-map slot-id :required])
                         (= type-override-fn-id (ids/fn-id "core.refinements" :type-expression)))
               (contains? (:accepted (surface/surface-names owner graph)) field))
      (when-let [{:keys [entries markers profiles]} (public-arguments graph owner)]
        (let [selected (set (:readers (routes/supplied-reader-ownership graph owner field)))
              absent (set (:readers (routes/absent-reader-ownership graph owner)))
              bound-keys (set (keys (surface/translate-arguments entries {field (markers field)})))]
          (when (and (seq selected) (every? absent selected)
                     (every? (partial proven-reader? target approved? graph) selected)
                     (every? (partial supplied-profile? graph owner field bound-keys selected (= 1 (count markers))) profiles))
            (into #{} (map (partial destination graph)) selected)))))))


(defn- type-port-claim
  [target history original stamps list-uses occupied trace {:keys [id fn-id slot-id type-override-fn-id] :as writer}]
  (let [input (get-in target [:fns fn-id :input-type-fn-id])
        present (get-in target [:members input])
        name (get-in target [:fields slot-id :name])
        emitted (get-in target [:by-id id])]
    (when (and (uuid? input) (string? name) (uuid? type-override-fn-id)
               (= [id fn-id [] [slot-id] nil false type-override-fn-id]
                  (mapv emitted [:id :fn-id :scope-path :target-path :expression-kind :value-present :type-override-fn-id]))
               (not-any? some? (map writer [:org-id :ref-fn-id :value :resolver-fn-id :required :terminal :list-append :list-closed]))
               (not-any? #(= name (get-in target [:fields (:slot-id %) :name])) present))
      (when-let [stamp (ordinary/archived-writer-stamp stamps writer)]
        (when-let [readers (trace original fn-id writer)]
          (when (revisions/same-readers? history fn-id writer readers trace)
            (let [ports (into #{} (map (fn [{:keys [uses slot-id fn-id]}]
                                         (conj (scoped/replay-address list-uses [uses [slot-id]]) fn-id))) readers)]
              (when (every? (fn [[scope path reader]]
                              (and (= reader (get-in target [:by-id (peek scope) :ref-fn-id]))
                                   (not (occupied [fn-id scope path])))) ports)
                {:owner fn-id :writer id :stamp stamp :name name :type-port? true
                 :position (inc (reduce max -1 (keep :position present)))
                 :member {:id (ids/fn-slot-id input slot-id) :fn-id input :slot-id slot-id}
                 :reads (mapv (fn [[scope fields]]
                                {:id (migration/derived-id :archived-type-port-projection id scope fields)
                                 :fn-id fn-id :scope-path scope :target-path fields :expression-kind "projection"
                                 :value-present false :projection-scope-path [] :projection-path [slot-id]})
                              (sort ports))}))))))))


(defn- install-verified
  [source plan base trusted claims]
  (loop [claims claims]
    (let [verified (volatile! #{})
          candidate (ordinary/install-group
                      source plan claims
                      (fn [target]
                        (vreset! verified (ordinary/verified-inherited-value-owners base claims trusted target))
                        (= (into #{} (map :owner) claims) @verified)))]
      (cond
        candidate candidate
        (seq @verified) (recur (filterv (comp @verified :owner) claims))
        :else plan))))


(defn- replay-claims
  [source plan history trusted approved? site-trace writers & [initializer-proof?]]
  (if (seq writers)
    (let [target (ordinary/index-target source plan)
          destination (memoize (partial capture-destination target))
          trace (memoize (partial site-trace target approved? destination))
          claims (filterv some? (ordinary/inherited-capture-claims source target history trace writers initializer-proof?))]
      (install-verified source plan target trusted claims))
    plan))


(defn- binding-address
  [{:keys [fn-id scope-path target-path]}]
  [[fn-id scope-path] target-path])


(defn- invocation-prefix
  [bindings callee scope]
  (some (fn [index]
          (when (= callee (:ref-fn-id (bindings (nth scope index))))
            (subvec scope 0 (inc index))))
        (range (count scope))))


(defn- projected-site
  [target scope [slot-id :as path]]
  (loop [scope scope]
    (when (<= (count scope) 64)
      (if-let [relay (when (= 1 (count path)) (relay-path target (get-in target [:by-id (peek scope) :ref-fn-id]) slot-id))]
        (recur (into scope relay))
        [scope path]))))


(defn- typed-relay-groups
  ;; The callee already forwards its input to every original reader. Only
  ;; replace a caller's synthesized projections when they cover that same set.
  [target origins versions writers stamps {:keys [owner member reads]}]
  (let [field (:slot-id member)
        bindings (:by-id target)
        local (into #{} (map #(projected-site target (:scope-path %) (:target-path %))) reads)
        groups (group-by (fn [row]
                           [(:fn-id row) (invocation-prefix bindings owner (:scope-path row)) (first (:projection-path row))])
                         (filter #(and (= ["projection" []] (mapv % [:expression-kind :projection-scope-path]))
                                       (= 1 (count (:projection-path %))))
                                 (vals bindings)))]
    (keep (fn [[[outer scope source-field] rows]]
            (when (and (seq scope) (not= owner outer) (not (contains? origins [[outer scope] [field]])))
              (when-let [writer (writers (ids/binding-id outer source-field))]
                (when-let [stamp (ordinary/archived-writer-stamp stamps writer)]
                  (let [ports (into #{} (map #(projected-site target (subvec (:scope-path %) (count scope)) (:target-path %))) rows)
                        derived? (fn [row]
                                   (and (= (:id row) (origins (binding-address row))
                                           (migration/derived-id :archived-ordinary-lexical-reader
                                                                 (:id writer) (:scope-path row) (:target-path row)))
                                        (= [(ordinary/projection-version stamp row)] (versions (:id row)))))]
                    (when (and (not (contains? local nil)) (= local ports) (= (count local) (count rows)) (every? derived? rows))
                      (let [new (assoc (first rows)
                                       :id (migration/derived-id :archived-typed-input-relay (:id writer) scope [field])
                                       :scope-path scope :target-path [field])]
                        {:removed rows :relay new :version (ordinary/projection-version stamp new)})))))))
          groups)))


(defn- relay-type-ports
  [source plan stamps claims]
  (let [target (ordinary/index-target source plan)
        origins (get-in plan [:mapping :binding-origins])
        versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
        writers (into {} (map (juxt :id identity)) (:binding source))
        accepted (filter (fn [{:keys [reads]}]
                           (every? #(= % (get-in target [:by-id (:id %)])) reads)) claims)
        groups (sort-by (comp :id :relay)
                        (mapcat (partial typed-relay-groups target origins versions writers stamps) accepted))
        removed (vec (mapcat :removed groups))
        removed-ids (set (map :id removed))
        relays (mapv :relay groups)
        addresses (set (map binding-address relays))]
    (if (and (seq relays) (= (count removed) (count removed-ids)) (= (count addresses) (count relays))
             (not-any? (comp addresses binding-address) (vals (:by-id target)))
             (not-any? #(get-in target [:by-id (:id %)]) relays))
      (let [candidate (-> plan
                          (update-in [:additions :input-binding] #(into (filterv (complement (comp removed-ids :id)) %) relays))
                          (update-in [:additions :input-binding-version]
                                     #(into (filterv (complement (comp removed-ids :input-binding-id)) %) (map :version) groups))
                          (update-in [:mapping :binding-origins]
                                     #(into (apply dissoc % (map binding-address removed))
                                            (map (juxt binding-address :id)) relays)))
            index (ordinary/index-target source candidate)
            storage (assoc index :bindings (:by-id index))]
        (try
          (doseq [row relays] (inputs/validate-row! storage row))
          candidate
          (catch clojure.lang.ExceptionInfo error
            (if (= :input/invalid-row (:type (ex-data error))) plan (throw error)))))
      plan)))


(defn- replay-type-ports
  [source plan {:keys [graph latest] :as history} trusted approved? writers]
  (if (seq writers)
    (let [target (ordinary/index-target source plan)
          branch (get-in source [:branch 0 :id])
          stamps {:branch branch :writers (group-by :binding-id (:binding-version source))
                  :functions (group-by :fn-id (:fn-version source))}
          lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
          uses (scoped/list-uses source (:by-id target) lists branch)
          occupied (into #{} (map (juxt :fn-id :scope-path :target-path)) (vals (:by-id target)))
          ancestor-ids (into #{} (mapcat :parent-ids) (:fn source))
          destination (memoize (partial type-port-destination target))
          trace (memoize (partial type-port-sites target approved? destination))
          claims (into [] (comp (remove (comp ancestor-ids :fn-id))
                                (keep (partial type-port-claim target history (graph latest) stamps uses occupied trace)))
                       writers)
          installed (install-verified source plan target trusted claims)]
      (if (identical? installed plan) plan (relay-type-ports source installed stamps claims)))
    plan))


(defn- replay-value-aliases
  [source plan history trusted approved? writers]
  (let [stamps {:branch (get-in source [:branch 0 :id])
                :writers (group-by :binding-id (:binding-version source))
                :functions (group-by :fn-id (:fn-version source))}]
    (form-aliases/replay source plan history trusted stamps approved? type-port-destination writers)))


(defn- pending-writers
  [plan writers]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))]
    (filterv (comp pending :id) writers)))


(defn unary-reference-claims
  "Describe archived reference writers and their direct or unary callback readers."
  [source target history writers]
  (let [destination (memoize (partial capture-destination target))
        trace (memoize (partial reference-sites #(every? (fn [r] (<= (count (:callbacks r)) 1)) %)
                                target (ordinary/unary-capture-reader) destination))]
    (ordinary/inherited-capture-claims source target history trace writers)))


(defn replay-reference-group
  "Restore one complete set of private reference writers. Retain the original
   plan if any reader, history, destination or mounted callback is unproven."
  [source plan history trusted owner names]
  (let [rows (filterv #(and (= owner (:fn-id %)) (:ref-fn-id %)) (:binding source))
        fields (into {} (map (juxt :id :name)) (:slot source))]
    (if (and (seq rows) (= (count names) (count rows))
             (= names (into #{} (map (comp fields :slot-id)) rows))
             (= rows (pending-writers plan rows)))
      (let [candidate (replay-claims source plan history trusted (ordinary/unary-capture-reader)
                                     (partial reference-sites #(every? (fn [r] (<= (count (:callbacks r)) 1)) %))
                                     rows)]
        (if (empty? (pending-writers candidate rows)) candidate plan))
      plan)))


(defn- complete-writer-claims
  [candidates claims]
  (let [by-owner (group-by :owner (keep identity claims))]
    (into []
          (mapcat (fn [[owner claims]]
                    (when (= (set (map :writer claims)) (set (map :id (candidates owner))))
                      claims)))
          (sort-by key by-owner))))


(defn replay-private-references
  "Restore complete private reference groups wherever the original reader
   and historical checks agree. A callable's writers move together."
  [source plan history trusted]
  (let [references (filterv :ref-fn-id (:binding source))
        unresolved (into #{} (map :id) (pending-writers plan references))
        names (into {} (map (juxt :id :name)) (:slot source))
        by-owner (group-by :fn-id references)
        candidates (into {}
                         (filter (fn [[_ rows]]
                                   (and (every? (comp unresolved :id) rows)
                                        (= (count rows) (count (set (map (comp names :slot-id) rows)))))))
                         by-owner)]
    (if (seq candidates)
      (let [index (ordinary/index-target source plan)
            writers (sort-by :id (mapcat val candidates))
            complete (complete-writer-claims candidates (unary-reference-claims source index history writers))]
        (install-verified source plan index trusted complete))
      plan)))


(defn replay-remaining-private-values
  "Keep a callable's remaining private literal and reference writers together
   while retaining the original initializer and reader for each field."
  [source plan history trusted]
  (let [writers (pending-writers plan (filterv #(or (uuid? (:ref-fn-id %)) (true? (:value-present %))) (:binding source)))]
    (if (seq writers)
      (let [index (ordinary/index-target source plan)
            destination (memoize (partial capture-destination index))
            trace (memoize (partial literal-sites index (ordinary/unary-capture-reader) destination))
            references (unary-reference-claims source index history (filterv :ref-fn-id writers))
            literals (ordinary/inherited-capture-claims source index history trace (filterv :value-present writers))
            complete (complete-writer-claims (group-by :fn-id writers) (concat references literals))]
        (install-verified source plan index trusted complete))
      plan)))


(defn- refinement-value-readers
  [graph owner]
  (when (= #{:value} (:accepted (surface/surface-names owner graph)))
    (let [entries (surface/surface-entries owner graph)
          marker (Object.)
          supplied #(surface/translate-arguments entries {:value %})
          readers (set (:readers (routes/supplied-reader-ownership graph owner :value)))]
      (when (and (seq readers)
                 (every? (fn [{:keys [uses slot-id callbacks name] :as reader}]
                           (and (= :value name) (empty? callbacks)
                                (routes/archived-supplied-read? graph owner (supplied marker) slot-id marker uses reader)
                                (routes/archived-supplied-read? graph owner (supplied nil) slot-id nil uses reader)))
                         readers))
        readers))))


(defn- refinement-value-plan
  [source plan trusted stamp index lists sites]
  (let [owner (:fn-id stamp)
        [root-reader & others] (filter #(empty? (:uses %)) sites)
        from [(:slot-id root-reader)]
        nested (filter (comp seq :uses) sites)]
    (if (and (= owner (:fn-id root-reader)) (empty? others) (seq nested))
      (let [rows (mapv (fn [{:keys [uses slot-id]}]
                         (let [[scope to] (scoped/replay-address lists [uses [slot-id]])]
                           {:id (migration/derived-id :archived-refinement-value owner scope to)
                            :fn-id owner :scope-path scope :target-path to
                            :expression-kind "projection" :value-present false
                            :projection-scope-path [] :projection-path from}))
                       (sort-by :uses nested))
            candidate (reduce #(ordinary/append-archived-projection %1 index stamp %2) plan rows)]
        (if (= (count rows) (- (count (get-in candidate [:additions :input-binding]))
                               (count (get-in plan [:additions :input-binding]))))
          (try
            (let [target (ordinary/index-target source candidate)
                  {:keys [analysis]} (compile/compile-stored (view/collect-frozen owner target) owner trusted)]
              (if (= [:value] (mapv :name (get-in analysis [:public-input :root :fields]))) candidate plan))
            (catch clojure.lang.ExceptionInfo error
              (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                plan
                (throw error))))
          plan))
      plan)))


(defn replay-refinement-values
  "Keep one original value for the refinement test, return and error data."
  [source plan {:keys [graph latest cuts births]} trusted]
  (let [parent (ids/fn-id "core.refinements" :_refinement-narrow)
        owners (filter #(= [parent] (:parent-ids %)) (:fn source))
        versions (group-by :fn-id (:fn-version source))
        branch (get-in source [:branch 0 :id])
        original-lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))]
    (reduce (fn [current {owner :id}]
              (let [[stamp & later] (versions owner)
                    birth (births owner)]
                (if (and birth stamp (empty? later) (nil? (:deleted-at stamp))
                         (= branch (:branch-id stamp)) (= birth (:change-revision stamp)))
                  (let [sites (refinement-value-readers (graph latest) owner)]
                    (if (and sites (every? #(= sites (refinement-value-readers (graph %) owner)) (subseq cuts >= birth < latest)))
                      (let [index (ordinary/index-target source current)
                            lists (scoped/list-uses source (:by-id index) original-lists branch)]
                        (refinement-value-plan source current trusted stamp index lists sites))
                      current))
                  current)))
            plan owners)))


(defn- empty-input-sites
  [index approved? graph owner field]
  (when-let [{:keys [entries markers profiles]} (public-arguments graph owner)]
    (when (contains? markers field)
      (let [readers (set (:readers (routes/supplied-reader-ownership graph owner field)))
            source-keys (set (keys (surface/translate-arguments entries {field (markers field)})))
            absent (set (:readers (routes/absent-reader-ownership graph owner)))]
        (when (and (seq readers) (every? absent readers)
                   (every? (partial proven-reader? index approved? graph) readers)
                   (every? (partial supplied-profile? graph owner field source-keys readers (= 1 (count markers))) profiles))
          readers)))))


(defn- empty-input-claim
  [index {:keys [graph latest cuts]} stamps list-uses approved? {:keys [id fn-id slot-id] :as writer}]
  (let [field (get-in index [:fields slot-id :name])
        record (get-in index [:fns fn-id :input-type-fn-id])
        stamp (ordinary/archived-writer-stamp stamps writer)
        latest-graph (graph latest)
        emitted (get-in index [:by-id id])]
    (when (and stamp field record (empty? (get-in latest-graph [:children-by-fn fn-id]))
               (= [fn-id [] [slot-id] nil false]
                  (mapv emitted [:fn-id :scope-path :target-path :expression-kind :value-present])))
      (let [observe #(empty-input-sites index approved? (graph %) fn-id (keyword field))
            readers (observe latest)]
        (when (and readers (every? #(= readers (observe %)) (subseq cuts >= (:change-revision stamp) < latest)))
          {:owner fn-id :writer id :stamp stamp :name field
           :inputs (:accepted (surface/surface-names fn-id latest-graph))
           :member {:id (ids/fn-slot-id record slot-id) :fn-id record :slot-id slot-id}
           :position (inc (reduce max -1 (keep :position (get-in index [:members record]))))
           :reads (mapv (fn [{:keys [uses] destination :slot-id}]
                          (let [[scope path] (scoped/replay-address list-uses [uses [destination]])]
                            {:id (migration/derived-id :archived-empty-input-use id scope path) :fn-id fn-id
                             :scope-path scope :target-path path :expression-kind "projection" :value-present false
                             :projection-scope-path [] :projection-path [slot-id]}))
                        (sort-by :uses readers))})))))


(defn- checked-empty-inputs?
  [source candidate trusted [{:keys [owner inputs]} :as claims]]
  (try
    (let [index (ordinary/index-target source candidate)
          {:keys [analysis]} (compile/analyze-stored (view/collect-frozen owner index) owner trusted)]
      (and (= :checked (:status analysis))
           (= inputs (into #{} (map :name) (get-in analysis [:public-input :root :fields])))
           (every? (fn [{:keys [member name reads]}]
                     (let [origin [[owner []] [(:slot-id member)]]]
                       (and (= origin (get-in analysis [:public-input :routes [(keyword name)] :address]))
                            (every? (fn [{:keys [id scope-path target-path]}]
                                      (let [bound (get-in analysis [:scopes scope-path :bindings [[owner scope-path] target-path]])]
                                        (= [id origin] [(:binding-id bound) (get-in bound [:reference :source])])))
                                    reads))))
                   claims)))
    (catch clojure.lang.ExceptionInfo error
      (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
        false
        (throw error)))))


(defn replay-empty-inputs
  "Keep empty archived bindings that declared a named input. Existing scoped
   readers relay through that input once its original physical paths are proved."
  [source plan history trusted]
  (let [empty-binding? (fn [row]
                         (and (false? (:value-present row))
                              (not-any? some? (map row [:org-id :ref-fn-id :value :type-override-fn-id :required
                                                        :terminal :resolver-fn-id :list-append :list-closed]))))
        writers (pending-writers plan (filterv empty-binding? (:binding source)))]
    (if (seq writers)
      (let [index (ordinary/index-target source plan)
            branch (get-in source [:branch 0 :id])
            stamps {:branch branch :writers (group-by :binding-id (:binding-version source))
                    :functions (group-by :fn-id (:fn-version source))}
            lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
            uses (scoped/list-uses source (:by-id index) lists branch)
            claim (partial empty-input-claim index history stamps uses (ordinary/unary-capture-reader))
            claims (complete-writer-claims (group-by :fn-id writers) (map claim writers))]
        (reduce (fn [current [_ group]]
                  (if-let [declared (ordinary/install-group source current group (constantly true))]
                    (let [candidate (relay-type-ports source declared stamps group)]
                      (if (checked-empty-inputs? source candidate trusted group) candidate current))
                    current))
                plan (sort-by key (group-by :owner claims))))
      plan)))


(defn- renamed-list-readers
  [target approved? input-alias graph owner {:keys [slot-id]}]
  (let [field (keyword (:name input-alias))
        old-field (keyword (get-in target [:fields slot-id :name]))
        entries (surface/surface-entries owner graph)]
    (when (and (not= field old-field)
               (= [field] (into [] (comp (filter #(= slot-id (:slot-id %))) (map :ext-name)) entries))
               (not-any? #(= old-field (:ext-name %)) entries)
               (= (:id input-alias) (lookups/effective-reader-slot-id owner slot-id graph)))
      (when-let [{:keys [markers profiles]} (public-arguments graph owner)]
        (let [bound-keys (set (keys (surface/translate-arguments entries {field (markers field)})))
              readers (fn [[args translated]]
                        (let [trace (routes/forwarding-origin-index graph owner translated)
                              supplied (find args field)
                              local? (fn [{:keys [reader]}] (= slot-id (:slot-id reader)))
                              comes-from? (fn [{:keys [origin]}]
                                            (and supplied (= :supplied (:kind origin)) (bound-keys (:input-key origin))
                                                 (identical? (val supplied) (:value origin))))
                              selected (filter local? (:reads trace))]
                          (when (and (:complete? trace) (seq selected)
                                     (if supplied
                                       (= (set selected) (into #{} (filter comes-from?) (:reads trace)))
                                       (every? #(= :absent (get-in % [:origin :kind])) selected)))
                            (into #{} (map :reader) selected))))
              [selected & others] (map readers profiles)]
          (when (and (seq selected) (every? #{selected} others)
                     (every? #(and (:item-id %) (proven-reader? target approved? graph %)) selected))
            selected))))))


(defn- checked-renamed-policy?
  [source plan trusted owner id input-alias rows]
  (let [index (ordinary/index-target source plan)
        storage (assoc index :bindings (:by-id index))]
    (try
      (doseq [row (conj rows (get-in index [:by-id id]))] (inputs/validate-row! storage row))
      (let [{:keys [analysis]} (compile/analyze-stored (view/collect-frozen owner index) owner trusted)
            policy (get-in analysis [:scopes [] :metadata-proofs id])]
        (and (= :checked (:status analysis))
             (= [id [[owner []] [(:id input-alias)]] :accepted (:type-fn-id input-alias)]
                (mapv policy [:binding-id :address :type-policy :type-override-fn-id]))
             (every? (fn [{:keys [id scope-path target-path]}]
                       (= id (get-in analysis [:scopes scope-path :bindings [[owner scope-path] target-path] :binding-id])))
                     rows)))
      (catch clojure.lang.ExceptionInfo error
        (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
          (throw error))))))


(defn- replay-renamed-type-ports
  [source plan {:keys [graph latest] :as history} trusted approved? writers]
  (let [branch (get-in source [:branch 0 :id])
        stamps {:branch branch :writers (group-by :binding-id (:binding-version source))
                :functions (group-by :fn-id (:fn-version source))}
        original (graph latest)
        lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
        inherited (set (mapcat :parent-ids (:fn source)))
        type-id (ids/fn-id "core.refinements" :type-expression)]
    (reduce
      (fn [current {:keys [id fn-id slot-id type-override-fn-id] :as writer}]
        (if (and (= type-id type-override-fn-id) (not (inherited fn-id))
                 (not-any? some? (map writer [:org-id :ref-fn-id :resolver-fn-id :required :terminal :list-append :list-closed])))
          (let [{:keys [fns fields members by-id] :as target} (ordinary/index-target source current)
                input (get-in fns [fn-id :input-type-fn-id])
                [input-alias & duplicates] (filter #(= slot-id (:source-slot-id %))
                                                   (map (comp fields :slot-id) (members input)))
                row (by-id id)
                stamp (ordinary/archived-writer-stamp stamps writer)]
            (if (and stamp input-alias (empty? duplicates) (= type-id (:type-fn-id input-alias)) (false? (:required input-alias))
                     (= [fn-id [] [slot-id] nil false type-id]
                        (mapv row [:fn-id :scope-path :target-path :expression-kind :value-present :type-override-fn-id])))
              (let [trace (partial renamed-list-readers target approved? input-alias)
                    readers (trace original fn-id writer)]
                (if (and (seq readers) (revisions/same-readers? history fn-id writer readers trace))
                  (let [uses (scoped/list-uses source by-id lists branch)
                        ports (into #{} (map #(scoped/replay-address uses [(:uses %) [slot-id]])) readers)
                        rows (mapv (fn [[scope path]]
                                     {:id (migration/derived-id :archived-form-typed-alias-reader id scope path)
                                      :fn-id fn-id :scope-path scope :target-path path :expression-kind "projection"
                                      :projection-scope-path [] :projection-path [(:id input-alias)] :value-present false}) (sort ports))
                        candidate (form-aliases/install current target row (:id input-alias) stamp {:input-binding rows})]
                    (if (and candidate (checked-renamed-policy? source candidate trusted fn-id id input-alias rows))
                      candidate
                      current))
                  current))
              current))
          current))
      plan writers)))


(defn- nullable-list-field
  [source target graph trusted {:keys [fn-id slot-id ref-fn-id id] :as writer}]
  (let [field (get-in target [:fields slot-id])
        text-id (ids/primitive-fn-id :text)
        name-id (ids/fn-id "core.strings" :name)
        nullable-id (ids/fn-id "core.refinements" :nullable-text)
        signature (get-in trusted [name-id :signature])
        [member & others] (filter #(= slot-id (:slot-id %)) (:fn-slot source))
        effective (get-in graph [:binding-by-fn-slot [fn-id slot-id]])]
    (when (and field signature member
               (= [text-id false nil nil] (mapv field [:type-fn-id :required :source-slot-id :org-id]))
               (= [name-id "core.strings" :name '{:value a} [:union :null :text] #{}]
                  (mapv signature [:fn-id :namespace :name :args :return :effects]))
               (= name-id (:id (lookups/root-fn ref-fn-id (:fn-map graph) graph)))
               (= [id] (mapv :id (filter #(= slot-id (:slot-id %)) (:binding source))))
               (= [id] (mapv :binding-id (filter #(= slot-id (:slot-id %)) (:binding-version source))))
               (not-any? #(= slot-id (:source-slot-id %)) (:slot source))
               (not-any? some? (map writer [:org-id :type-override-fn-id :resolver-fn-id :required :terminal]))
               (empty? others)
               (= [(:id member)] (mapv :fn-slot-id (filter #(= slot-id (:slot-id %)) (:fn-slot-version source)))))
      (let [readers (original-readers writer (routes/reference-reader-index graph fn-id effective {}))
            readers-of-slot (filter #(= slot-id (:slot-id %)) readers)]
        (when (and (seq readers-of-slot)
                   (every? #(= (:fn-id member) (:fn-id %)) readers-of-slot)
                   (every? #(and (:item-id %) (empty? (:callbacks %))
                                 (ordinary/exact-list-reader? target graph %)) readers))
          (assoc field :type-fn-id nullable-id))))))


(defn- replay-nullable-list-fields
  [source plan history trusted approved? writers]
  (let [target (ordinary/index-target source plan)
        graph ((:graph history) (:latest history))]
    (reduce (fn [current writer]
              (if-let [field (nullable-list-field source target graph trusted writer)]
                (let [corrected (update-in current [:changes :slot] (fnil conj []) field)
                      peers (filterv #(= (:fn-id writer) (:fn-id %)) (pending-writers current writers))
                      candidate (replay-claims source corrected history trusted approved?
                                               (partial reference-sites (partial some :item-id)) peers)]
                  (if (seq (pending-writers candidate [writer])) current candidate))
                current))
            plan writers)))


(defn- ordinary-sites?
  [readers]
  (every? #(and (nil? (:item-id %)) (empty? (:callbacks %))) readers))


(defn- encoder-reads?
  [input-alias graph owner _]
  (let [name (keyword (:name input-alias))
        field (:id input-alias)
        entries (surface/surface-entries owner graph)
        reader {:fn-id owner :slot-id field :name name :callbacks [] :uses []}
        marker (Object.)]
    (and (= [{:ext-name name :slot-id field}] entries)
         (every? (fn [[args origin]]
                   (let [{:keys [complete? reads]} (routes/forwarding-origin-index graph owner (surface/translate-arguments entries args))]
                     (and complete? (= [{:origin origin :reader reader}] (mapv #(select-keys % [:origin :reader]) reads)))))
                 [[{} {:kind :absent}]
                  [{name nil} {:kind :supplied :input-key field :value nil}]
                  [{name marker} {:kind :supplied :input-key field :value marker}]]))))


(defn- replay-encoder-aliases
  [source plan {:keys [graph] :as history} trusted]
  (if-not graph
    plan
    (let [target (ordinary/index-target source plan)
          encoder (ids/fn-id "core.system" :to-json-string)
          data (ids/slot-id encoder :data)
          type-id (ids/fn-id "core.refinements" :type-expression)
          ns-label (get-in target [:fns (ids/fn-id "app.forms" :value-form) :namespace-id])
          stamps {:branch (get-in source [:branch 0 :id])
                  :writers (group-by :binding-id (:binding-version source))
                  :functions (group-by :fn-id (:fn-version source))}]
      (reduce
        (fn [current {:keys [fn-id id slot-id type-override-fn-id] :as original}]
          (let [owner (get-in target [:fns fn-id])
                row (get-in target [:by-id id])]
            (if (and (uuid? ns-label) (= ns-label (:namespace-id owner)) (nil? (:org-id owner))
                     (= [encoder] (:parent-ids owner)) (= data slot-id) (= type-id type-override-fn-id)
                     (= [fn-id [] [data] nil false type-id]
                        ((juxt :fn-id :scope-path :target-path :expression-kind :value-present :type-override-fn-id) row))
                     (not-any? some? (map row [:required :terminal :resolver-fn-id :public-name])))
              (let [fields (map (comp (:fields target) :slot-id) (get-in target [:members (:input-type-fn-id owner)]))
                    [input-alias & others] (filter #(= data (:source-slot-id %)) fields)
                    history-rows (filterv #(= id (:input-binding-id %)) (get-in current [:additions :input-binding-version]))
                    original-stamp (ordinary/archived-writer-stamp stamps original)
                    trace (partial encoder-reads? input-alias)]
                (if (and input-alias (empty? others) (= type-id (:type-fn-id input-alias)) (false? (:required input-alias))
                         original-stamp (= [row] (filterv #(= id (:id %)) (get-in current [:additions :input-binding])))
                         (= 1 (count history-rows)) (= [data] (:target-path (first history-rows)))
                         (revisions/same-readers? history fn-id original true trace))
                  (let [projection {:expression-kind "projection" :projection-scope-path [] :projection-path [(:id input-alias)]}
                        revise (fn [entity-id rows] (mapv #(cond-> % (= id (entity-id %)) (merge projection)) rows))
                        candidate (-> current
                                      (update-in [:additions :input-binding] (partial revise :id))
                                      (update-in [:additions :input-binding-version] (partial revise :input-binding-id)))
                        indexed (ordinary/index-target source candidate)]
                    (try
                      (inputs/validate-row! (assoc indexed :bindings (:by-id indexed)) (get-in indexed [:by-id id]))
                      (let [{:keys [analysis]} (compile/analyze-stored (view/collect-frozen fn-id indexed) fn-id trusted)
                            fields (mapv (juxt :name :required) (get-in analysis [:public-input :root :fields]))]
                        (if (and (= :checked (:status analysis)) (= [[(keyword (:name input-alias)) false]] fields))
                          candidate
                          current))
                      (catch clojure.lang.ExceptionInfo error
                        (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type ns-label))
                          current
                          (throw error)))))
                  current))
              current)))
        plan (:binding source)))))


(defn- replay-render-state
  [source plan {:keys [graph latest] :as history}]
  (if-not graph
    plan
    (let [target (ordinary/index-target source plan)
          original (graph latest)
          stamps {:branch (get-in source [:branch 0 :id])
                  :writers (group-by :binding-id (:binding-version source))
                  :functions (group-by :fn-id (:fn-version source))}
          bindings (into {} (map (juxt :id identity)) (:binding source))
          list-uses (scoped/list-uses source (:by-id target)
                                      (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                      (:branch stamps))
          trace (fn [original owner writer]
                  (when-let [{:keys [profiles]} (public-arguments original owner)]
                    (let [readers (mapv (fn [[_ args]]
                                          (original-readers writer (routes/reference-reader-index original owner writer args)))
                                        profiles)
                          [reference] readers
                          reader (first reference)]
                      (when (and (= 1 (count reference)) (:item-id reader) (empty? (:callbacks reader))
                                 (proven-reader? target (constantly true) original reader)
                                 (every? #{reference} readers))
                        reference))))
          form (partial ids/fn-id "app.forms")]
      (reduce
        (fn [current [owner-name port producer-name]]
          (let [owner (form owner-name)
                [stored & others] (filter #(and (= [] (:scope-path %)) (= 1 (count (:target-path %)))
                                                (= "ref" (:expression-kind %))
                                                (= (form producer-name) (:ref-fn-id %))
                                                (= (name port) (get-in target [:fields (first (:target-path %)) :name])))
                                          (get-in target [:bindings owner]))
                id (:id stored)
                field (first (:target-path stored))
                writer (bindings id)
                effective (get-in original [:binding-by-fn-slot [owner field]])]
            (if (and writer effective (empty? others) (= id (:id effective))
                     (= (:ref-fn-id stored) (:ref-fn-id writer))
                     (not (contains? (:accepted (surface/surface-names owner original)) port)))
              (let [stamp (ordinary/archived-writer-stamp stamps writer)
                    readers (trace original owner effective)
                    {:keys [uses slot-id fn-id] :as reader} (first readers)
                    [scope path] (when reader (scoped/replay-address list-uses [uses [slot-id]]))
                    row {:id (migration/derived-id :archived-form-render-input id slot-id)
                         :fn-id owner :scope-path scope :target-path path :expression-kind "projection"
                         :projection-scope-path [] :projection-path [field] :value-present false}]
                (if (and stamp reader (seq scope) (= port (:name reader))
                         (= fn-id (get-in target [:by-id (peek scope) :ref-fn-id]))
                         (not (get-in target [:by-id (:id row)]))
                         (revisions/same-readers? history owner writer readers trace)
                         (every? (fn [child]
                                   (and (= id (:id (lookups/closest-binding-for-slot child field original)))
                                        (revisions/same-readers? history child writer readers trace)))
                                 (keep (fn [{:keys [id]}]
                                         (when (some #{owner} (rest (lookups/inheritance-chain* id original))) id))
                                       (:fn source))))
                  (ordinary/append-archived-projection current target stamp row)
                  current))
              current)))
        plan [[:build-value-form :form :_build-value-form-descriptor]
              [:_value-form-control :current-value :_value-form-current]]))))


(defn- replay-descriptor-port
  [source plan {:keys [graph latest] :as history}]
  (if-not graph
    plan
    (let [target (ordinary/index-target source plan)
          original (graph latest)
          form (partial ids/fn-id "app.forms")
          owner (form :_value-form-control)
          descriptor (form :_build-value-form-descriptor)
          [template & other-templates] (filter #(and (= [] (:scope-path %)) (= descriptor (:ref-fn-id %)))
                                               (get-in target [:bindings (form :build-value-form)]))
          [writer & other-writers] (filter #(and (= [] (:scope-path %)) (= (form :_value-form-eff-type) (:ref-fn-id %)))
                                           (get-in target [:bindings owner]))
          scope [(:id template)]
          [field] (:target-path writer)
          port (get-in target [:fields field :source-slot-id])
          type-id (ids/fn-id "core.refinements" :type-expression)
          metadata (get-in target [:by-id (ids/binding-id descriptor port)])
          readers (filterv #(and (= (:id template) (first (:scope-path %)))
                                 (nil? (:expression-kind %))
                                 (= [] (:projection-scope-path %)) (= [field] (:projection-path %)))
                           (get-in target [:bindings owner]))
          [reader] readers
          row {:id (migration/derived-id :archived-form-type-default (:id writer) (:id template))
               :fn-id owner :scope-path scope :target-path [port] :expression-kind "projection"
               :projection-scope-path [] :projection-path [field] :value-present false}
          effective (get-in original [:binding-by-fn-slot [owner field]])]
      (if (and template writer (empty? other-templates) (empty? other-writers) (= 1 (count readers))
               (= [descriptor [] [port] nil type-id]
                  ((juxt :fn-id :scope-path :target-path :expression-kind :type-override-fn-id) metadata))
               (= ["eff-type" type-id] ((juxt :name :type-fn-id) (get-in target [:fields field])))
               (= ["type-expr" type-id] ((juxt :name :type-fn-id) (get-in target [:fields port])))
               (= (:id writer) (:id effective))
               (not (get-in target [:by-id (:id row)])))
        (let [raw (some #(when (= (:id writer) (:id %)) %) (:binding source))
              stamps {:branch (get-in source [:branch 0 :id])
                      :writers (group-by :binding-id (:binding-version source))
                      :functions (group-by :fn-id (:fn-version source))}
              stamp (when raw (ordinary/archived-writer-stamp stamps raw))
              trace (partial reference-sites #(and (= 1 (count %)) (every? :item-id %)) target
                             (fn [_ site] (empty? (:callbacks site))) (fn [_ site] site))
              observed (trace original owner effective)
              [site & more] (seq observed)]
          (if (and stamp site (empty? more) (::ordinary/default-source? site)
                   (= :type-expr (:name site)) (= (:target-path reader) [(:slot-id site)])
                   (revisions/same-readers? history owner raw observed trace))
            (ordinary/append-archived-projection plan target stamp row)
            plan))
        plan))))


(defn- replay-pass
  [source plan {:keys [graph] :as history} trusted phase]
  (if graph
    (let [target (ordinary/index-target source plan)
          type-ports? (not= :values phase)
          required? (= :required-types phase)
          route (ids/fn-id "app.routes" :api-value-form)
          reachable (when (get-in target [:fns route])
                      (try
                        (:fns (view/collect-frozen route target))
                        (catch clojure.lang.ExceptionInfo error
                          (when-not (= "input" (some-> error ex-data :type namespace)) (throw error)))))
          unresolved (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
          form-namespace (get-in target [:fns (ids/fn-id "app.forms" :value-form) :namespace-id])
          writers (filterv #(and (unresolved (:id %))
                                 (if type-ports?
                                   (and (nil? (:ref-fn-id %)) (false? (:value-present %)) (uuid? (:type-override-fn-id %))
                                        (if (= :aliases phase)
                                          (= (ids/primitive-fn-id :any) (:type-override-fn-id %))
                                          (= required? (get-in target [:fields (:slot-id %) :required]))))
                                   (or (uuid? (:ref-fn-id %)) (true? (:value-present %))))
                                 (= form-namespace (get-in reachable [(:fn-id %) :namespace-id]))
                                 (contains? reachable (:fn-id %))) (:binding source))]
      (if (and (uuid? form-namespace) (seq writers))
        (let [approved? (ordinary/unary-capture-reader)]
          (case phase
            :aliases (replay-value-aliases source plan history trusted approved? writers)
            :required-types (replay-type-ports source plan history trusted approved? writers)
            :optional-types (let [typed (replay-type-ports source plan history trusted approved? writers)
                                  renamed (replay-renamed-type-ports source typed history trusted approved? (pending-writers typed writers))]
                              (if (= typed renamed)
                                typed
                                (positional/replay source renamed history trusted [(ids/fn-id "app.forms" :_descriptor-union)])))
            (let [references (filterv (comp uuid? :ref-fn-id) writers)
                  destination (memoize (partial capture-destination target))
                  trace (memoize (partial reference-sites (partial some :item-id) target approved? destination))
                  claims (filterv some? (ordinary/inherited-capture-claims source target history trace references))
                  list-plan (install-verified source plan target trusted claims)
                  alias-plan (replay-claims source list-plan history trusted approved? restored-alias-sites
                                            (pending-writers list-plan references))
                  alias-target (ordinary/index-target source alias-plan)
                  callback-claims (filterv some? (ordinary/inherited-unary-capture-claims
                                                   source alias-target history (pending-writers alias-plan references)
                                                   approved? (memoize (partial capture-destination alias-target))))
                  callback-plan (install-verified source alias-plan alias-target trusted callback-claims)
                  literals (replay-claims source callback-plan history trusted approved? literal-sites
                                          (filterv (comp true? :value-present) writers))
                  initialized (replay-claims source literals history trusted approved? initializer-sites
                                             (pending-writers literals references) true)
                  nullable (replay-nullable-list-fields source initialized history trusted approved?
                                                        (pending-writers initialized references))
                  records (form-records/replay source nullable history trusted (pending-writers nullable references)
                                               approved? capture-destination)]
              (replay-claims source records history trusted approved? (partial reference-sites ordinary-sites?)
                             (pending-writers records references)))))
        plan))
    plan))


(defn replay
  "Restore proven list and unary callback captures in the mounted value form.
   A site that accepts a supplied value keeps its original deferred default.
   Each productive pass clears unresolved writers and can expose the next
   independent group to the usual type checker."
  [source plan history trusted]
  (loop [current plan]
    (let [candidate (or (some (fn [phase]
                                (let [updated (replay-pass source current history trusted phase)]
                                  (when-not (= current updated) updated)))
                              [:values :required-types :optional-types :aliases])
                        current)]
      (if (identical? current candidate)
        (let [encoded (replay-encoder-aliases source current history trusted)
              branch (form-aliases/replay-branch-value source encoded history)
              rendering (replay-render-state source branch history)]
          (replay-descriptor-port source rendering history))
        (recur candidate)))))
