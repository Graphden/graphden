(ns graphden.input.offline-html-page
  "Replay the original positional reads of HTML normalization callbacks."
  (:require
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.list-builder :as builder]
    [graphden.input.migration :as migration]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-callback-cells :as cells]
    [graphden.input.source-callback-instances :as instances]
    [graphden.input.source-callback-readers :as readers]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.types.check :as check]
    [graphden.types.field-receipt :as receipt]))


(def ^:private normalize-owner (ids/fn-id "web.html" :hiccup-normalize))


(def ^:private allocations
  (for [[caller package native port callback]
        [[:hiccup-normalize "core.collections" :postwalk :f :_hiccup-normalize-node]
         [:_raw-tag-children "core.hof" :map :func :_raw-wrap-child]
         [:_normalized-attrs "core.collections" :update-keys :f :_hiccup-normalize-attr-key]]
        :let [owner (ids/fn-id "web.html" caller)
              slot (ids/slot-id (ids/fn-id package native) port)]]
    {:id (ids/binding-id owner slot) :fn-id owner :slot-id slot :ref-fn-id (ids/fn-id "web.html" callback)}))


(defn- positional-reads
  [graph owner writer]
  (let [[edge & others] (filter #(= (:slot-id writer) (:slot-id %)) (bindings/collect-bindings owner graph))]
    (when (and edge (empty? others) (= writer (::bindings/origin (meta edge)))
               (= :ref (:kind edge)) (:is-fn edge) (not (:produces-callable? edge)))
      (let [{:keys [parameter readers]} (routes/unary-positional-readers graph owner edge)
            sites (mapv #(select-keys % [:fn-id :uses :slot-id :name]) readers)]
        (when (and (simple-keyword? parameter) (seq sites)
                   (every? #(and (= parameter (:name %)) (empty? (:callbacks %))) readers)
                   (= (count sites) (count (set sites))))
          (set sites))))))


(defn- allocation-stamp
  [source root writer]
  (let [[stamp & other] (filter #(= (:id writer) (:binding-id %)) (:binding-version source))
        fields [:fn-id :slot-id :ref-fn-id :value-present :value :resolver-fn-id :type-override-fn-id
                :required :terminal :list-closed :list-append]]
    (when (and stamp (empty? other) (= root (:branch-id stamp)) (nil? (:deleted-at stamp))
               (uuid? (:id stamp)) (uuid? (:change-id stamp)) (:created-at stamp)
               (pos-int? (:change-revision stamp)) (= (mapv writer fields) (mapv stamp fields)))
      stamp)))


(defn- address
  [{:keys [fn-id scope-path target-path]}]
  [[fn-id scope-path] target-path])


(defn positional-receipt
  "Keep one original unary parameter and its unchanged physical readers."
  [source history original root list-uses spec]
  (let [{:keys [fn-id id slot-id ref-fn-id]} spec
        writer (get-in original [:binding-by-fn-slot [fn-id slot-id]])]
    (when (and (= spec (select-keys writer (keys spec))) (nil? (:org-id writer)))
      (when-let [stamp (allocation-stamp source root writer)]
        (let [sites (positional-reads original fn-id writer)
              [primary & others] (filter #(empty? (:uses %)) sites)
              target (fn [{:keys [uses slot-id]}]
                       (let [[path field] (scoped/replay-address list-uses [uses [slot-id]])]
                         [[fn-id (into [id] path)] field]))]
          (when (and primary (empty? others) (= ref-fn-id (:fn-id primary)) (< 1 (count sites))
                     (revisions/same-readers? history fn-id writer sites positional-reads))
            {:writer writer :stamp stamp :primary (target primary) :primary-field (get-in original [:slot-map (:slot-id primary)])
             :targets (into #{} (map target) (disj sites primary))
             :readers (into {} (map (juxt target :fn-id)) sites)}))))))


(defn- checked-rows
  [context prepared trusted {:keys [writer primary targets readers]}]
  (let [owner (:fn-id writer)
        {:keys [analysis implementations]} (compile/analyze-stored context owner trusted)
        options {:implementations implementations :check-expression check/check-input-binding
                 :infer-signature check/infer-input-signature}
        closure (get-in analysis [:closures [[owner []] [(:slot-id writer)]]])]
    (when (and (= :checked (:status analysis))
               (every? (fn [[[[root path] _] reader]]
                         (and (= owner root) (= reader (get-in analysis [:scopes path :fn-id])))) readers)
               (= [primary] (mapv :target (:call-sites closure)))
               (= (count targets) (count (:external-captures closure)))
               (= targets (set (map :target (:external-captures closure)))))
      (let [checked (cells/install {:context context :options options} prepared (update-vals trusted :signature) #{owner})
            rows (:positional-projections checked)]
        (when (and (= (count targets) (count rows)) (= targets (set (map address rows)))
                   (every? #(and (= "projection" (:expression-kind %)) (nil? (:type-override-fn-id %))
                                 (= primary [[owner (:projection-scope-path %)] (:projection-path %)])) rows))
          (compile/compile-stored (:context checked) owner trusted)
          rows)))))


(defn- postwalk-rows
  [context prepared trusted {:keys [primary primary-field writer readers targets fragments]}]
  (let [roots (update-vals trusted :signature)
        owner (:fn-id writer)
        call (get-in context [:bindings (:id writer)])
        field (first (second primary))
        stored (get-in context [:fields field])
        {:keys [analysis implementations]} (compile/analyze-stored context owner trusted)
        context (assoc context :source-list-fragments fragments)
        match (readers/correspondence prepared roots context analysis call)]
    (when (and (= normalize-owner owner) (map? stored) (nil? (:org-id stored)) (nil? (:org-id primary-field))
               (= (dissoc primary-field :kind :org-id) (dissoc stored :kind :org-id))
               (= :value (:parameter match)) (= primary (get-in match [:primary :target]))
               (= (conj targets primary) (:targets match))
               (every? (fn [[[[root path] _] reader]]
                         (and (= owner root) (= reader (get-in analysis [:scopes path :fn-id])))) readers))
      ;; The parser tags its slot rows. The stored view carries the optional org column.
      (let [original (assoc-in context [:fields field] (assoc (dissoc stored :org-id) :kind :slot))
            evidence (instances/instance prepared roots original analysis call :f match)]
        (when evidence
          (let [options {:implementations implementations :check-expression check/check-input-binding
                         :infer-signature check/infer-input-signature}
                checked (cells/install {:context original :options options} prepared roots #{owner})
                rows (:positional-projections checked)
                writes (remove #{(:row evidence)} rows)]
            (when (and (= (inc (count targets)) (count rows)) (some #{(:row evidence)} rows)
                       (= targets (set (map address writes)))
                       (every? #(and (= "projection" (:expression-kind %)) (nil? (:type-override-fn-id %))
                                     (= primary [[owner (:projection-scope-path %)] (:projection-path %)])) writes))
              {:rows rows :instance evidence})))))))


(defn install-projections
  "Append checked projection rows with the original writer's version stamps."
  [plan target rows stamps]
  (let [versions (for [row rows stamp stamps]
                   (assoc (merge (dissoc row :kind :org-id)
                                 (select-keys stamp [:branch-id :change-id :change-revision :created-at :author-id :author-label]))
                          :input-binding-id (:id row)
                          :id (migration/derived-id :forwarded-input-version (:id row) (:id stamp))))
        stored-ids (into (set (map :id (:input-binding target))) (map :id) (:input-binding-version target))
        versioned (set (map :input-binding-id (:input-binding-version target)))
        origins (get-in plan [:mapping :binding-origins])]
    (if (or (some #(stored-ids (:id %)) (concat rows versions)) (some #(versioned (:id %)) rows)
            (some #(contains? origins (address %)) rows))
      plan
      (-> plan
          (update-in [:additions :input-binding] into (map #(dissoc % :kind) rows))
          (update-in [:additions :input-binding-version] into versions)
          (update-in [:mapping :binding-origins] into (map (juxt address :id)) rows)))))


(defn- try-proof
  [f]
  (try (f)
       (catch clojure.lang.ExceptionInfo error
         (when-not (contains? #{"input" "compile" "types" "graphden.input.source-env-routes"}
                              (some-> error ex-data :type namespace))
           (throw error)))))


(def ^:private page (ids/fn-id "web.html" :html-page))


(defn- list-operand
  [graph name {:keys [fn-id item-owner item-id item-position list-slot-id]}]
  (let [[callee port position] (if (#{:head :scripts} name) [:concat :colls 1] [:list :items 0])
        base (ids/fn-id "core.collections" callee)
        writer (get-in graph [:binding-by-fn-slot [item-owner list-slot-id]])
        item (get-in graph [:items-by-binding (:id writer) item-position])]
    (when (and (= base (:id (lookups/root-fn fn-id (:fn-map graph) graph)))
               (= item-owner fn-id) (= list-slot-id (ids/slot-id base port))
               (= (:id writer) (ids/binding-id item-owner list-slot-id))
               (:list-append writer) (not (:value-present writer))
               (= item-id (:id item)) (= position (:position item) item-position)
               (= name (get-in item [:value :as])) (nil? (:ref-fn-id item)) (not (:literal item)))
      {:writer (:id writer) :base base :slot list-slot-id :position position :item item-id})))


(defn- option-sites
  [graph]
  (let [body-owner (ids/fn-id "web.html" :_html-body-children-head)
        body (ids/slot-id body-owner :body)
        aliases (into {:body body} (for [name [:title :head :scripts]] [name (ids/slot-id page name)]))
        operands (assoc (update-vals aliases #(get-in graph [:slot-map % :source-slot-id])) :body body)
        entries (surface/surface-entries page graph)
        markers (update-vals aliases (fn [_] (Object.)))
        observe (fn [args]
                  (let [trace (routes/forwarding-origin-index graph page (surface/translate-arguments entries args))]
                    (when (:complete? trace)
                      (group-by (comp :slot-id :reader) (:reads trace)))))
        present (observe markers)
        nils (observe (zipmap (keys aliases) (repeat nil)))
        absent (observe {})]
    (when (and (every? uuid? (vals operands))
               (every? (fn [[key field]]
                         (let [owner (if (= key :body) body-owner page)]
                           (and (= (name key) (get-in graph [:slot-map field :name]))
                                (= 1 (count (filter #(= field (:slot-id %)) (get-in graph [:fn-slots-by-fn owner])))))))
                       aliases))
      (into {} (keep (fn [[name operand]]
                       (let [[one & more] (get present operand) [explicit & other] (get nils operand) [omitted & extra] (get absent operand)
                             reader (:reader one)
                             operand-evidence (list-operand graph name reader)]
                         (when (and operand-evidence (= reader (:reader explicit) (:reader omitted))
                                    (not (or more other extra)) (= name (:name reader))
                                    (uuid? (:item-id reader)) (empty? (:callbacks reader))
                                    (= [:supplied :supplied :absent] (mapv #(get-in % [:origin :kind]) [one explicit omitted]))
                                    (identical? (markers name) (get-in one [:origin :value])) (nil? (get-in explicit [:origin :value])))
                           [name {:field (aliases name) :reader reader :operand operand-evidence}]))))
            operands))))


(defn original-options
  "Identify the four public HTML inputs and their original list reads. Require
   identical reader identities for supplied, nil and omitted arguments in
   each revision. Rich nullable field types still need independent proof."
  [{:keys [graph latest cuts births]}]
  (when-let [birth (get births page)]
    (try-proof #(let [sites (option-sites (graph latest))]
                  (when (and (= #{:title :head :scripts :body} (set (keys sites)))
                             (every? (fn [cut] (= sites (option-sites (graph cut)))) (subseq cuts >= birth < latest)))
                    sites)))))


(defn- closed-writers
  [graph owner options]
  (when (some #{page} (lookups/inheritance-chain* owner graph))
    (let [trace (routes/forwarding-origin-index graph owner {})
          by-site (group-by (comp :item-id :reader) (:reads trace))
          by-origin (group-by (comp :binding-id :origin) (:reads trace))
          owned (into {} (map (juxt :id identity)) (get-in graph [:bindings-by-fn owner]))]
      (when (:complete? trace)
        (let [writes (into {} (keep (fn [[key {:keys [operand reader]}]]
                                      (let [[input-read & more] (by-site (:item operand))
                                            origin (:origin input-read)
                                            writer (get owned (:binding-id origin))]
                                        (when (and writer (= owner (:fn-id origin)) (= :writer (:kind origin))
                                                   (= reader (:reader input-read)) (empty? more)
                                                   (= [input-read] (by-origin (:id writer))))
                                          [key writer])))) options)]
          (when (= (set (keys options)) (set (keys writes))) writes))))))


(defn original-option-writers
  "Identify closed descendant inputs whose complete original execution reads
   each of four owned writers exactly once at the authenticated list operand."
  ([history owner] (when-let [options (original-options history)] (original-option-writers history owner options)))
  ([{:keys [graph latest cuts births]} owner options]
   (when-let [birth (births owner)]
     (try-proof #(when-let [writers (closed-writers (graph latest) owner options)]
                   (when (every? (fn [cut] (= writers (closed-writers (graph cut) owner options)))
                                 (subseq cuts >= birth < latest))
                     writers))))))


(defn original-claims
  "Resolve original unary parameter readers, physical fields and declaration
   versions on one branch. Caller-owned target addresses are candidates for
   replay against the checked stored graph."
  [source plan history]
  (let [[root & siblings] (:branch source)]
    (when (and root (empty? siblings) (nil? (:base-branch-id root)) (empty? (:branch-merge source)) history)
      (let [original ((:graph history) (:latest history))
            bindings (concat (:input-binding source) (get-in plan [:changes :input-binding]) (get-in plan [:additions :input-binding]))
            emitted (into {} (map (juxt :id identity)) bindings)
            lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
            list-uses (scoped/list-uses source emitted lists (:id root))
            fragments (into {} (keep (fn [{:keys [id fn-id slot-id list-append]}]
                                       (when (and list-append (uuid? fn-id) (uuid? slot-id))
                                         (let [origin (builder/origin fn-id slot-id)
                                               edge (emitted id)]
                                           (when (and (= id (:binding-id origin) (:id edge)) (= fn-id (:fn-id edge))
                                                      (= [slot-id] (:target-path edge)) (= [] (:scope-path edge))
                                                      (= "ref" (:expression-kind edge)) (= (:builder-id origin) (:ref-fn-id edge)))
                                             [(:builder-id origin) origin]))))) (:binding source))]
        (into [] (keep #(try-proof (fn []
                                     (when-let [proof (positional-receipt source history original (:id root) list-uses %)]
                                       (assoc proof :fragments fragments))))) allocations)))))


(defn- snapshot-with-bindings
  [snapshot rows]
  (update snapshot :bindings #(merge-with into % (group-by :fn-id rows))))


(defn- enclosing-checks?
  [snapshot additions trusted instance]
  (let [updated (snapshot-with-bindings snapshot additions)
        analyze (fn [owner rows] (compile/analyze-stored (view/collect-frozen owner rows) owner trusted))
        input-address (fn [root] [[root []] [(ids/slot-id (ids/fn-id "core.collections" :postwalk) :f)]])]
    (every? (fn [owner]
              (let [before (:analysis (analyze owner snapshot))
                    after (:analysis (analyze owner updated))
                    signature #(select-keys (get-in % [:scopes [] :signature]) [:return :effects])]
                (and (= :checked (:status before) (:status after))
                     (= (signature before) (signature after))
                     (= (:dependencies before) (:dependencies after))
                     (= (set (keys (:scopes before))) (set (keys (:scopes after))))
                     (if instance
                       (let [call (input-address owner)
                             previous (get-in before [:closures call :callable-type])
                             proof (assoc-in instance [:native-address 0 0] owner)]
                         (and (= [:fn {:value :any} :any :any :unknown] (get-in after [:scopes [] :bindings call :expected-type]))
                              (= (assoc previous 1 (update-vals (get previous 1) (constantly :any)) 2 :any) (get-in after [:closures call :callable-type]))
                              (instances/checks-retained? before after call proof)
                              (compile/compile-stored (view/collect-frozen owner updated) owner trusted)))
                       (every? (set (:obligations after)) (:obligations before))))))
            [normalize-owner page])))


(defn- identify-native-definitions
  [prepared trusted]
  (update prepared :defs-by-name update-vals
          (fn [{:keys [fn-id name] ns-label :namespace :as definition}]
            (if (or fn-id (not (string? ns-label)) (not (simple-keyword? name)))
              definition
              (let [id (ids/fn-id ns-label name) abi (get-in trusted [id :signature])]
                (cond-> definition
                  (= [id ns-label name] ((juxt :fn-id :namespace :name) abi)) (assoc :fn-id id)))))))


(defn- same-expression?
  [writer row]
  (cond
    (:value-present writer) (and (= "value" (:expression-kind row)) (:value-present row)
                                 (migration/same-edn? (:value writer) (:value row)))
    (:ref-fn-id writer) (= ["ref" (:ref-fn-id writer)] ((juxt :expression-kind :ref-fn-id) row))
    (:list-append writer) (let [origin (builder/origin (:fn-id writer) (:slot-id writer))]
                            (= ["ref" (:id writer) (:builder-id origin)]
                               [(:expression-kind row) (:binding-id origin) (:ref-fn-id row)]))
    :else false))


(defn- stable-writer-versions
  [source branch writer]
  (let [stamps (sort-by :change-revision (filter #(= (:id writer) (:binding-id %)) (:binding-version source)))]
    (when (and (seq stamps) (apply distinct? (map :id stamps)) (apply distinct? (map :change-revision stamps))
               (every? #(allocation-stamp {:binding-version [%]} branch writer) stamps))
      stamps)))


(defn- closed-page
  [source plan history trusted target list-uses options owner unresolved-id]
  (when-let [writes (original-option-writers history owner options)]
    (let [branch (get-in source [:branch 0 :id])
          stamps (update-vals writes #(stable-writer-versions source branch %))
          indexed (fn [xs] (into {} (map (juxt :id identity)) xs))
          inputs (indexed (:input-binding target))
          versions (group-by :input-binding-id (:input-binding-version target))
          fields (indexed (:slot target))
          fns (indexed (:fn target))
          members (group-by :fn-id (:fn-slot target))
          input (:input-type-fn-id (fns owner))
          body (get-in options [:body :field])
          member {:id (ids/fn-slot-id input body) :fn-id input :slot-id body
                  :position (inc (reduce max -1 (keep :position (members input))))}
          member-versions (for [stamp (:body stamps)]
                            (assoc (merge member (select-keys stamp [:branch-id :change-id :change-revision :created-at :author-id :author-label]))
                                   :id (migration/derived-id :html-input-member-version (:id member) (:id stamp)) :fn-slot-id (:id member)))]
      (when (and (= unresolved-id (get-in writes [:body :id])) (= (set (keys options)) (set (keys writes)))
                 (every? some? (vals stamps)) (= input (:id (migration/input-type-record {:id owner})))
                 (not-any? #(= body (:slot-id %)) (members input))
                 (not-any? #(= (:id member) (:id %)) (:fn-slot target))
                 (not-any? (set (map :id member-versions)) (map :id (:fn-slot-version target)))
                 (every? (fn [[k {:keys [field]}]]
                           (let [writer (writes k) id (:id writer) emitted (inputs id)
                                 stored (versions id) by-id (indexed (stamps k)) addr [[owner []] [field]]
                                 shape [:fn-id :scope-path :target-path :expression-kind :ref-fn-id :value-present :value]]
                             (and (= owner (:fn-id writer) (:fn-id emitted)) (= field (:slot-id writer))
                                  (= addr (address emitted))
                                  (= id (get-in plan [:mapping :binding-origins addr]))
                                  (= (set (map :id stored)) (set (map :id (stamps k))))
                                  (every? (fn [v]
                                            (and (= (mapv emitted shape) (mapv v shape))
                                                 (= (mapv (by-id (:id v)) [:branch-id :change-id :change-revision :created-at])
                                                    (mapv v [:branch-id :change-id :change-revision :created-at])))) stored)
                                  (same-expression? writer emitted)))) options))
        (let [base {:fns fns :fields fields :members (update members input conj member) :bindings (group-by :fn-id (:input-binding target))}
              projections (into {} (map (fn [[name {:keys [field reader]}]]
                                          (let [[scope path] (scoped/replay-address list-uses [(:uses reader) [(:slot-id reader)]])]
                                            [name {:id (migration/derived-id :html-closed-reader owner scope path)
                                                   :fn-id owner :scope-path scope :target-path path :value-present false
                                                   :expression-kind "projection" :projection-scope-path [] :projection-path [field]}]))) options)
              proposed (reduce-kv (fn [p k row] (install-projections p target [row] (stamps k))) plan projections)
              context (view/collect-frozen owner (snapshot-with-bindings base (vals projections)))
              {:keys [analysis]} (compile/compile-stored context owner trusted)]
          (when (and (= :checked (:status analysis))
                     (not-any? :required-now? (get-in analysis [:public-input :root :fields]))
                     (every? (fn [[k {:keys [field reader]}]]
                               (let [r (projections k) scope (:scope-path r) addr (address r)
                                     entry (get-in analysis [:scopes scope :bindings addr])]
                                 (and (= (:id r) (get-in proposed [:mapping :binding-origins addr]) (:binding-id entry))
                                      (= (:fn-id reader) (get-in analysis [:scopes scope :fn-id]))
                                      (= [[owner []] [field]] (get-in entry [:reference :source]))))) options))
            (-> proposed
                (update-in [:additions :fn-slot] conj member)
                (update-in [:additions :fn-slot-version] into member-versions)
                (update :exceptions #(filterv (fn [e]
                                                (not= [:cross-reference-input :binding unresolved-id]
                                                      ((juxt :code :entity :id) e))) %)))))))))


(defn closed-pages
  "Install positional routes for fully supplied descendant pages. Preserve each
   original value writer and its version; discharge only its missing body membership."
  [source plan history trusted]
  (let [[root & siblings] (:branch source)
        body (ids/slot-id (ids/fn-id "web.html" :_html-body-children-head) :body)
        ids (into #{} (keep #(when (= [:cross-reference-input :binding] ((juxt :code :entity) %)) (:id %))) (:exceptions plan))
        candidates (filter #(and (= body (:slot-id %)) (:value-present %) (ids (:id %))) (:binding source))]
    (if-let [options (when (and root (empty? siblings) (nil? (:base-branch-id root)) (empty? (:branch-merge source))
                                history (seq candidates))
                       (original-options history))]
      (let [target (migration/target-snapshot source plan)
            inputs (into {} (map (juxt :id identity)) (:input-binding target))
            lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
            uses (scoped/list-uses source inputs lists (:id root))]
        (reduce (fn [p r] (or (try-proof #(closed-page source p history trusted target uses options (:fn-id r) (:id r))) p)) plan candidates))
      plan)))


(defn replay
  "Install caller-owned projections accepted by the ordinary callback checker.
   Run inside the original package schema with trusted stored native ABIs.
   Source revision graphs certify the same positional readers at every cutoff."
  [source plan prepared history trusted]
  (if-let [claims (seq (original-claims source plan history))]
    (let [prepared (identify-native-definitions prepared trusted)
          target (migration/target-snapshot source plan)
          indexed (fn [rows] (into {} (map (juxt :id identity)) rows))
          snapshot {:fns (indexed (:fn target)) :fields (indexed (:slot target))
                    :members (group-by :fn-id (:fn-slot target)) :bindings (group-by :fn-id (:input-binding target))}
          installed (reduce (fn [p {:keys [writer stamp] :as proof}]
                              (or (try-proof #(when-let [rows (checked-rows (view/collect-frozen (:fn-id writer) snapshot) prepared trusted proof)]
                                                (install-projections p target rows [stamp])))
                                  p))
                            plan (remove #(= normalize-owner (get-in % [:writer :fn-id])) claims))
          added (drop (count (get-in plan [:additions :input-binding])) (get-in installed [:additions :input-binding]))]
      (if (and (seq added) (not (try-proof #(enclosing-checks? snapshot added trusted nil))))
        plan
        (or (try-proof
              (fn []
                (when-let [outer (some #(when (= normalize-owner (get-in % [:writer :fn-id])) %) claims)]
                  (let [nested (snapshot-with-bindings snapshot added)
                        context (view/collect-frozen normalize-owner nested)]
                    (when-let [{:keys [rows instance]} (postwalk-rows context prepared trusted outer)]
                      (when (enclosing-checks? nested rows trusted instance)
                        (install-projections installed target rows [(:stamp outer)])))))))
            installed)))
    plan))


(defn- detached-asset-input?
  [graph writer]
  (let [id (:id writer)
        inside (routes/reference-initializer-index graph (:fn-id writer) writer {})
        detached (routes/forwarding-origin-index graph (:ref-fn-id writer) {})
        strip (fn [m]
                (if-let [uses (:uses m)]
                  (assoc m :uses (if (= id (first uses)) (subvec uses 1) ::outside-initializer))
                  m))
        evidence #(select-keys % [:origin :reader])]
    (and (:complete? inside) (:complete? detached)
         (every? #(#{:writer :positional :absent} (get-in % [:origin :kind])) (:reads inside))
         (= (frequencies (map #(update-vals (evidence %) strip) (:reads inside)))
            (frequencies (map evidence (:reads detached)))))))


(defn asset-graph
  "Identify the archived editor head and the exact native CDN argument readers."
  [graph]
  (let [app #(ids/fn-id "app.editor" %)
        web #(ids/fn-id "web.html" %)
        coll #(ids/fn-id "core.collections" %)
        functions {:page (app :page) :head (app :head) :htmx (app :_head-htmx)
                   :wrapper (web :with-cdn-script) :tag (web :_cdn-script-element) :attrs (web :_cdn-script-attrs)
                   :hiccup (web :hiccup) :conj (coll :conj) :assoc (coll :assoc)
                   :url (app :_htmx-js-url) :initial (app :head-elements-0) :html page}
        specs {:page-head [:page :html :head :head] :caller [:head :conj :coll :htmx]
               :url [:htmx :wrapper :url :url] :head [:htmx :wrapper :head :initial]
               :item [:wrapper :conj :item :tag] :element-attrs [:tag :hiccup :attrs :attrs]
               :tag [:tag :hiccup :tag] :children [:tag :hiccup :children]
               :map [:attrs :assoc :map] :key [:attrs :assoc :key]
               :value [:attrs :assoc :value] :collection [:wrapper :conj :coll]}
        edges (into {} (keep (fn [[key [owner parent field target]]]
                               (let [owner (functions owner) slot (ids/slot-id (functions parent) field)
                                     row (get-in graph [:binding-by-fn-slot [owner slot]])]
                                 (when (and (= (:id row) (ids/binding-id owner slot)) (nil? (:org-id row))
                                            (if target (= (functions target) (:ref-fn-id row)) (nil? (:ref-fn-id row))))
                                   [key row])))) specs)
        parents {:page :html :head :conj :htmx :wrapper :wrapper :conj :tag :hiccup :attrs :assoc}
        private-use? (fn [callee caller]
                       (let [id (functions callee)]
                         (and (= [(edges caller)] (filterv #(= id (:ref-fn-id %)) (vals (:binding-by-fn-slot graph))))
                              (not-any? #(= id (:ref-fn-id %)) (mapcat val (:items-by-binding graph)))
                              (not-any? #(some #{id} (:parent-ids %)) (vals (:fn-map graph))))))
        trace (when (= (count edges) (count specs)) (routes/forwarding-origin-index graph (:page functions) {}))
        by-writer (group-by (comp :binding-id :origin) (:reads trace))
        [head-port & other-heads] (filter #(= (:slot-id (:collection edges)) (:slot-id %))
                                          (bindings/collect-bindings (:htmx functions) graph))
        unique-read? (fn [key native use-keys]
                       (let [writer (edges key) [one & more] (by-writer (:id writer)) reader (:reader one)]
                         (and reader (empty? more) (= :writer (get-in one [:origin :kind]))
                              (= (:htmx functions) (get-in one [:origin :fn-id]))
                              (empty? (:callbacks reader)) (= (mapv (comp :id edges) use-keys) (:uses reader))
                              (= #{(:slot-id (edges native))} (set (routes/native-reader-slots graph reader))))))]
    (when (and (:complete? trace) (private-use? :head :page-head) (private-use? :htmx :caller)
               (every? (fn [[k p]] (= [(functions p)] (get-in graph [:fn-map (functions k) :parent-ids]))) parents)
               (every? (fn [k]
                         (= (set (filter #(= (functions k) (:fn-id %)) (vals edges)))
                            (set (get-in graph [:bindings-by-fn (functions k)])))) [:htmx :wrapper :tag :attrs])
               (every? #(detached-asset-input? graph (edges %)) [:head :url])
               (unique-read? :url :value [:page-head :caller :item :element-attrs])
               (empty? other-heads) (= :ref (:kind head-port)) (= (:initial functions) (:ref-id head-port))
               (= (:head edges) (::bindings/origin (meta head-port))))
      {:fns functions :edges edges})))


(defn- asset-input-history?
  [source target branch edges]
  (let [rows (into {} (map (juxt :id identity)) (:input-binding target))
        fields (into {} (map (juxt :id identity)) (:slot target))
        versions (group-by :input-binding-id (:input-binding-version target))
        shape [:fn-id :scope-path :target-path :expression-kind :value-present :value :ref-fn-id
               :projection-path :projection-scope-path :required :description :type-override-fn-id :terminal]]
    (every? (fn [[key writer]]
              (let [id (:id writer) r (rows id) [v & more] (versions id)
                    stamp (allocation-stamp source branch writer)]
                (and stamp (= id (:id r)) (= (:fn-id writer) (:fn-id r)) (= [] (:scope-path r))
                     (= [(:slot-id writer)] (:target-path r)) (empty? more) (= (:id v) (:id stamp))
                     (= (mapv r shape) (mapv v shape))
                     (= (mapv stamp [:branch-id :change-id :change-revision :created-at])
                        (mapv v [:branch-id :change-id :change-revision :created-at]))
                     (if (#{:collection :value} key)
                       (and (= "projection" (:expression-kind r)) (= [] (:projection-scope-path r))
                            (= (:slot-id writer) (get-in fields [(first (:projection-path r)) :source-slot-id])))
                       (and (not-any? some? (map writer [:resolver-fn-id :type-override-fn-id :required :terminal]))
                            (same-expression? writer r)))))) edges)))


(defn- asset-instance
  [source plan target branch {:keys [fns edges]}]
  (let [stored (into {} (map (juxt :id identity)) (:fn target))
        input (into {} (map (juxt :id identity)) (:input-binding target))
        row (comp input :id edges)
        private-id #(migration/derived-id :html-assets-instance (:htmx fns) (fns %))
        copy-id #(migration/derived-id :html-assets-expression (:htmx fns) (:id (edges %)))
        at (fn [r owner path] (assoc r :fn-id owner :scope-path [] :target-path path))
        ;; These specializations capture the editor's URL. Keeping a copy
        ;; in web.html would make web depend on its downstream caller.
        namespace-id (:namespace-id (stored (fns :htmx)))
        local-fn (fn [role parent input-from]
                   (assoc (stored (fns role)) :id (private-id role) :name (str "_private-assets-" (name role))
                          :namespace-id namespace-id :parent-ids [(fns parent)] :input-type-fn-id (:input-type-fn-id (stored (fns input-from)))))
        nodes [(local-fn :htmx :conj :conj) (local-fn :tag :hiccup :tag) (local-fn :attrs :assoc :assoc)]
        copies (for [[key holder] [[:map :attrs] [:key :attrs] [:tag :tag] [:children :tag] [:element-attrs :tag] [:item :htmx]]
                     :let [r (assoc (row key) :id (copy-id key) :fn-id (private-id holder))]]
                 (case key :element-attrs (assoc r :ref-fn-id (private-id :attrs))
                       :item (assoc r :ref-fn-id (private-id :tag)) r))
        mirrors (map #(assoc (row %) :id (copy-id %)) [:head :url])
        moved [(at (row :head) (private-id :htmx) [(:slot-id (edges :collection))])
               (at (row :url) (private-id :attrs) [(:slot-id (edges :value))])
               (assoc (row :caller) :ref-fn-id (private-id :htmx))]
        new-rows (into (vec copies) mirrors)
        changes (into {} (map (juxt :id identity)) moved)
        stamp (allocation-stamp source branch (:url edges))
        historic (select-keys stamp [:branch-id :change-id :change-revision :created-at :author-id :author-label])
        version (fn [r entity]
                  (assoc (merge (dissoc r :parent-ids :org-id :namespace-id :kind :branch-local?) historic)
                         entity (:id r) :id (migration/derived-id :html-assets-version (:id r) (:id stamp))))
        fn-versions (group-by :fn-id (:fn-version target))
        nv (mapv (fn [k n]
                   (let [[v & more] (fn-versions (fns k))]
                     (when (and v (empty? more) (nil? (:deleted-at v))
                                (= (dissoc historic :created-at) (select-keys v (keys (dissoc historic :created-at)))))
                       (assoc (merge v (select-keys n [:name :input-type-fn-id]))
                              :id (migration/derived-id :html-assets-version (:id n) (:id v)) :fn-id (:id n)))))
                 [:htmx :tag :attrs] nodes)
        ev (mapv #(version % :input-binding-id) new-rows)
        updated (fn [key rs]
                  (mapv (fn [r]
                          (if-let [change (changes (key r))]
                            (merge r (select-keys change [:fn-id :scope-path :target-path :ref-fn-id])) r)) rs))
        origins (get-in plan [:mapping :binding-origins])
        old (map row [:head :url :caller])
        occupied (set (mapcat #(map :id (% target)) [:fn :fn-version :input-binding :input-binding-version]))
        ids (map :id (concat nodes new-rows nv ev))
        additions (get-in plan [:additions :input-binding])]
    (when (and (uuid? namespace-id) (every? some? nv) (every? (fn [w] (= historic (select-keys (allocation-stamp source branch w) (keys historic)))) (vals edges))
               (= (count ids) (count (set ids))) (not-any? occupied ids)
               (every? (set (map :id additions)) (keys changes))
               (every? (fn [r] (= (:id r) (origins (address r)))) old)
               (not-any? #(contains? (apply dissoc origins (map address old)) (address %)) (concat moved new-rows))
               (every? (fn [n] (not-any? #(= ((juxt :namespace-id :name) n) ((juxt :namespace-id :name) %)) (:fn target))) nodes))
      (-> plan
          (update-in [:additions :fn] into nodes)
          (update-in [:additions :fn-version] into nv)
          (update-in [:additions :input-binding] #(into (updated :id %) new-rows))
          (update-in [:additions :input-binding-version] #(into (updated :input-binding-id %) ev))
          (assoc-in [:mapping :binding-origins]
                    (into (apply dissoc origins (map address old)) (map (juxt address :id)) (concat new-rows moved)))))))


(defn editor-page
  "Keep the original editor URL and head writers at the native fields which
   consumed them in V1. Only the editor's head uses the new private functions."
  [source plan history trusted]
  (let [owner (ids/fn-id "app.editor" :page)
        body (ids/slot-id (ids/fn-id "web.html" :_html-body-children-head) :body)
        id (ids/binding-id owner body)
        [branch & more] (:branch source)]
    (or (when (and history branch (empty? more) (nil? (:base-branch-id branch)) (empty? (:branch-merge source))
                   (some #(= [:cross-reference-input :binding id] ((juxt :code :entity :id) %)) (:exceptions plan)))
          (try-proof
            (fn []
              (let [{:keys [graph latest cuts births]} history
                    spec (asset-graph (graph latest))
                    birth (births owner)
                    target (migration/target-snapshot source plan)]
                (when (and spec birth (every? #(= spec (asset-graph (graph %))) (subseq cuts >= birth < latest))
                           (asset-input-history? source target (:id branch) (:edges spec)))
                  (when-let [candidate (asset-instance source plan target (:id branch) spec)]
                    (let [out (migration/target-snapshot source candidate)
                          emitted (into {} (map (juxt :id identity)) (:input-binding out))
                          lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                          paths (scoped/list-uses source emitted lists (:id branch))]
                      (closed-page source candidate history trusted out paths (original-options history) owner id))))))))
        plan)))


(defn- require-option-evidence!
  [supported?]
  (when-not supported?
    (throw (ex-info "Public HTML option differs from its original positional input" {:type :input/unsupported-html-option}))))


(defn- installed-concat-operand?
  [target {:keys [fn-slot] :as expected}]
  (let [owners (set (map :id (:fn expected)))
        contracts (set (map :fn-id fn-slot))
        selectors {:fn (comp owners :id)
                   :slot (comp (set (map :id (:slot expected))) :id)
                   :fn-slot (comp contracts :fn-id)
                   :fn-version (comp owners :fn-id)
                   :fn-slot-version (comp contracts :fn-id)}
        project (fn [kind rows]
                  (if (#{:fn-version :fn-slot-version} kind)
                    ;; Installed versions have their own IDs and write timestamps.
                    (mapv #(dissoc % :id :created-at) rows)
                    rows))]
    (and (not-any? (comp owners :fn-id) (concat (:input-binding target) (:input-binding-version target)))
         (every? (fn [[kind rows]]
                   (let [actual (filterv (selectors kind) (get target kind))
                         normalized #(into #{} (map (fn [row] (into {} (remove (comp nil? val)) row)))
                                           (project kind %))]
                     (and (= (count rows) (count actual))
                          (migration/same-edn? (normalized rows) (normalized actual)))))
                 expected))))


(defn- add-concat-operand
  "Materialize the packaged native declaration in the archived collections namespace."
  [source plan definition root]
  (let [id (ids/fn-id "core.collections" :concat-operand)
        reference (ids/fn-id "core.collections" :concat)
        [branch & more] (:branch source)
        source-fns (into {} (map (juxt :id identity)) (:fn source))
        stamp (first (sort-by :change-revision (filter #(= reference (:fn-id %)) (:fn-version source))))
        data (group-by :kind (parse/base-declaration-records (assoc definition :name :concat-operand) (:args definition) {}))
        descriptor (migration/input-type-record {:id id})
        fn-row (assoc (dissoc (first (:fn data)) :kind) :namespace-id (:namespace-id (source-fns reference))
                      :input-type-fn-id (:id descriptor))
        [slot & others] (map #(dissoc % :kind) (:slot data))
        [member & extra] (map #(migration/input-membership-record fn-row (dissoc % :kind)) (:fn-slot data))
        historic (select-keys stamp [:change-id :change-revision :branch-id :created-at :author-id :author-label])
        version (fn [foreign row]
                  (assoc (merge (dissoc row :namespace-id :parent-ids :org-id :branch-local?) historic)
                         :id (migration/derived-id :concat-operand-version (:id row) (:id stamp))
                         foreign (:id row)))
        additions {:fn [descriptor fn-row] :slot [slot] :fn-slot [member]
                   :fn-version [(version :fn-id descriptor) (version :fn-id fn-row)]
                   :fn-slot-version [(version :fn-slot-id member)]}
        target (migration/target-snapshot source plan)
        occupied (set (mapcat #(map :id (% target)) (keys additions)))]
    (require-option-evidence! (and branch (nil? (:base-branch-id branch))
                                   (= (:branch-id stamp) (:id branch)) (:created-at stamp)
                                   (if root
                                     (revisions/historical-event root (filter #(= reference (:fn-id %)) (:fn-version source)))
                                     (and (empty? more) (empty? (:branch-merge source)) (uuid? (:change-id stamp))))
                                   (:namespace-id fn-row) (= id (:id fn-row))
                                   (= (ids/slot-id id :value) (:id slot) (:slot-id member))
                                   (= (ids/primitive-fn-id :any) (:type-fn-id slot))
                                   (= "core.collections" (:namespace definition))
                                   (= [:list :any] (:return-type definition))
                                   (false? (:required slot)) (empty? others) (empty? extra)))
    (if (not-any? occupied (mapcat #(map :id %) (vals additions)))
      (update plan :additions #(merge-with into % additions))
      (do
        (require-option-evidence! (installed-concat-operand? target additions))
        plan))))


(defn- literal-element-instances
  "Append children to the archived literal tag and attributes using into. Preserve the child reference identity along the original positional routes."
  [source plan]
  (let [into-id (ids/fn-id "core.collections" :into)
        hiccup (ids/fn-id "web.html" :hiccup)
        target (migration/target-snapshot source plan)
        fns (into {} (map (juxt :id identity)) (:fn target))
        native-input (:input-type-fn-id (fns into-id))
        versions (group-by :fn-id (:fn-version source))
        emitted (get-in plan [:additions :input-binding])
        originals (group-by :fn-id (:binding source))
        by-owner (group-by :fn-id emitted)
        branch (get-in source [:branch 0 :id])
        stamp-keys [:change-id :change-revision :branch-id :created-at :author-id :author-label]
        version (fn [foreign row original]
                  (-> (merge (dissoc row :namespace-id :parent-ids :org-id :branch-local?) (select-keys original stamp-keys))
                      (assoc :id (migration/derived-id :html-element-version (:id row) (:id original))
                             foreign (:id row))))]
    (reduce
      (fn [plan [name tag]]
        (let [id (ids/fn-id "web.html" name)
              private (migration/derived-id :html-literal-element id)
              old-fn (fns id)
              [stamp & stamps] (versions id)
              own (originals id)
              target-rows (->> (by-owner id) (filter (comp empty? :scope-path)) (into {} (map (juxt :target-path identity))))
              row (fn [k] (get target-rows [(ids/slot-id hiccup k)]))
              old (row :children)
              item (assoc old :fn-id private :target-path [(ids/slot-id into-id :from)])
              mirror (assoc old :id (migration/derived-id :html-element-native-children id))
              prefix (assoc (row :tag) :id (migration/derived-id :html-element-native-prefix id) :fn-id private
                            :target-path [(ids/slot-id into-id :to)] :value [tag {}])
              node (assoc old-fn :id private :name (str "_html-literal-element-" (clojure.core/name tag))
                          :parent-ids [into-id] :input-type-fn-id native-input)
              edges (filter #(= id (:ref-fn-id %)) emitted)
              incoming (into #{} (keep #(when (= id (:ref-fn-id %)) (:id %))) (concat (:binding source) (:binding-list-item source)))
              updates (into {(:id old) (select-keys item [:fn-id :target-path])}
                            (map (fn [r] [(:id r) {:ref-fn-id private}])) edges)
              apply-updates (fn [key rows] (mapv #(if-let [d (updates (key %))] (merge % d) %) rows))
              stamps-by-arg (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
              check-stamp (fn [r]
                            (let [[one & more] (stamps-by-arg (:id r))]
                              (and one (empty? more) (nil? (:deleted-at one))
                                   (= (dissoc (select-keys one stamp-keys) :created-at) (dissoc (select-keys stamp stamp-keys) :created-at)))))]
          (require-option-evidence! (and stamp (= branch (:branch-id stamp)) (empty? stamps) (nil? (:deleted-at stamp))
                                         (= [hiccup] (:parent-ids old-fn)) (= 3 (count own) (count target-rows))
                                         (every? check-stamp (vals target-rows))
                                         (every? (fn [r]
                                                   (let [w (first (filter #(= (:id %) (:id r)) own))]
                                                     (and w (= (:id w) (ids/binding-id id (:slot-id w)))
                                                          (not-any? some? (map w [:org-id :resolver-fn-id :type-override-fn-id :required :terminal]))
                                                          (= (mapv w [:value-present :value :ref-fn-id]) (mapv r [:value-present :value :ref-fn-id])))))
                                                 (vals target-rows))
                                         (= "ref" (:expression-kind old)) (= "value" (:expression-kind (row :tag)) (:expression-kind (row :attrs)))
                                         (= (clojure.core/name tag) (:value (row :tag))) (= {} (:value (row :attrs)))
                                         (= incoming (set (map :id edges))) (seq edges)
                                         (every? (fn [edge]
                                                   (let [history (stamps-by-arg (:id edge))]
                                                     (and (seq history) (every? #(and (= id (:ref-fn-id %)) (= branch (:branch-id %))
                                                                                      (nil? (:deleted-at %))) history)))) edges)
                                         (not-any? (fn [v] (and (= id (:ref-fn-id v)) (not (contains? incoming (:input-binding-id v)))))
                                                   (get-in plan [:additions :input-binding-version]))
                                         (not-any? #(some #{id} (:parent-ids %)) (:fn source))))
          (-> plan
              (update-in [:additions :fn] conj node)
              (update-in [:additions :fn-version] conj (version :fn-id node stamp))
              (update-in [:additions :input-binding] #(into (apply-updates :id %) [prefix mirror]))
              (update-in [:additions :input-binding-version] #(into (apply-updates :input-binding-id %)
                                                                    [(version :input-binding-id prefix (first (stamps-by-arg (:id (row :tag)))))
                                                                     (version :input-binding-id mirror (first (stamps-by-arg (:id old))))]))
              (update-in [:mapping :binding-origins] (fn [orig]
                                                       (into (dissoc orig (address old)) (map (juxt address :id)) [item mirror prefix]))))))
      plan [[:_html-title-element :title] [:_html-head :head] [:_html-body :body]])))


(defn- inherited-option-rows
  "Identify generated descendant projections supplied by the same root projection throughout their original writer histories."
  [source plan local-closed-writers options uses]
  (let [rows (into {} (map (juxt :id identity)) (get-in plan [:additions :input-binding]))
        versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
        source-ids (into #{} (map :id) (concat (:binding source) (:binding-list-item source) (:input-binding source)))
        stamps (filter #(= page (:fn-id %)) (:fn-version source))
        branch (get-in source [:branch 0 :id])]
    (set (for [[owner writers] local-closed-writers [name {:keys [field reader]}] options
               :let [[scope path] (scoped/replay-address uses [(:uses reader) [(:slot-id reader)]])
                     id (migration/derived-id :html-closed-reader owner scope path)
                     expected {:fn-id owner :scope-path scope :target-path path :expression-kind "projection"
                               :projection-scope-path [] :projection-path [field] :value-present false}
                     matches? (fn [r]
                                (and (= expected (select-keys r (keys expected)))
                                     (not-any? some? (map r [:value :type-override-fn-id :resolver-fn-id :required
                                                             :ref-fn-id :description :public-name :terminal :deleted-at]))))
                     history (versions id)
                     originals (stable-writer-versions source branch (get writers name))
                     stamp-fields [:branch-id :change-id :change-revision :created-at :author-id :author-label]
                     expected-versions (into {} (map (fn [s]
                                                       [(migration/derived-id :forwarded-input-version id (:id s))
                                                        (select-keys s stamp-fields)])) originals)]]
           (do
             (require-option-evidence!
               (and (not (source-ids id)) (matches? (rows id)) (seq originals) (every? matches? history)
                    (= expected-versions (into {} (map (fn [v] [(:id v) (select-keys v stamp-fields)])) history))
                    (every? (fn [v] (and (= branch (:branch-id v)) (some #(<= (:change-revision %) (:change-revision v)) stamps))) history)
                    (= id (get-in plan [:mapping :binding-origins (address (rows id))]))))
             id)))))


(defn- public-operand-rows
  "Move the original option fields and their historical routes together. Expand each concat operand inside its stored reference."
  [source plan options history base-plan {:keys [activation list-paths]}]
  (let [p page
        branch (get-in source [:branch 0 :id])
        adapter (ids/fn-id "core.collections" :concat-operand)
        value (ids/slot-id adapter :value)
        target (migration/target-snapshot source plan)
        fields (into {} (map (juxt :id identity)) (:slot target))
        emitted (into {} (map (juxt :id identity)) (:input-binding target))
        lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
        original-rows (into {} (map (juxt :id identity))
                            (concat (:input-binding source) (get-in base-plan [:changes :input-binding]) (get-in base-plan [:additions :input-binding])))
        uses (or list-paths (scoped/list-uses source original-rows lists branch))
        input (:input-type-fn-id (some #(when (= p (:id %)) %) (:fn target)))
        names (into {} (mapcat (fn [[n {:keys [field reader]}]] [[field n] [(:slot-id reader) n]])) options)
        transfer (fn [id] (if (contains? names id) (migration/derived-id :public-html-field id) id))
        originals (set (keys names))
        expected-owners (into (set (for [[k {:keys [field]}] options :when (not= :body k)] [page field]))
                              (map (fn [{:keys [reader]}] ((juxt :fn-id :slot-id) reader))) (vals options))
        original-members (filter #(originals (:slot-id %)) (:fn-slot source))
        original-versions (filter #(originals (:slot-id %)) (:fn-slot-version source))
        unresolved (into #{} (keep (fn [{:keys [id code entity]}]
                                     (when (= [:cross-reference-input :binding] [code entity]) id))) (when-not activation (:exceptions plan)))
        excluded (into #{} (keep (fn [{:keys [id fn-id slot-id]}]
                                   (when (and (unresolved id) (originals slot-id)) fn-id))) (:binding source))
        descriptor-owner (get-in plan [:mapping :input-types])
        members-to-change (filter #(originals (:slot-id %)) (get-in plan [:additions :fn-slot]))
        changed-owners (into #{} (map (comp descriptor-owner :fn-id)) members-to-change)
        template-owners (set (map first expected-owners))
        closed-owners (when-not activation (remove #(or (template-owners %) (excluded %)) changed-owners))
        writers (into {} (map (fn [owner] [owner (original-option-writers history owner options)])) closed-owners)
        options-fields (mapv (fn [[old name]]
                               (let [f (fields old)]
                                 (require-option-evidence! (and f (= (clojure.core/name name) (:name f))))
                                 (assoc f :id (transfer old) :required false :type-fn-id (ids/primitive-fn-id :any)
                                        :source-slot-id (some-> (:source-slot-id f) transfer)))) names)
        receipts (for [f (:fn target)
                       :let [c (:constraint f)]
                       :when (and (vector? c) (receipt/receipt? c)
                                  (some (set (map str originals)) (map first (second c))))]
                   (:id f))
        stamp-keys [:change-id :change-revision :branch-id :created-at :author-id :author-label]
        stamp (if activation [activation] (filter #(= p (:fn-id %)) (:fn-version source)))
        versions (fn [foreign r stamps]
                   (for [s stamps]
                     (assoc (merge (dissoc r :org-id :kind) (select-keys s stamp-keys))
                            foreign (:id r) :id (migration/derived-id :public-html-version (:id r) (:id s)))))
        current-members (filter #(= input (:fn-id %)) (:fn-slot target))
        body (get-in options [:body :field])
        declarations (when activation
                       (into {} (for [[_ {:keys [field]}] options
                                      :let [event (revisions/historical-event branch (filter #(= field (:slot-id %)) original-versions))]]
                                  (do (require-option-evidence! (and event (neg? (compare (:created-at event) (:created-at activation)))))
                                      [(transfer field) event]))))
        member {:id (ids/fn-slot-id input (transfer body)) :fn-id input :slot-id (transfer body)
                :position (inc (reduce max -1 (keep :position current-members))) :input-default {:value nil}}
        adapt-member (fn [r] (if (and (originals (:slot-id r)) (not (excluded (descriptor-owner (:fn-id r))))) (assoc r :slot-id (transfer (:slot-id r)) :input-default {:value nil}) r))
        adapt-input (fn [r]
                      (if (or (excluded (:fn-id r)) (unresolved (or (:input-binding-id r) (:id r))))
                        r
                        (cond-> (update r :target-path #(mapv transfer %))
                          (:projection-path r) (update :projection-path #(mapv transfer %)))))
        source-rows (mapv (fn [[n {:keys [reader field]}]]
                            (let [[scope path] (scoped/replay-address uses [(:uses reader) [(:slot-id reader)]])]
                              {:id (migration/derived-id :public-html-reader p n scope path)
                               :fn-id p :scope-path scope :target-path (mapv transfer path) :value-present false
                               :expression-kind "projection" :projection-scope-path [] :projection-path [(transfer field)]})) options)
        readers (map #(get-in options [% :reader :item-id]) [:head :scripts])
        old (mapv emitted readers)
        adapt-operand (fn [r]
                        (-> r (dissoc :projection-path :projection-scope-path)
                            (assoc :expression-kind "ref" :ref-fn-id adapter)))
        child (fn [r]
                (-> r adapt-input
                    (assoc :id (migration/derived-id :public-html-operand (:id r))
                           :scope-path (conj (:scope-path r) (:id r)) :target-path [value])))
        add-rows (into source-rows (map child) old)
        version-index (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
        inherited (inherited-option-rows source plan writers options uses)
        emitted-rows (fn [key rows]
                       (into [] (comp (remove #(inherited (key %)))
                                      (map (fn [r] (cond-> (adapt-input r) ((set readers) (key r)) adapt-operand)))) rows))
        orig (get-in plan [:mapping :binding-origins])
        updated (into {} (keep (fn [[[scope path] id]]
                                 (when-not (inherited id)
                                   [[scope (if (or (unresolved id) (excluded (first scope))) path (mapv transfer path))] id]))) orig)
        member-ids (set (map :id (get-in plan [:additions :fn-slot])))]
    (require-option-evidence! (and (= 4 (count options)) (every? #(= branch (:branch-id %)) stamp) (seq stamp)
                                   (not (excluded page))
                                   (every? some? (vals writers))
                                   (= expected-owners (set (map (juxt :fn-id :slot-id) original-members)))
                                   (every? #(and (expected-owners ((juxt :fn-id :slot-id) %)) (= branch (:branch-id %))) original-versions)
                                   (empty? receipts) (every? some? old) (every? #(= "projection" (:expression-kind %)) old)
                                   (every? #(and (seq (version-index (:id %)))
                                                 (every? (fn [s] (= "projection" (:expression-kind s))) (version-index (:id %)))) old)
                                   (not-any? #(= body (:slot-id %)) current-members)
                                   (every? member-ids (map :id current-members))
                                   (= (count orig) (+ (count updated) (count inherited)))
                                   (not-any? #(some inherited (concat (:scope-path %) (:projection-scope-path %)))
                                             (concat (get-in plan [:additions :input-binding]) (get-in plan [:additions :input-binding-version])))
                                   (not-any? #(contains? updated (address %)) source-rows)
                                   (every? #(nil? (fields (:id %))) options-fields)))
    {:closed-owners (vec closed-owners)
     :plan (-> plan
               (update-in [:additions :slot] into options-fields)
               (update-in [:additions :fn-slot] #(conj (mapv adapt-member %) member))
               (update-in [:additions :fn-slot-version] #(into (mapv adapt-member %) (versions :fn-slot-id member (if activation [(declarations (transfer body))] stamp))))
               (update-in [:additions :input-binding] #(into (emitted-rows :id %) add-rows))
               (update-in [:additions :input-binding-version]
                          #(into (emitted-rows :input-binding-id %)
                                 (concat (when activation
                                           ;; Until its first list read the option has no caller.
                                           ;; Keep the declared nil default closed for that interval.
                                           (mapcat (fn [{:keys [id projection-path]}]
                                                     (versions :input-binding-id
                                                               {:id id :fn-id p :scope-path [] :target-path projection-path
                                                                :expression-kind "value" :value-present true :value nil}
                                                               [(declarations (first projection-path))])) source-rows))
                                         (mapcat (fn [r] (versions :input-binding-id r stamp)) source-rows)
                                         (mapcat (fn [r] (versions :input-binding-id (child r) (version-index (:id r)))) old))))
               (assoc-in [:mapping :binding-origins] (into updated (map (juxt address :id)) add-rows))
               (update :exceptions #(filterv (fn [e] (not= [:rename-projection-required :fn p] ((juxt :code :entity :id) e))) %)))}))


(defn fresh-option-records?
  "Ensure every new HTML declaration and version has an unoccupied identity."
  [source before after]
  (let [tables [:fn :fn-version :slot :fn-slot :fn-slot-version :input-binding :input-binding-version]
        new-rows (fn [table]
                   (let [previous (set (map :id (get-in before [:additions table])))]
                     (remove (comp previous :id) (get-in after [:additions table]))))
        new-names (keep #(when (:name %) ((juxt :namespace-id :name) %)) (new-rows :fn))
        old-names (set (map (juxt :namespace-id :name) (concat (:fn source) (get-in before [:additions :fn]))))]
    (and (= (count new-names) (count (set new-names))) (not-any? old-names new-names)
         (every? (fn [table]
                   (let [ids (map :id (get-in after [:additions table]))
                         occupied (set (map :id (table source)))]
                     (and (every? uuid? ids) (= (count ids) (count (set ids)))
                          (not-any? occupied (map :id (new-rows table)))))) tables))))


(defn public-page
  "Recover the four positional HTML options and retain the collection semantics
   of their archived list and concat operands."
  [source plan history trusted declaration]
  (let [unresolved {:code :rename-projection-required :entity :fn :id page}]
    (or (when (and declaration history (some #{unresolved} (:exceptions plan)))
          (try-proof
            (fn []
              (when-let [options (original-options history)]
                (let [native (add-concat-operand source plan declaration nil)
                      elements (literal-element-instances source native)
                      {:keys [closed-owners] candidate :plan} (public-operand-rows source elements options history plan nil)
                      target (migration/target-snapshot source candidate)
                      indexed (fn [rows] (into {} (map (juxt :id identity)) rows))
                      snapshot {:fns (indexed (:fn target)) :fields (indexed (:slot target))
                                :members (group-by :fn-id (:fn-slot target)) :bindings (group-by :fn-id (:input-binding target))}
                      public (fn [owner]
                               (get-in (compile/compile-stored (view/collect-frozen owner snapshot) owner trusted)
                                       [:analysis :public-input :root :fields]))
                      fields (public page)]
                  (when (and (fresh-option-records? source plan candidate)
                             (= (set (keys options)) (set (map :name fields)))
                             (not-any? :required-now? fields)
                             (every? #(not-any? :required-now? (public %)) closed-owners))
                    candidate))))))
        plan)))


(defn- absent-child-attrs
  [graph owner attrs children hiccup]
  (let [attribute (get-in graph [:binding-by-fn-slot [owner attrs]])
        list-row (get-in graph [:binding-by-fn-slot [owner children]])
        candidates (into {}
                         (keep (fn [{:keys [id ref-fn-id]}]
                                 (when (and (= [hiccup] (get-in graph [:fn-map ref-fn-id :parent-ids]))
                                            (nil? (get-in graph [:binding-by-fn-slot [ref-fn-id attrs]])))
                                   [[id] ref-fn-id])))
                         (get-in graph [:items-by-binding (:id list-row)]))]
    (when (and (map? (:value attribute)) (true? (:value-present attribute)) (:list-append list-row) (seq candidates))
      (let [names (:accepted (surface/surface-names owner graph))
            entries (surface/surface-entries owner graph)
            trace (fn [arguments]
                    (let [{:keys [complete? reads]} (routes/forwarding-origin-index graph owner (surface/translate-arguments entries arguments))]
                      (when complete?
                        (into #{}
                              (keep (fn [{:keys [reader origin]}]
                                      (let [{:keys [uses slot-id fn-id callbacks item-id]} reader]
                                        (when (and (= :absent (:kind origin)) (= attrs slot-id) (= fn-id (candidates uses))
                                                   (empty? callbacks) (nil? item-id))
                                          uses)))) reads))))
            missing (when-not (names :attrs) (trace {}))]
        (when (and (seq missing) (= (set (keys candidates)) missing)
                   (= missing (trace (zipmap (sort names) (repeatedly #(Object.))))))
          missing)))))


(defn replay-omitted-hiccup-attributes
  "Keep omitted child attributes local when the parent has its own attribute map."
  [source plan {:keys [graph latest cuts]} trusted]
  (let [hiccup (ids/fn-id "web.html" :hiccup)
        signature (get-in trusted [hiccup :signature])
        attrs (ids/slot-id hiccup :attrs)
        children (ids/slot-id hiccup :children)
        [branch & siblings] (:branch source)]
    (if (and graph (uuid? (:id branch)) (empty? siblings) (nil? (:base-branch-id branch)) (empty? (:branch-merge source))
             (= [hiccup #{} [:union :null [:map [:union :keyword :text] :any]]]
                [(:fn-id signature) (:effects signature) (get-in signature [:args :attrs])]))
      (let [original (graph latest)
            stamps (group-by :fn-id (:fn-version source))
            kinds [:input-binding :input-binding-version]
            target (migration/target-snapshot (select-keys source kinds)
                                              (update-vals (select-keys plan [:changes :additions]) #(select-keys % kinds)))
            emitted (into {} (map (juxt :id identity)) (:input-binding target))
            occupied (into #{} (map address) (:input-binding target))
            original-lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
            list-uses (scoped/list-uses source emitted original-lists (:id branch))]
        (reduce (fn [current {:keys [id parent-ids]}]
                  (let [[stamp & later] (stamps id)]
                    (if (and (= [hiccup] parent-ids) stamp (empty? later) (= (:id branch) (:branch-id stamp))
                             (nil? (:deleted-at stamp)))
                      (if-let [sites (absent-child-attrs original id attrs children hiccup)]
                        (if (and (every? list-uses (map first sites))
                                 (every? #(= sites (absent-child-attrs (graph %) id attrs children hiccup))
                                         (subseq cuts >= (:change-revision stamp))))
                          (let [rows (mapv (fn [site]
                                             (let [[scope path] (scoped/replay-address list-uses [site [attrs]])]
                                               {:id (migration/derived-id :archived-hiccup-omitted-attributes id scope)
                                                :fn-id id :scope-path scope :target-path path
                                                :expression-kind "value" :value-present true :value nil})) (sort sites))]
                            (if (some (comp occupied address) rows)
                              current
                              (install-projections current target rows [stamp])))
                          current)
                        current)
                      current))) plan (sort-by :id (vals (:fn-map original)))))
      plan)))


(defn- observed-readers
  "Each callback site must appear when its last edge becomes visible,
   and remain present at every later cut. A list item can arrive after
   the binding that introduces the callback."
  [{:keys [cuts graph]} owner writer starts]
  (let [birth (apply min-key #(.getTime %) (vals starts))
        grouped (group-by val starts)]
    (when (every? #(contains? cuts %) (keys grouped))
      (loop [expected #{} [cut & more] (subseq cuts >= birth)]
        (if cut
          (let [expected (into expected (map key) (grouped cut))]
            (when (= expected (positional-reads (graph cut) owner writer))
              (recur expected more)))
          expected)))))


(defn- historical-callback
  [{:keys [root graph projected list-paths target timeline]} {:keys [fn-id slot-id id ref-fn-id] :as spec} prefix]
  (let [writer (get-in graph [:binding-by-fn-slot [fn-id slot-id]])
        sites (when (= spec (select-keys writer (keys spec))) (positional-reads graph fn-id writer))
        [primary & others] (filter #(empty? (:uses %)) sites)
        scope (fn [site] (into [id] (first (scoped/replay-address @list-paths [(:uses site) []]))))
        event (fn [edge]
                (let [stamp (revisions/historical-event root (projected edge))]
                  (when (and stamp (= "ref" (:expression-kind stamp))
                             (= (:ref-fn-id stamp) (get-in target [:by-id edge :ref-fn-id])))
                    stamp)))
        edges (set (mapcat scope sites))
        versions (into {} (map (juxt identity event)) edges)
        source (conj prefix id)]
    (when (and primary (empty? others) (= ref-fn-id (:fn-id primary)) (< 1 (count sites))
               (every? some? (vals versions))
               (observed-readers @timeline fn-id writer
                                 (into {} (map (fn [site]
                                                 [site (last (sort (map (comp :created-at versions) (scope site))))])) sites)))
      (let [readers (for [site (disj sites primary)
                          :let [path (into prefix (scope site)) target-path [(:slot-id site)]]]
                      {:id (migration/derived-id :html-normalizer-callback normalize-owner path target-path)
                       :fn-id normalize-owner :scope-path path :target-path target-path
                       :expression-kind "projection" :value-present false
                       :projection-scope-path source :projection-path [(:slot-id primary)]})]
        (cond-> (vec readers)
          (empty? prefix)
          (conj {:id (migration/derived-id :html-normalizer-instance normalize-owner source (:slot-id primary))
                 :fn-id normalize-owner :scope-path source :target-path [(:slot-id primary)]
                 :value-present false :type-override-fn-id (ids/primitive-fn-id :any)}))))))


(defn normalizer-frame
  "Specialize the nested map and update-keys callbacks only under postwalk.
   Their independent callers keep their own field and callback contracts."
  [{:keys [target root projected origins installed original] :as ctx} trusted closure]
  (when (and (seq closure) (every? #(migration/same-edn? (installed %) (original %)) closure))
    (try-proof
      (fn []
        (let [context (view/collect-frozen normalize-owner target)
              {:keys [analysis]} (compile/analyze-stored context normalize-owner trusted)
              paths (group-by (comp :fn-id val) (:scopes analysis))
              groups (mapv (fn [{:keys [fn-id] :as spec}]
                             (let [[[prefix] & more] (paths fn-id)]
                               (when (and prefix (empty? more) (= (= normalize-owner fn-id) (empty? prefix)))
                                 (historical-callback ctx spec prefix)))) allocations)
              rows (vec (sort-by :id (apply concat groups)))
              steps (into {} (map (fn [id] [id (revisions/historical-event root (projected id))]))
                          (mapcat :scope-path rows))
              locations (map address rows)]
          (when (and (= :checked (:status analysis)) (every? seq groups)
                     (= (count rows) (count (set locations)))
                     (not-any? origins locations)
                     (not-any? #(or (projected (:id %)) (get-in target [:by-id (:id %)])) rows)
                     (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) (vals steps)))
            {:owner normalize-owner :input (get-in target [:fns normalize-owner :input-type-fn-id])
             :steps steps :events [(first (sort-by (juxt :created-at :id) (vals steps)))] :routes rows}))))))


(defn- option-activation
  [{:keys [timeline root projected histories]} options]
  (let [{:keys [cuts graph]} @timeline
        events (mapv #(revisions/historical-event root (projected (get-in % [:reader :item-id]))) (vals options))
        birth (:created-at (revisions/historical-event root (get-in histories [:fn page])))
        start (:created-at (first events))]
    (when (and birth start (= 4 (count events)) (every? #(= start (:created-at %)) events)
               (cuts birth) (cuts start) (not (pos? (compare birth start)))
               (every? (fn [cut]
                         (let [sites (option-sites (graph cut))]
                           (if (neg? (compare cut start)) (empty? sites) (= options sites))))
                       (subseq cuts >= birth)))
      (first (sort-by :id events)))))


(defn- lift-option
  "An existing writer at a nested reader supplies the new public option at
   the same call site. Only strip the exact suffix of the original read."
  [paths {:keys [scope-path target-path] :as row}]
  (if-let [[via field] (paths target-path)]
    (let [n (- (count scope-path) (count via))]
      (if (and (<= 0 n) (= via (subvec scope-path n)))
        (assoc row :scope-path (subvec scope-path 0 n) :target-path [field])
        row))
    row))


(defn- lift-page-writers
  [{:keys [list-paths origins projected root target graph]} plan options]
  (let [paths (into {} (map (fn [{:keys [reader field]}]
                              (let [path [(:slot-id reader)]
                                    [via] (scoped/replay-address @list-paths [(:uses reader) path])]
                                (require-option-evidence! (seq via))
                                [path [via field]]))) (vals options))
        lift (partial lift-option paths)
        rows (get-in plan [:additions :input-binding])
        moved (filterv #(not= % (lift %)) rows)
        ids (set (map :id moved))
        authored (filter #(contains? origins (address %)) moved)
        new-origins (into (apply dissoc origins (map address authored)) (map (juxt (comp address lift) :id)) authored)]
    (doseq [{:keys [id fn-id] :as row} moved]
      (let [prefix (:scope-path (lift row))
            owner (if (seq prefix) (get-in target [:by-id (peek prefix) :ref-fn-id]) fn-id)]
        (require-option-evidence!
          (and (or (= id (origins (address row)))
                   (and (= "projection" (:expression-kind row)) (= [] (:projection-scope-path row))
                        (not (contains? origins (address row)))
                        (some #(and (= [] (:scope-path %)) (= (:projection-path row) (:target-path %))
                                    (= id (migration/derived-id :lexical-read (:id %) (:scope-path row) (:target-path row))))
                              (get-in target [:bindings fn-id]))))
               (some #{page} (lookups/inheritance-chain* owner graph))
               (seq (projected id))
               (every? #(and (= root (:branch-id %)) (= (address row) (address %))) (projected id))))))
    (require-option-evidence! (= (count origins) (count new-origins)))
    (-> plan
        (assoc-in [:mapping :binding-origins] new-origins)
        (update-in [:additions :input-binding] #(mapv lift %))
        (update-in [:additions :input-binding-version] #(mapv (fn [r] (if (ids (:input-binding-id r)) (lift r) r)) %)))))


(defn- isolated-option-writers?
  [{:keys [timeline root projected]} plan options]
  (let [fields (into #{} (mapcat (fn [{:keys [field reader]}] [field (:slot-id reader)])) (vals options))
        touches? (fn [r] (some fields (concat (:target-path r) (:projection-path r))))
        rows (filter touches? (get-in plan [:additions :input-binding]))
        ids (set (map :id rows))]
    (and (every? (fn [{:keys [fn-id id] :as row}]
                   (and ((:root-only? @timeline) fn-id) (seq (projected id))
                        (every? #(and (= root (:branch-id %)) (= (address row) (address %))) (projected id))))
                 rows)
         (every? #(or (not (touches? %)) (ids (:input-binding-id %))) (get-in plan [:additions :input-binding-version])))))


(defn installed-page
  "Use the archived HTML constructors only when all four option reads first
   appear together and remain stable on the installed root."
  [{:keys [source graph root concat-operand] :as ctx} plan]
  (when (and concat-operand (= root (get-in source [:branch 0 :id])))
    (try-proof
      (fn []
        (let [options (option-sites graph)]
          (when-let [activation (when (isolated-option-writers? ctx plan options) (option-activation ctx options))]
            (let [lifted (lift-page-writers ctx plan options)
                  native (add-concat-operand source lifted concat-operand root)
                  elements (literal-element-instances source native)
                  candidate (:plan (public-operand-rows source elements options nil plan {:activation activation :list-paths @(:list-paths ctx)}))]
              {:plan candidate :options options :activation activation})))))))


(defn- route-literal
  [{:keys [graph stock target root histories projected member-events origins]} owner input id]
  (let [event (revisions/single-root-event root (get-in histories [:binding id]))
        field (:slot-id event)
        writer (get-in graph [:binding-by-fn-slot [owner field]])
        current (get-in target [:by-id id])
        saved (revisions/single-root-event root (projected id))
        [port & extra] (get-in stock [:by-id id :target-path])
        [member & others] (filter #(= port (:slot-id %)) (get-in stock [:members input]))]
    (when (and event saved (uuid? field) (= id (:id writer) (:binding-id event) (:input-binding-id saved))
               (= owner (:fn-id event) (:fn-id saved)) (= (:id event) (:id saved))
               (= (:created-at event) (:created-at saved)) (every? :value-present [event writer saved])
               (= [owner [] "value" true] (mapv current [:fn-id :scope-path :expression-kind :value-present]))
               (= (:target-path current) (:target-path saved))
               (some #{(:target-path current)} [[field] [port]])
               (= id (origins [[owner []] (:target-path current)]))
               (or (= [port] (:target-path current)) (not (origins [[owner []] [port]])))
               (every? #(migration/same-edn? (:value writer) (:value %)) [current saved event])
               (uuid? port) (empty? extra) member (empty? others) (nil? (:input-default member))
               (not (member-events (:id member))) (not-any? #(= port (:slot-id %)) (get-in target [:members input])))
      (let [trace (routes/literal-reader-index graph owner writer)
            [reader & more] (mapcat val (filter #(= id (:binding-id (key %))) (:readers-by-origin trace)))
            [[caller _ handler edge] & callbacks] (:callbacks reader)
            [first-use second-use] (:uses reader)
            renderer (get-in target [:by-id second-use :ref-fn-id])
            record (get-in target [:fns renderer :input-type-fn-id])
            [destination & duplicates] (filter #(= port (:slot-id %)) (get-in target [:members record]))
            joined (revisions/single-root-event root (member-events (:id destination)))
            via [first-use second-use]
            route-id (migration/derived-id :installed-page-option owner via port)]
        (when (and (:complete? trace) reader (empty? more) (empty? callbacks) (= caller owner)
                   (= handler (ids/fn-id "app.page" :html-page-handler) (get-in target [:by-id first-use :ref-fn-id]))
                   (= edge first-use) (= renderer (ids/fn-id "app.page" :html-page-rendered))
                   joined (empty? duplicates) (not (pos? (compare (:created-at joined) (:created-at event))))
                   (uuid? (:slot-id reader)) (string? (get-in target [:fields port :name]))
                   (some #(= port (migration/derived-id :public-html-field %)) [field (:slot-id reader)])
                   (= (get-in graph [:slot-map field :name]) (get-in graph [:slot-map (:slot-id reader) :name])
                      (get-in target [:fields port :name]))
                   (nil? (projected route-id)) (nil? (origins [[owner via] [port]])))
          {:event event :member member
           :route {:id route-id :fn-id owner :scope-path via :target-path [port]
                   :expression-kind "projection" :projection-scope-path [] :projection-path [port] :value-present false}
           :edit (when (not= [port] (:target-path current)) [id {:target-path [port]}])})))))


(defn installed-route
  "Derive the route through the actual callback writer. A lexical handler
   has a shorter path than the equivalent method-map declaration."
  [{:keys [target graph installed original] :as ctx} owner issues]
  (let [input (get-in target [:fns owner :input-type-fn-id])]
    (when (and input (= [(ids/fn-id "app.page" :html-page-route)] (get-in target [:fns owner :parent-ids]))
               (installed owner) (migration/same-edn? (installed owner) (original owner))
               (= {:names [] :accepted #{}} (surface/surface-names owner graph)))
      (let [ports (mapv #(route-literal ctx owner input (:id %)) issues)
            members (mapv :member ports)
            fields (set (map :slot-id members))
            positions (map :position members)]
        (when (and (every? some? ports) (= (count fields) (count issues))
                   (= #{"title" "head" "body" "scripts"} (set (map #(get-in target [:fields % :name]) fields)))
                   (= (count positions) (count (set positions)))
                   (not-any? (set positions) (map :position (get-in target [:members input]))))
          {:owner owner :input input :members members :events (mapv :event ports)
           :routes (mapv :route ports) :edits (into {} (keep :edit) ports)
           :births (zipmap (map :slot-id members) (map :event ports))})))))
