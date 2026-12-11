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
    [graphden.types.check :as check]))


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


(defn- evidence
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


(defn- add-rows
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
                                      (let [[read & more] (by-site (:item operand))
                                            origin (:origin read)
                                            writer (get owned (:binding-id origin))]
                                        (when (and writer (= owner (:fn-id origin)) (= :writer (:kind origin))
                                                   (= reader (:reader read)) (empty? more)
                                                   (= [read] (by-origin (:id writer))))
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
                                     (when-let [proof (evidence source history original (:id root) list-uses %)]
                                       (assoc proof :fragments fragments))))) allocations)))))


(defn- snapshot-with-bindings
  [snapshot rows]
  (update snapshot :bindings #(merge-with into % (group-by :fn-id rows))))


(defn- enclosing-checks?
  [snapshot additions trusted instance]
  (let [updated (snapshot-with-bindings snapshot additions)
        analyze (fn [owner rows] (compile/analyze-stored (view/collect-frozen owner rows) owner trusted))
        address (fn [root] [[root []] [(ids/slot-id (ids/fn-id "core.collections" :postwalk) :f)]])]
    (every? (fn [owner]
              (let [before (:analysis (analyze owner snapshot))
                    after (:analysis (analyze owner updated))
                    signature #(select-keys (get-in % [:scopes [] :signature]) [:return :effects])]
                (and (= :checked (:status before) (:status after))
                     (= (signature before) (signature after))
                     (= (:dependencies before) (:dependencies after))
                     (= (set (keys (:scopes before))) (set (keys (:scopes after))))
                     (if instance
                       (let [call (address owner)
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
          (fn [{:keys [fn-id name namespace] :as definition}]
            (if (or fn-id (not (string? namespace)) (not (simple-keyword? name)))
              definition
              (let [id (ids/fn-id namespace name) abi (get-in trusted [id :signature])]
                (cond-> definition
                  (= [id namespace name] ((juxt :fn-id :namespace :name) abi)) (assoc :fn-id id)))))))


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
              proposed (reduce-kv (fn [p k row] (add-rows p target [row] (stamps k))) plan projections)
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
                                                (add-rows p target rows [stamp])))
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
                        (add-rows installed target rows [(:stamp outer)])))))))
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


(defn- asset-graph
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
        local-fn (fn [role parent input-from]
                   (assoc (stored (fns role)) :id (private-id role) :name (str "_private-assets-" (name role))
                          :parent-ids [(fns parent)] :input-type-fn-id (:input-type-fn-id (stored (fns input-from)))))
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
                  (assoc (merge (dissoc r :parent-ids :org-id :namespace-id :kind) historic)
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
    (when (and (every? some? nv) (every? (fn [w] (= historic (select-keys (allocation-stamp source branch w) (keys historic)))) (vals edges))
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
