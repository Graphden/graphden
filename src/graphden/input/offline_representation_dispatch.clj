(ns graphden.input.offline-representation-dispatch
  "Restore representation dispatch at the original non-null branch."
  (:require
    [graphden.input.compile :as compile]
    [graphden.input.conditional-reads :as conditional]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.migration :as migration]
    [graphden.input.offline-form-captures :as form-captures]
    [graphden.input.offline-forwarded-defaults :as defaults]
    [graphden.input.offline-layout :as layout]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.type-expression-abi :as type-expression]
    [graphden.packages.records.ids :as ids]))


(def ^:private domain [:union :keyword :text [:list :any] [:map :keyword :any]])
(def ^:private render-route (ids/fn-id "app.routes" :partial-execute-result-inline))
(def ^:private selected (ids/fn-id "app.reprs" :_repr-render-selected))
(def ^:private typed (ids/fn-id "app.reprs" :_repr-render-typed))
(def ^:private safe-render (ids/fn-id "app.reprs" :_repr-render-safe))
(def ^:private value-type (ids/fn-id "app.reprs" :_repr-value-type))
(def ^:private dispatch (ids/fn-id "app.forms" :form-registry-target))
(def ^:private condition (ids/fn-id "core.logic" :if))
(def ^:private some-value (ids/fn-id "core.logic" :some?))


