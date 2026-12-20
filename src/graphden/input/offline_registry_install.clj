(ns graphden.input.offline-registry-install
  "Recover the archived request handler's lexical reads, including state
   forwarded from a recursive call to a nested unary callback."
  (:refer-clojure :exclude [selector])
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-lexical-callbacks :as lexical]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private install-routes
  (mapv (partial ids/fn-id "app.registry") [:api-packages-install :api-packages-panel-install]))


(def ^:private update-routes
  (mapv (partial ids/fn-id "app.registry") [:api-packages-update :api-packages-panel-update]))


(def ^:private lookup (ids/fn-id "core.collections" :get))
(def ^:private fallback (ids/slot-id lookup :default))
(def ^:private hiccup (ids/fn-id "web.html" :hiccup))
(def ^:private children (ids/slot-id hiccup :children))
(def ^:private selector (ids/fn-id "app.registry" :_pkgv-resolved))
(def ^:private spec (ids/slot-id (ids/fn-id "app.registry" :semver-pick) :spec))
(def ^:private version-alias (ids/slot-id selector :pkg-version))


(defn- prove!
  [fact]
  (when-not fact
    (throw (ex-info "Unproved archived callback input" {:type ::unproved})))
  fact)


(defn- unique!
  [values]
  (let [[value & others] (distinct values)]
    (prove! (and value (empty? others)))
    value))


(defn- prefix?
  [prefix path]
  (and (<= (count prefix) (count path)) (= prefix (subvec path 0 (count prefix)))))


(defn- trace!
  [graph owner args]
  (let [entries (surface/surface-entries owner graph)
        result (routes/forwarding-origin-index graph owner (surface/translate-arguments entries args))]
    (prove! (:complete? result))
    (:reads result)))


(defn- use-path
  [lists {:keys [uses]}]
  (first (scoped/replay-address lists [uses []])))


(defn- read-key
  [lists reader]
  [(use-path lists reader) (:fn-id reader) (:slot-id reader)])