(defn- only-value-use?
  [graph target writer]
  (and writer (= [writer] (filterv #(= target (:ref-fn-id %)) (vals (:binding-by-fn-slot graph))))
       (not-any? #(= target (:ref-fn-id %)) (mapcat val (:items-by-binding graph)))
       (not-any? #(some #{target} (:parent-ids %)) (vals (:fn-map graph)))))


(defn- original-selector?
  [graph owner writer]
  (let [row (fn [id parent field] (get-in graph [:binding-by-fn-slot [id (ids/slot-id parent field)]]))
        parents #(get-in graph [:fn-map % :parent-ids])
        target (row selected safe-render :target)
        branch (row typed condition :then)
        missing (row typed condition :else)
        guard (:ref-fn-id (row typed condition :test))]
    (and (= [condition] (parents typed))
         (= [safe-render] (parents selected)) (= [dispatch] (parents owner))
         (= [some-value] (parents guard))
         (= [true nil] ((juxt :value-present :value) missing))
         (= owner (:ref-fn-id target)) (= selected (:ref-fn-id branch))
         (= value-type (:ref-fn-id writer) (:ref-fn-id (row guard some-value :value)))
         (= (:id writer) (get-in graph [:binding-by-fn-slot [owner (:slot-id writer)] :id]))
         (= "type-expr" (get-in graph [:slot-map (:slot-id writer) :name]))
         (only-value-use? graph owner target) (only-value-use? graph selected branch))))


(defn- original-readers
  [graph owner writer]
  (when (original-selector? graph owner writer)
    (let [trace (routes/reference-reader-index graph owner writer {})
          source? #(= (:id writer) (:binding-id (key %)))
          readers (into #{} (comp (filter source?) (mapcat val)) (:readers-by-origin trace))
          modes (into #{} (comp (filter source?) (mapcat val) (map :mode)) (:initializers trace))
          field (:slot-id (first readers))
          type-field (:slot-id writer)
          profiles (:profiles (form-captures/public-arguments graph owner))
          marker (Object.)]
      (when (and (:complete? trace) (= #{:value} modes) (= 3 (count readers)) (seq profiles)
                 (every? (fn [site]
                           (and (= :type-expr (:name site)) (= field (:slot-id site)) (not= field type-field)
                                (= (get-in graph [:slot-map field :type-fn-id])
                                   (get-in graph [:slot-map type-field :type-fn-id]))
                                (nil? (:item-id site)) (= 1 (count (routes/native-reader-slots graph site)))
                                (every? (fn [[_ args]]
                                          (routes/archived-reference-read? graph owner args [] writer site))
                                        profiles)
                                (every? #(routes/archived-supplied-read? graph owner {field %} field % (:uses site) site)
                                        [nil false marker])))
                         readers))
        (into #{} (map #(assoc % ::ordinary/default-source? true)) readers)))))


(defn- guarded-writer?
  [analysis implementations writer]
  (let [entries (into [] (comp (mapcat (comp vals :bindings val)) (filter #(= writer (:binding-id %)))) (:scopes analysis))]
    (and (seq entries)
         (every? (fn [{:keys [address reference] :as edge}]
                   (and (type-expression/nullable-type-expression? domain (:actual-type reference))
                        (conditional/non-null-read? analysis implementations (second (first address)) edge)))
                 entries))))


(defn- lexical-receivers
  [analysis type-field reads]
  (let [groups (group-by :scope-path reads)
        field (ffirst (map :target-path reads))
        forwarding (group-by :from (:input-routes analysis))
        receivers (reduce-kv
                    (fn [out path node]
                      (let [entry (descriptor/find-node (:configured-contract node) [field])
                            [[_ parent] donor] (:default-source entry)
                            relative (when (and (= [type-field] donor) (< (count parent) (count path)))
                                       (subvec path (count parent)))]
                        (if-let [[row] (get groups relative)]
                          (let [dest (some-> (layout/receiver-path analysis forwarding [render-route path] field) last first second)
                                relative-dest (when (and dest (< (count parent) (count dest)))
                                                (subvec dest (count parent)))]
                            (update out (:id row) (fnil conj #{}) relative-dest))
                          out)))
                    {} (:scopes analysis))]
    (when (and (= (count reads) (count receivers))
               (every? #(and (= 1 (count %)) (seq (first %))) (vals receivers)))
      (update-vals receivers first))))


(defn- connect-receivers
  [plan paths]
  (let [rows (fn [id-key entries]
               (mapv (fn [row]
                       (if-let [scope (paths (id-key row))]
                         (assoc row :scope-path scope)
                         row))
                     entries))]
    (-> plan
        (update-in [:additions :input-binding] (partial rows :id))
        (update-in [:additions :input-binding-version] (partial rows :input-binding-id))
        (update-in [:mapping :binding-origins] #(into {} (map (fn [[[[root uses] fields] id]]
                                                                [[[root (get paths id uses)] fields] id])) %)))))


(defn- compile-with-receivers
  [source plan trusted writer claim]
  (try
    (let [index (ordinary/index-target source plan)
          frozen (view/collect-frozen render-route index)
          {:keys [analysis implementations]} (compile/analyze-stored frozen render-route trusted)
          paths (when (guarded-writer? analysis implementations (:id writer))
                  (lexical-receivers analysis (:slot-id writer) (:reads claim)))]
      (when paths
        (let [connected (connect-receivers plan paths)
              target (ordinary/index-target source connected)
              {:keys [analysis]} (compile/compile-stored (view/collect-frozen render-route target) render-route trusted)]
          (when (= [:items] (mapv :name (get-in analysis [:public-input :root :fields])))
            connected))))
    (catch clojure.lang.ExceptionInfo error
      (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
        (throw error)))))


(defn replay
  "Keep the original dispatch reference, its version, and its three guarded readers."
  [source plan history trusted]
  (if-let [graph (when (:graph history) ((:graph history) (:latest history)))]
    (let [owner (get-in graph [:binding-by-fn-slot [selected (ids/slot-id safe-render :target)] :ref-fn-id])
          [writer & extra] (filter #(and (= owner (:fn-id %)) (= value-type (:ref-fn-id %))) (:binding source))]
      (if (and writer (empty? extra))
        (let [index (ordinary/index-target source plan)
              original (get-in index [:by-id (:id writer)])
              [claim] (when (= [owner [] [(:slot-id writer)] "ref" value-type]
                               (mapv original [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
                        (ordinary/inherited-capture-claims source index history original-readers [writer]))
              installed (when (and claim (empty? (:heirs claim)))
                          (ordinary/install-group source plan [claim] (constantly true)))]
          (or (when installed (compile-with-receivers source installed trusted writer claim)) plan))
        plan))
    plan))


(defn- receiver
  "The installed filter forwards its own field into the type reader.
   Place the writer on the filter, leaving that projection intact."
  [{:keys [target]} owner source {:keys [uses slot-id]}]
  (when (next uses)
    (let [path (pop uses)
          holder (get-in target [:by-id (peek path) :ref-fn-id])
          link (peek uses)
          [edge & more] (filter #(and (= [link] (:scope-path %)) (= [slot-id] (:target-path %)))
                                (get-in target [:bindings holder]))]
      (when (and holder (empty? more) (= holder (get-in target [:by-id link :fn-id]))
                 (= ["projection" [] [slot-id]]
                    ((juxt :expression-kind :projection-scope-path :projection-path) edge)))
        {:id (migration/derived-id :guarded-type-reader owner path slot-id)
         :fn-id owner :scope-path path :target-path [slot-id] :expression-kind "projection"
         :projection-scope-path [] :projection-path [source] :value-present false}))))


(defn- installed-dispatch
  [{:keys [target graph root projected origins] :as ctx} {:keys [fn-id slot-id id] :as writer}]
  (let [input (get-in target [:fns fn-id :input-type-fn-id])
        existing (get-in target [:members input])
        member {:id (ids/fn-slot-id input slot-id) :fn-id input :slot-id slot-id :position (count existing)}
        stamp (revisions/single-root-event root (projected id))
        readers (original-readers graph fn-id writer)
        rows (mapv (partial receiver ctx fn-id slot-id) (sort-by :uses readers))
        steps (into {} (map (fn [edge] [edge (revisions/single-root-event root (projected edge))]))
                    (mapcat :scope-path rows))
        batch (juxt :change-id :change-revision :created-at)]
    (when (and input stamp (:change-revision stamp) (= id (origins [[fn-id []] [slot-id]]))
               (= [id [] [slot-id] "ref" value-type]
                  (mapv stamp [:input-binding-id :scope-path :target-path :expression-kind :ref-fn-id]))
               (= (set (range (count existing))) (set (map :position existing)))
               (not-any? #(= slot-id (:slot-id %)) existing)
               (= 3 (count rows) (count (set (map :scope-path rows))))
               (every? #(and % (not (projected (:id %))) (not (origins [[fn-id (:scope-path %)] (:target-path %)]))) rows)
               (every? (fn [[edge event]]
                         (and (= edge (:input-binding-id event)) (= (batch stamp) (batch event))
                              (= "ref" (:expression-kind event))
                              (= (:ref-fn-id event) (get-in target [:by-id edge :ref-fn-id])))) steps))
      {:owner fn-id :input input :members [member] :routes rows :steps steps :events [stamp]})))


(defn- supplied-sites
  "Try bodies can receive named values that the old free-argument list
   did not enumerate. Match every original read, including repeated uses."
  [graph paths owner names]
  (let [markers (into {} (map #(vector % (Object.))) names)
        trace (routes/origin-cell-index graph owner markers)]
    (when (:complete? trace)
      (set (for [[origin reads] (:readers-by-origin trace)
                 [k marker] markers :when (identical? marker (:value origin))
                 reader reads]
             [k (scoped/replay-address paths [(:uses reader) [(:slot-id reader)]])])))))


(defn- installed-inputs
  [{:keys [graph list-paths target]} renderer frame]
  (let [aliases (mapv :slot-id (get-in graph [:fn-slots-by-fn renderer]))
        fields (select-keys (:fields target) aliases)
        names (mapv #(keyword (:name (fields %))) aliases)
        sites (supplied-sites graph @list-paths renderer names)
        actual (set (map (fn [{:keys [scope-path target-path projection-path]}]
                           [(keyword (:name (fields (first projection-path)))) [scope-path target-path]]) (:routes frame)))]
    (when (and (= 2 (count aliases)) (= #{:value :fn-id} (set names))
               (= (set names) (set (map first sites))) (= sites actual)
               (= (count sites) (count (:routes frame)))
               (every? #(and (:required %) (defaults/nullable-alias? %) (nil? (:org-id %))
                             (not (get-in target [:fields (defaults/optional-field-id (:id %))]))) (vals fields)))
      (into {} (map (fn [[id field]] [id (assoc field :id (defaults/optional-field-id id) :required false)])) fields))))


(defn- optional-execution
  "The wrapper reads a missing execution as nil. Its generated member
   borrows a required field from another owner, so keep the copy local."
  [{:keys [graph list-paths target]} {:keys [owner input members routes] :as frame}]
  (let [[{:keys [slot-id] :as member}] members
        field (get-in target [:fields slot-id])
        local (migration/derived-id :optional-execution owner slot-id)
        sites (supplied-sites graph @list-paths owner [:exec])]
    (when (and (= 1 (count members)) (= 2 (count routes))
               (nil? (:constraint frame)) (not-any? #(seq (get frame %)) [:slots :births :defaults :edits])
               (= ["exec" (ids/fn-id "core.refinements" :nullable-keyword-map) true nil]
                  (mapv field [:name :type-fn-id :required :org-id]))
               (:source-slot-id field) (nil? (get-in target [:fields local]))
               (every? #(= [slot-id] (:projection-path %)) routes)
               (= sites (set (map (fn [row] [:exec [(:scope-path row) (:target-path row)]]) routes))))
      (assoc frame :slots {local (assoc field :id local :required false)}
             :members [(assoc member :id (ids/fn-slot-id input local) :slot-id local :input-default {:value nil})]
             :routes (mapv #(assoc % :projection-path [local]) routes)))))


(defn- checked-renderer?
  [{:keys [graph list-paths target]} analyze writer offered owner]
  (when-let [analysis (analyze target owner)]
    (let [fields (get-in analysis [:public-input :root :fields])
          names (mapv :name fields)
          sites (supplied-sites graph @list-paths owner [:value :fn-id :exec])
          inputs (set (map first sites))]
      (and (guarded-writer? analysis nil writer)
           sites (= inputs (set names)) (= names (filterv inputs [:value :fn-id :exec]))
           (= sites (set (filter (comp inputs first) offered)))
           (every? #(false? (:required-now? %)) fields)))))


(defn replay-installed
  "Install the guarded dispatch and its enclosing try projections together.
   Validate direct reads and every specialization on the reconstructed plan."
  [{:keys [source graph target] :as ctx} plan {:keys [candidate install resolve-plan analyze approved?]}]
  (let [renderer (ids/fn-id "app.reprs" :render-value-repr)
        owner (get-in graph [:binding-by-fn-slot [selected (ids/slot-id safe-render :target)] :ref-fn-id])
        [writer & more] (filter #(= value-type (:ref-fn-id %)) (get-in graph [:bindings-by-fn owner]))
        family (conj (set (get-in graph [:children-by-fn renderer])) renderer)
        pending (set (map (juxt :code :id) (:exceptions plan)))]
    (or (when (and writer (empty? more) (pending [:cross-reference-input (:id writer)])
                   (every? #(pending [:rename-projection-required %]) family)
                   (every? approved? (conj family owner selected typed)))
          (when-let [dispatch-frame (installed-dispatch ctx writer)]
            (when-let [frame (candidate renderer)]
              (when-let [fields (installed-inputs ctx renderer frame)]
                (let [[wrapper & more] (keep candidate (sort (disj family renderer)))
                      execution (when (and wrapper (empty? more)) (optional-execution ctx wrapper))
                      offered (into (supplied-sites graph @(:list-paths ctx) renderer [:value :fn-id])
                                    (when execution (supplied-sites graph @(:list-paths ctx) (:owner execution) [:exec])))
                      support [dispatch-frame frame execution]
                      issues (filter (fn [{:keys [id code]}]
                                       (or (and (= code :cross-reference-input) (= (:id writer) id))
                                           (and (= code :rename-projection-required) (family id)))) (:exceptions plan))
                      trial (when execution (install target plan support issues))]
                  (when-let [result (when trial (defaults/install-defaults source trial target fields))]
                    (when-let [current (resolve-plan result)]
                      (when (every? (partial checked-renderer? current analyze (:id writer) offered) family)
                        result))))))))
        plan)))


(defn- same-blocked-dispatch?
  "A historical sort callback can be declared before its operands. Prove
   the same downstream failure and full set of observed reads on the parent
   with a fresh supplied cell, independently of this literal."
  [graph owner trace reads]
  (let [[parent & extra] (get-in graph [:fn-map owner :parent-ids])
        failure (fn [idx] (mapv (comp ex-data :error) (vals (:answers idx))))
        [error & others] (failure trace)]
    (when (and parent (empty? extra) (empty? others) (seq reads)
               (= :compile/invalid-lambda-params (:type error))
               (= [:pair] (:declared error) (:unknown error))
               (= (ids/fn-id "app.forms" :_dispatch-sort-key) (:fn-id error)))
      (let [marker (Object.)
            baseline (routes/origin-cell-index graph parent {:value marker})]
        (and (= [error] (failure baseline))
             (= (set reads) (set (mapcat val (filter #(identical? marker (:value (key %)))
                                                     (:readers-by-origin baseline))))))))))


(defn- literal-sites
  [graph paths owner {:keys [id target-path]} scope historical?]
  (let [writer (get-in graph [:binding-by-fn-slot [owner (first target-path)]])]
    (when (= id (:id writer))
      (let [trace (routes/literal-reader-index graph owner writer)
            reads (mapcat val (filter #(= id (:binding-id (key %))) (:readers-by-origin trace)))
            n (count scope)]
        (when (and (every? #(= scope (take n (:uses %))) reads)
                   (or (:complete? trace) (and historical? (same-blocked-dispatch? graph owner trace reads))))
          (set (map (fn [{:keys [uses slot-id]}]
                      [:value (scoped/replay-address paths [(subvec uses n) [slot-id]])]) reads)))))))


(defn- rendered-port
  [target parent analysis]
  (let [[leaf & others] (filter #(= :input-field (:kind %)) (vals (get-in analysis [:public-input :routes])))
        [[root scope] [field & extra]] (:address leaf)
        callee (get-in target [:by-id (peek scope) :ref-fn-id])
        [binding & more] (filter #(= [field] (:target-path %)) (get-in target [:bindings callee]))]
    (when (and (= :checked (:status analysis)) (= parent root) (seq scope) (empty? others) (empty? extra)
               (= [(ids/fn-id "app.reprs" :render-value-repr)] (get-in target [:fns callee :parent-ids]))
               (= "value" (get-in target [:fields field :name]))
               (= (ids/primitive-fn-id :any) (get-in target [:fields field :type-fn-id]))
               binding (empty? more) (= [] (:scope-path binding))
               (not-any? binding [:value-present :ref-fn-id :expression-kind :resolver-fn-id :type-override-fn-id]))
      [callee binding {:scope-path scope :target-path [field]}])))


(defn literal-frame
  "Use the installed parent's sole rendered input. A package upgrade can
   replace the anonymous calls in the reference image. Match the original
   port and every active read before moving the unchanged literal."
  [{:keys [target stock graph list-paths histories projected origins root timeline] :as ctx}
   row parent analysis closure]
  (when-let [[callee binding {:keys [scope-path target-path] :as edit}] (rendered-port target parent analysis)]
    (let [{owner :fn-id id :id} row
          approved (get-in stock [:by-id id])
          stamp #(revisions/historical-event root (projected %))
          source (revisions/historical-event root (get-in histories [:binding (:id binding)]))
          start (:created-at (stamp id))
          paths @list-paths
          sites (literal-sites graph paths owner row scope-path false)
          cuts (revisions/closure-cuts ctx closure)]
      (when (and start (cuts start) source (= [(:slot-id source)] (:target-path approved))
                 (migration/same-edn? (:value row) (:value approved))
                 (= id (origins [[owner []] (:target-path row)]))
                 (not (origins [[owner scope-path] target-path]))
                 (every? #(= start (:created-at (stamp %))) (conj scope-path (:id binding)))
                 (seq sites) (= sites (supplied-sites graph paths callee [:value]))
                 (every? (fn [cut]
                           (let [reads (literal-sites ((:graph @timeline) cut) paths owner row scope-path true)]
                             (or (= #{} reads) (= sites reads))))
                         (subseq cuts >= start)))
        {:owner owner :edits {id edit}}))))