(defn- handler-reads
  "The exact request surface must route the same physical readers for
   omission, explicit nil and an independently supplied request."
  [{:keys [lists handler]} graph args]
  (group-by #(read-key lists (:reader %)) (trace! graph handler args)))


(defn- relay-origin
  "A type-only port can have many physical readers. Reconstruct the entire
   footprint of a supplied marker, then require a single actual writer."
  [{:keys [graph lists reads stamps]} [path owner field]]
  (let [port (get-in graph [:binding-by-fn-slot [owner field]])
        name (keyword (get-in graph [:slot-map field :name]))
        marker (Object.)]
    (prove! (and (uuid? (:type-override-fn-id port)) (not (:value-present port)) (nil? (:ref-fn-id port))
                 (ordinary/archived-writer-stamp stamps port)
                 (contains? (:accepted (surface/surface-names owner graph)) name)))
    (let [operand #(select-keys % [:item-id :item-owner :list-slot-id :item-position])
          expected (for [{:keys [origin reader]} (trace! graph owner {name marker})
                         :when (identical? marker (:value origin))]
                     [(update (read-key lists reader) 0 #(into path %)) (operand reader)])
          actual (for [[[uses :as key] entries] reads
                       :when (prefix? path uses)
                       entry entries
                       :when (= name (get-in entry [:reader :name]))]
                   [[key (operand (:reader entry))] (:origin entry)])]
      (prove! (and (seq expected) (= (frequencies expected) (frequencies (map first actual)))))
      (unique! (map second actual)))))


(defn- selector-origin
  [{:keys [graph lists reads]} path]
  (let [input-alias (get-in graph [:slot-map version-alias])
        selected (:readers (routes/supplied-reader-ownership graph selector :spec))
        matches (mapv (fn [reader]
                        (let [address (update (read-key lists reader) 0 #(into path %))
                              entries (get reads address)]
                          (prove! (= 1 (count entries)))
                          (:origin (first entries)))) selected)]
    (prove! (and (= spec (:source-slot-id input-alias)) (= "pkg-version" (:name input-alias))
                 (= 4 (count selected)) (= selected (:readers (routes/supplied-reader-ownership graph selector :pkg-version)))
                 (every? #(= :writer (:kind %)) matches)))
    (unique! matches)))


(defn- writer-source
  [{:keys [root lists raw index stamps before prefix]} {:keys [binding-id fn-id slot-id] :as origin} path]
  (let [writer (raw binding-id)
        scope (use-path lists origin)
        address [[root (into prefix scope)] [slot-id]]]
    (prove! (and (= :ref (:writer-kind origin)) (= [fn-id slot-id] ((juxt :fn-id :slot-id) writer))
                 (ordinary/archived-writer-stamp stamps writer)
                 (lexical/exact-stored-writer? index (:by-id index) writer)
                 (prefix? scope path)
                 (= fn-id (get-in before [:scopes (second (first address)) :fn-id]))
                 (= binding-id (get-in before [:scopes (second (first address)) :bindings address :binding-id]))))
    {:expression-kind "projection" :projection-scope-path scope :projection-path [slot-id]}))


(defn- omitted-value
  [trusted node field]
  (let [native (get-in node [:signature-source :base-fn-id])
        signature (get-in trusted [native :signature])
        abi (get-in signature [:physical-abi :arguments])
        value (cond
                (and (= [lookup fallback] [native field])
                     (= [lookup :get :any #{}] ((juxt :fn-id :name :return :effects) signature))
                     (= [fallback false] ((juxt :field-id :required) (:default abi))))
                nil

                ;; The native Hiccup constructor appends children with into.
                ;; An empty list contributes the same children as omission.
                (and (= [hiccup children] [native field])
                     (= [hiccup :hiccup #{}] ((juxt :fn-id :name :effects) signature))
                     (= [:list (:return signature)] (get-in signature [:args :children]))
                     (= [children false] ((juxt :field-id :required) (:children abi))))
                []

                :else (prove! false))]
    {:expression-kind "value" :value-present true :value value}))


(defn- occurrence
  [{:keys [root prefix handler before reads trusted mount-local?] :as context} {[[base scope] fields] :target}]
  (prove! (and (= base root) (prefix? prefix scope) (= 1 (count fields))))
  (let [path (subvec scope (count prefix))
        node (get-in before [:scopes scope])
        field (first fields)
        key [path (:fn-id node) field]
        [hit & others] (get reads key)
        _ (prove! (and (empty? others) (or (nil? hit) (ordinary/exact-list-reader? (:index context) (:graph context) (:reader hit)))))
        origin (or (:origin hit)
                   (if (and mount-local? (= [selector spec] [(:fn-id node) field]))
                     (selector-origin context path)
                     (relay-origin context key)))
        owner (if mount-local? root handler)
        destination (if mount-local? scope path)
        row {:id (migration/derived-id :archived-handler-read owner destination field)
             :fn-id owner :scope-path destination :target-path fields :value-present false}]
    (case (:kind origin)
      :absent (merge row (omitted-value trusted node field))
      :writer (let [source (writer-source context origin path)]
                (merge row (cond-> source mount-local? (update :projection-scope-path #(into prefix %)))))
      :positional (assoc row ::positional hit)
      (prove! false))))


(defn- parameter-source
  "Only a checked call site of the same original positional cell may
   supply the nested reader. Pick the shortest stable local route."
  [{:keys [root before prefix reads]} owner-path field {:keys [origin reader]}]
  (let [[outer inner & others] (:callbacks reader)
        [owner slot _ id] inner
        frame [root (into prefix owner-path)]
        closure (get-in before [:closures [frame [slot]]])
        fix (unique! (filter #(and (:recursive-parameters? %)
                                   (= (:parameter origin) (first (:parameters %))))
                             (vals (:closures before))))
        inputs (into #{} (keep #(when (= (:parameter %) (:parameter origin)) (:target %))) (:call-sites fix))
        sources (for [[[path _ sid] sites] reads
                      :when (and (= field sid) (prefix? owner-path path)
                                 (= [origin] (mapv :origin sites))
                                 (inputs [[root (into prefix path)] [field]]))]
                  (subvec path (count owner-path)))]
    (prove! (and (= outer (:edge origin)) (empty? others) (= 1 (count (:parameters closure)))
                 (= owner (get-in before [:scopes (second frame) :fn-id]))
                 (= id (get-in before [:scopes (second frame) :bindings [frame [slot]] :binding-id]))))
    (prove! (first (sort-by (juxt count identity) sources)))))


(defn- state-member-version
  [stamp member]
  (merge (select-keys stamp [:branch-id :change-id :change-revision :created-at :author-id :author-label])
         member {:fn-slot-id (:id member)
                 :id (migration/derived-id :archived-state-member (:id member) (:id stamp))}))


(defn- state-port
  "Keep the recursive parameter in its own frame. A closed local field
   forwards it to the inner callback without adding a public argument."
  [{:keys [raw stamps index plan] :as context} rows]
  (let [hits (map ::positional rows)
        [owner _ _ id] (unique! (map #(peek (get-in % [:reader :callbacks])) hits))
        writer (raw id)
        stamp (prove! (ordinary/archived-writer-stamp stamps writer))
        paths (map :scope-path rows)
        owner-path (unique! (map #(subvec % 0 (prove! (first (keep-indexed (fn [i x] (when (= id x) i)) %)))) paths))
        field (unique! (map (comp first :target-path) rows))
        source (unique! (map (partial parameter-source context owner-path field) hits))
        input (get-in index [:fns owner :input-type-fn-id])
        members (get-in index [:members input])
        input-alias (ids/slot-id input :captured-state)
        slot (assoc (select-keys (get-in index [:fields field]) [:type-fn-id :required])
                    :id input-alias :name "captured-state")
        member {:id (ids/fn-slot-id input input-alias) :fn-id input :slot-id input-alias
                :position (inc (reduce max -1 (map :position members)))}
        local {:id (migration/derived-id :archived-callback-state id input-alias)
               :fn-id owner :scope-path [] :target-path [input-alias] :expression-kind "projection"
               :projection-scope-path source :projection-path [field] :value-present false}
        existing (get-in index [:fields input-alias])
        same-name (filter #(= (:name slot) (get-in index [:fields (:slot-id %) :name])) members)]
    (prove! (and (= owner (:fn-id writer)) (uuid? input) (uuid? (:type-fn-id slot))))
    (if existing
      (let [installed (unique! same-name)]
        (prove! (and (= slot existing)
                     (= (dissoc member :position) (dissoc installed :position))
                     (= local (get-in index [:by-id (:id local)]))
                     (some #{(state-member-version stamp installed)} (get-in plan [:additions :fn-slot-version]))
                     (some #{(ordinary/projection-version stamp local)} (get-in plan [:additions :input-binding-version])))))
      (prove! (empty? same-name)))
    {:slot slot :member member :stamp stamp :local local :existing? (some? existing)
     :rows (mapv #(assoc (dissoc % ::positional) :expression-kind "projection"
                         :projection-scope-path owner-path :projection-path [input-alias]) rows)}))


(defn- analyze
  [index owner trusted]
  (:analysis (compile/analyze-stored (view/collect-frozen owner index) owner trusted)))


(defn- add-state-port
  [plan {:keys [slot member stamp existing?]}]
  (if existing?
    plan
    (-> plan
        (update-in [:additions :slot] conj slot)
        (update-in [:additions :fn-slot] conj member)
        (update-in [:additions :fn-slot-version] conj (state-member-version stamp member)))))


(defn- install
  [{:keys [root source plan index trusted before external stamp]} [claims port]]
  (let [staged (if port (add-state-port plan port) plan)
        target (ordinary/index-target source staged)
        rows (sort-by :id (concat (remove ::positional claims) (:rows port)))
        append #(ordinary/append-archived-projection %1 target stamp %2)
        local (if (and port (not (:existing? port)))
                (ordinary/append-archived-projection staged target (:stamp port) (:local port))
                staged)
        candidate (reduce append local rows)
        added (- (count (get-in candidate [:additions :input-binding])) (count (get-in plan [:additions :input-binding])))
        removed (set (map :target external))
        local-count (if (and port (not (:existing? port))) 1 0)]
    (prove! (= added (+ local-count (count removed)) (+ local-count (count rows))))
    (let [after (ordinary/index-target source candidate)
          owner (get-in port [:local :fn-id])]
      (when port
        (prove! (lexical/preserved-callbacks? (analyze index owner trusted) (analyze after owner trusted) #{})))
      (prove! (lexical/preserved-callbacks? before (analyze after root trusted) removed))
      candidate)))


(defn- cohort
  [root source plan history with-original trusted index before]
  (let [{:keys [graph cuts births]} history
        raw (into {} (map (juxt :id identity)) (:binding source))
        stamps {:branch (get-in source [:branch 0 :id]) :writers (group-by :binding-id (:binding-version source))
                :functions (group-by :fn-id (:fn-version source))}
        lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
        [from closure] (unique! (filter #(= [:request] (:parameters (val %))) (:closures before)))
        {:keys [binding-id to]} (unique! (filter #(= from (:from %)) (:dependencies before)))
        allocation (raw binding-id)
        handler (:ref-fn-id allocation)
        stamp (prove! (ordinary/archived-writer-stamp stamps allocation))
        mount-local? (some #{root} update-routes)
        handler-arguments (if mount-local? #{:request :spec} #{:request})
        context {:root root :source source :plan plan :before before :index index :trusted trusted
                 :lists (scoped/list-uses source (:by-id index) lists (:branch stamps))
                 :prefix (second to) :raw raw :handler handler :allocation allocation
                 :stamps stamps :stamp stamp :external (:external-captures closure) :mount-local? mount-local?}]
    (prove! (and (seq (:external context)) (uuid? handler)
                 (= (births handler) (births root) (:change-revision stamp))
                 (= handler (get-in before [:scopes (second to) :fn-id]))))
    (let [claims (with-original
                   (fn []
                     (unique! (for [cut (subseq cuts >= (births handler))
                                    :let [original (graph cut)
                                          _ (prove! (and (lexical/original-handler? original root allocation)
                                                         (= #{} (:accepted (surface/surface-names root original)))
                                                         (= handler-arguments (:accepted (surface/surface-names handler original)))))]
                                    args [{} {:request nil} {:request (Object.)}]
                                    :let [current (assoc context :graph original :reads (handler-reads context original args))]]
                                (let [claims (mapv (partial occurrence current) (:external context))
                                      positional (filterv ::positional claims)]
                                  (prove! (or (not mount-local?) (empty? positional)))
                                  [claims (when (seq positional) (state-port current positional))])))))]
      (install context claims))))


(defn- replay-mount
  [source history with-original trusted plan root]
  (try
    (let [index (ordinary/index-target source plan)
          before (analyze index root trusted)]
      (cohort root source plan history with-original trusted index before))
    (catch clojure.lang.ExceptionInfo error
      (let [kind (:type (ex-data error))]
        (if (or (= ::unproved kind) (contains? #{"input" "types" "compile"} (some-> kind namespace)))
          plan
          (throw error))))))


(defn replay
  "Recover each complete archived Registry install and update mount."
  [source plan history with-original trusted]
  (let [present (into #{} (map :id) (:fn source))
        installs (filterv present install-routes)
        mounts (into installs (filter present) update-routes)]
    (if (and (:graph history) (seq mounts))
      (let [values (try
                     (if (seq installs)
                       (ordinary/replay-reachable-value-captures source plan history with-original trusted installs)
                       plan)
                     (catch clojure.lang.ExceptionInfo error
                       (if (= "input" (some-> error ex-data :type namespace))
                         plan
                         (throw error))))]
        (reduce (partial replay-mount source history with-original trusted) values mounts))
      plan)))


(defn- relative-read
  "Move a handler read inside its direct child only if its source is
   inside that same child. No reference or caller literal is portable."
  [edge {:keys [scope-path target-path projection-scope-path expression-kind value value-present] :as row}]
  (prove! (and (= edge (first scope-path)) (< 1 (count scope-path)) (= 1 (count target-path))))
  (let [relative {:scope-path (subvec scope-path 1) :target-path target-path
                  :expression-kind expression-kind :value-present value-present}]
    (case expression-kind
      "projection" (do (prove! (= edge (first projection-scope-path)))
                       (assoc relative :projection-scope-path (subvec projection-scope-path 1)
                              :projection-path (:projection-path row)))
      "value" (do (prove! (and value-present (nil? value))) (assoc relative :value nil))
      (prove! false))))


(defn- child-reads
  [{:keys [bindings]} {:keys [fn-id id]}]
  (let [local (filter #(= id (first (:scope-path %))) (bindings fn-id))
        reads (set (map (partial relative-read id) local))]
    (prove! (and (seq reads) (= (count local) (count reads))
                 (some #(= "projection" (:expression-kind %)) reads)
                 (every? (fn [r]
                           (or (= "value" (:expression-kind r))
                               (= (:id r) (migration/derived-id :archived-handler-read fn-id (:scope-path r)
                                                                (first (:target-path r)))))) local)))
    reads))


(defn- child-shape
  [{:keys [bindings fns members]} owner]
  (let [row (fns owner)]
    [(:parent-ids row)
     (set (map :slot-id (members (:input-type-fn-id row))))
     (set (for [r (bindings owner)]
            (if (seq (:scope-path r))
              (dissoc r :id :fn-id)
              (:target-path r))))]))


(defn- shared-reads
  [{:keys [bindings fns] :as index} raw parent]
  (let [handlers (mapv #(unique! (keep :ref-fn-id (raw %))) install-routes)
        calls (mapv (fn [handler]
                      (unique! (filter #(and (empty? (:scope-path %))
                                             (= [parent] (:parent-ids (fns (:ref-fn-id %)))))
                                       (bindings handler)))) handlers)
        siblings (set (map :ref-fn-id calls))]
    (prove! (= 2 (count siblings)))
    {:siblings siblings
     :shape (unique! (map (partial child-shape index) siblings))
     :reads (unique! (map (partial child-reads index) calls))}))


(defn- bind-shared-reads
  [source plan trusted index owner reads stamp]
  (let [rows (for [{:keys [scope-path target-path] :as claim} reads]
               (assoc claim :fn-id owner
                      :id (migration/derived-id :archived-handler-read owner scope-path (first target-path))))
        candidate (reduce #(ordinary/append-archived-projection %1 index stamp %2) plan (sort-by :id rows))
        added (- (count (get-in candidate [:additions :input-binding])) (count (get-in plan [:additions :input-binding])))
        removed (set (map (fn [row] [[owner (:scope-path row)] (:target-path row)]) rows))]
    (prove! (= added (count rows) (count removed)))
    (prove! (lexical/preserved-partial-captures?
              (analyze index owner trusted) (analyze (ordinary/index-target source candidate) owner trusted) removed))
    candidate))


(defn- replay-child
  [source plan trusted index stamps writers {:keys [siblings reads]} owner]
  (let [local (writers owner)
        versions (mapv #(ordinary/archived-writer-stamp stamps %) local)
        family (mapcat (:functions stamps) (conj siblings owner))
        declared (set (for [row (get-in index [:bindings owner]) :when (empty? (:scope-path row))]
                        (first (:target-path row))))]
    (prove! (and (= (count family) (inc (count siblings)))
                 (every? #(and (nil? (:deleted-at %)) (= (:branch stamps) (:branch-id %))) family)
                 (unique! (map (juxt :change-id :change-revision) family))
                 (seq local) (every? some? versions)
                 (= declared (set (map :slot-id local)))
                 (every? (partial lexical/exact-stored-writer? index (:by-id index)) local)))
    (bind-shared-reads source plan trusted index owner reads (first (sort-by :id versions)))))


(defn replay-shared-installs
  "The API and panel independently recovered the same recursive installer
   reads. Recover them for single-use siblings with identical inherited
   fields and local projections. Keep the sibling's own argument writers."
  [source plan trusted]
  (let [parent (ids/fn-id "app.registry" :install-package)
        siblings (filter #(= [parent] (:parent-ids %)) (:fn source))]
    (if (< (count siblings) 3)
      plan
      (try
        (let [index (ordinary/index-target source plan)
              writers (group-by :fn-id (:binding source))
              {known :siblings :keys [shape] :as shared} (shared-reads index writers parent)
              uses (frequencies (keep :ref-fn-id (:binding source)))
              stamps {:branch (get-in source [:branch 0 :id]) :writers (group-by :binding-id (:binding-version source))
                      :functions (group-by :fn-id (:fn-version source))}
              targets (for [{:keys [id]} siblings
                            :when (and (not (known id)) (= 1 (uses id)) (= shape (child-shape index id)))]
                        id)]
          (reduce #(replay-child source %1 trusted index stamps writers shared %2) plan targets))
        (catch clojure.lang.ExceptionInfo error
          (if (= ::unproved (:type (ex-data error))) plan (throw error)))))))
