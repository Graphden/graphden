(ns graphden.input.offline-method-captures
  "Restore optional lexical arguments of a mounted dictionary callback."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.ambient-method :as method]
    [graphden.input.callback-map :as callback]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-callback-maps :as callbacks]
    [graphden.input.offline-method-readers :as methods]
    [graphden.input.offline-public-inputs :as public]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-secret-commands :as secrets]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(defn- source-address
  [links address]
  (loop [at address seen #{}]
    (when-not (seen at)
      (if-let [source (links at)]
        (recur source (conj seen at))
        at))))


(defn- capture-selector
  [fields analysis links lists {:keys [fn-id ref-fn-id id scope-path]} site]
  (let [[local path] (scoped/replay-address lists [(:uses site) [(:slot-id site)]])
        via (into scope-path local)
        at [[fn-id via] path]
        [[owner source] target :as address] (source-address links at)
        binding (get-in analysis [:scopes source :bindings address])
        local-owner (get-in analysis [:scopes source :fn-id])
        field (fields (first target))
        native (fields (first path))]
    (when (and (= id (first local)) (= fn-id owner) (nil? (:item-id site))
               (= (:fn-id site) (get-in analysis [:scopes via :fn-id]))
               (= ref-fn-id (:origin-fn-id binding))
               (or (and (= target path) (:host-selector? binding))
                   (and (uuid? local-owner) (= target [(ids/slot-id local-owner (:name site))])
                        (= (name (:name site)) (:name field) (:name native))
                        (= false (:required field) (:required native))
                        (= (:type-fn-id field) (:type-fn-id native))))
               (= callback/selector-id (get-in binding [:expression :fn-id])))
      [(str (:binding-id binding)) (first target)])))


(defn capture-selectors
  "Keep the callback keys and the direct-call anchors unchanged. Only a
   physical-key-first selector with a nil fallback can inherit the field."
  [row selected slot label source]
  (let [encoded (get-in row [:constraint 2])
        matches (filter #(selected (first %)) encoded)
        expected [["uuid" (str slot)] ["keyword" (name label)] nil]]
    (when (and (callback/packed? row) (seq selected) (not (contains? selected nil))
               (= (count selected) (count matches)) (= selected (set (map first matches)))
               (every? #(and (= 5 (count %)) (= expected (subvec % 1 4)) (string? (peek %))) matches))
      (:constraint (callback/pack row (mapv #(if (selected (first %)) (assoc % 3 [0 (str source)]) %) encoded))))))


(defn- restored-input
  [{:keys [graph target list-paths member-events]} caller handler writer analysis entry stamp]
  (let [{slot :slot-id label :ext-name} entry
        sites (routes/captured-readers graph caller label)
        links (into {} (map (juxt :from :source)) (:projections analysis))
        claims (mapv (partial capture-selector (:fields target) analysis links @list-paths writer) sites)
        selected (set (map first claims))
        [source & others] (distinct (map second claims))
        row (get-in target [:fns handler])
        input (:input-type-fn-id row)
        members (get-in target [:members input])
        member (when (uuid? source) (ids/fn-slot-id input source))]
    (when (and (seq sites) member (empty? others) (every? some? selected)
               (every? #(and (= slot (:slot-id %)) (= label (:name %))
                             (= [[caller (first (:target-path writer)) handler (:id writer)]] (:callbacks %))) sites)
               (= (name label) (get-in target [:fields slot :name]))
               (false? (get-in target [:fields slot :required]))
               (not-any? #(= source (:slot-id %)) members) (not (member-events member)))
      (when (callback/packed? row)
        {:selected selected :slot slot :label label :source source
         :frame {:input input :owner handler :events [stamp]
                 :members [{:id member :fn-id input :slot-id source :input-default {:value nil}
                            :position (inc (reduce max -1 (map :position members)))}]}}))))


(defn- inherited-versions
  [versions {:keys [selected slot label source]}]
  (let [changes (mapv #(capture-selectors % selected slot label source) versions)]
    (when (every? some? changes)
      (zipmap (map :id versions) changes))))


(defn- proposal
  [{:keys [graph target projected] :as ctx} {:keys [analyze add-frame]} versions]
  (let [[stamp :as history] (sort-by :created-at versions)
        handler (:fn-id stamp)
        [[id caller] & others] (callback/entries stamp)
        writer (get-in target [:by-id id])
        [entry & extra] (when (and caller (empty? others) (get-in graph [:fn-map caller]))
                          (surface/public-free-entries caller graph))
        event (last (sort-by :created-at (projected id)))
        change (juxt :branch-id :change-id :change-revision :created-at :author-id :author-label)]
    (when (and entry (empty? extra) (:captured? entry) (:optional? entry) (= handler (:via entry))
               (= caller (:fn-id writer)) (= handler (:ref-fn-id writer)) (seq (:scope-path writer))
               (= (:constraint (last history)) (get-in target [:fns handler :constraint]))
               (= (:scope-path writer) (:scope-path event)) (= (change event) (change stamp)))
      (when-let [analysis (analyze target caller)]
        (when-let [proof (restored-input ctx caller handler writer analysis entry stamp)]
          (when-let [updates (inherited-versions history proof)]
            (let [member (:frame proof)
                  trial (-> (add-frame target member)
                            (assoc-in [:fns handler :constraint] (updates (:id (last history)))))
                  labels (public/labels caller {(:source proof) (:ext-name entry)} (analyze trial caller))]
              (when (and (= 1 (count labels))
                         (= (conj (:scope-path writer) id) (:scope-path (first labels)))
                         (not (projected (:id (first labels)))))
                (let [label {:owner caller :adapter-stamps {(:id (first labels)) stamp} :routes labels}
                      final (add-frame trial label)
                      fields (get-in (analyze final caller) [:public-input :root :fields])]
                  (when (and (= [[(:ext-name entry) false]] (mapv (juxt :name :required) fields))
                             (= (mapv :ext-name (surface/public-free-entries handler graph))
                                (mapv :name (get-in (analyze final handler) [:public-input :root :fields]))))
                    {:owner handler :caller caller :constraint (updates (:id (last history))) :updates updates
                     :frames [member label]}))))))))))


(defn- restored-rename
  "The callback proof already verifies the full ordered public surface.
   Only discharge a rename for the unchanged installed declaration when
   the final field is exactly the caller's optional capture."
  [{:keys [installed original graph target]} {:keys [owner caller]}]
  (let [params (mapv keyword (get-in target [:fns owner :lambda-params]))
        [entry & more] (surface/public-free-entries caller graph)
        label (:ext-name entry)]
    (when (and (seq params) (= (count params) (count (set params)))
               (empty? more) (simple-keyword? label) (not (some #{label} params))
               (:optional? entry) (:captured? entry) (= owner (:via entry))
               (every? #(and (get installed %) (migration/same-edn? (installed %) (original %))) [caller owner])
               (= (conj params label) (mapv :ext-name (surface/public-free-entries owner graph))))
      {:entity :fn :code :rename-projection-required :id owner})))


(defn- restore-inputs
  [{:keys [target] :as ctx} plan {:keys [install] :as operations} targets]
  (let [groups (group-by :fn-id (get-in plan [:additions :fn-version]))
        proposals (keep (partial proposal ctx operations)
                        (filter #(every? callback/packed? %) (map groups (sort (or targets (keys groups))))))
        revise (fn [rows changes]
                 (mapv (fn [{:keys [id] :as row}]
                         (if-let [constraint (changes id)] (assoc row :constraint constraint) row)) rows))]
    (if (seq proposals)
      (-> (install target plan (mapcat :frames proposals) (keep (partial restored-rename ctx) proposals))
          (update-in [:changes :fn] revise (into {} (map (juxt :owner :constraint)) proposals))
          (update-in [:additions :fn-version] revise (into {} (mapcat :updates) proposals)))
      plan)))


(defn replay
  "Restore the outer input at the method's own activation. A later
   callback revision must prove the same anchored reads independently."
  [ctx plan operations]
  (restore-inputs ctx plan operations nil))


(defn- branch-handler?
  [handler]
  (or (= handler (ids/fn-id "app.branches" :merge-branch-handler))
      (contains? callbacks/comparison-handlers handler)))


(def ^:private inline-handler (ids/fn-id "app.secrets" :rotate-inline-binding-handler))


(defn- mount
  [{:keys [graph target list-paths installed original root] :as ctx} plan
   {:keys [trusted install closure resolve-plan analyze] :as ops} owner issues]
  (let [writer (get-in graph [:binding-by-fn-slot [owner method/method-port]])
        handler (:ref-fn-id writer)
        labels (filter :public-name (get-in target [:bindings handler]))
        branch? (branch-handler? handler)
        inline? (and (= handler inline-handler) (= owner (ids/fn-id "app.routes" :api-secret-binding-rotate))
                     (= ["/secret-bindings/:binding-id"]
                        (mapv :value (filter :value-present (get-in target [:bindings owner])))))
        params (if (callbacks/comparison-handlers handler) ["branch-row" "request" "default"] ["request" "default"])
        arguments (mapv keyword (conj params "limit"))
        [literal-issue & others] (remove #(= (:id writer) (:id %)) issues)]
    (when (and writer (some #(= (:id writer) (:id %)) issues) (= (or branch? inline?) (nil? literal-issue)) (empty? others)
               (= params (get-in target [:fns handler :lambda-params]))
               (= (count arguments) (count labels)) (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) [owner handler]))
      (when-let [scope (methods/method-scope graph @list-paths owner (:id writer) handler)]
        (when-let [nodes (not-empty (closure owner))]
          (let [stamp (last (sort-by (juxt :created-at :id) (revisions/closure-events ctx nodes)))
                cuts (subseq (revisions/closure-cuts ctx nodes) >= (:created-at stamp))
                literal (when literal-issue (methods/literal-frame ctx owner (:id literal-issue) {:scope scope :activation stamp}))
                source-of (when branch?
                            (let [links (into {} (map (juxt :from :source)) (:projections (analyze target handler)))]
                              (fn [id [via path]]
                                (when-let [[[root route] field] (source-address links [[id via] path])]
                                  (when (= id root) [route field])))))]
            (when (and (revisions/single-root-event root [stamp]) (or branch? inline? literal))
              (when-let [anchored (callbacks/install-anchored-request
                                    ctx (if literal (install target plan [literal] [literal-issue]) plan)
                                    trusted writer scope stamp cuts (mapv #(dissoc % :author-id :author-label) labels) source-of)]
                (when-let [mounted (if inline? (secrets/guard-inline-binding ctx anchored install) anchored)]
                  (when-let [updated (resolve-plan mounted)]
                    (let [result (restore-inputs updated mounted ops [handler])]
                      (when-not (identical? result mounted)
                        (when-let [after (:target (resolve-plan result))]
                          (let [a (analyze after owner)
                                b (analyze after handler)]
                            (when (and (= :checked (:status a) (:status b))
                                       (= [:limit] (mapv :name (get-in a [:public-input :root :fields])))
                                       (= arguments (mapv :name (get-in b [:public-input :root :fields]))))
                              result)))))))))))))))


(defn- anchored-handler?
  [target {:keys [id]}]
  (let [row (get-in target [:by-id id])
        handler (:ref-fn-id row)]
    (and (= [method/method-port] (:target-path row))
         (or (branch-handler? handler)
             (and (= ["request" "default"] (get-in target [:fns handler :lambda-params]))
                  (= 3 (count (filter :public-name (get-in target [:bindings handler])))))))))


(defn mount-requests
  "Restore a method literal and its handler together with the captured limit."
  [{:keys [target] :as ctx} plan {:keys [resolve-plan] :as ops}]
  (let [pending (group-by #(get-in target [:by-id (:id %) :fn-id])
                          (filter #(= :cross-reference-input (:code %)) (:exceptions plan)))
        eligible? (fn [[_ issues]]
                    (and (or (= 2 (count issues))
                             (and (= 1 (count issues))
                                  (let [handler (get-in target [:by-id (:id (first issues)) :ref-fn-id])]
                                    (or (= handler inline-handler) (branch-handler? handler)))))
                         (some (partial anchored-handler? target) issues)))]
    (first
      (reduce (fn [[current state :as prior] [owner issues]]
                (if-let [result (mount @state current ops owner issues)]
                  [result (delay (resolve-plan result))]
                  prior))
              [plan (delay ctx)] (sort-by key (filter eligible? pending))))))


(defn- checked-action?
  [target trusted caller owner]
  (try
    (let [frozen (view/collect-frozen caller target)]
      (when-let [{:keys [context trusted private-field]} (compile/prepare-request frozen caller trusted)]
        (let [analysis (:analysis (compile/compile-stored context caller trusted))
              fields (get-in analysis [:public-input :root :fields])]
          (and (= :checked (:status analysis))
               (= [[:end false :int]] (mapv (juxt :name :required-now? :type) fields))
               (not-any? #(= private-field (:origin-field-id %)) (vals (get-in analysis [:public-input :routes])))
               (= ["default" "request"] (get-in target [:fns owner :lambda-params]))))))
    (catch clojure.lang.ExceptionInfo error
      (when-not (#{"input" "types" "compile"} (some-> error ex-data :type namespace))
        (throw error)))))


(defn- action-support
  [{:keys [target member-events projected origins] :as ctx} writer scope stamp literal]
  (let [{caller :fn-id owner :ref-fn-id id :id} writer
        input (get-in target [:fns owner :input-type-fn-id])
        prior (get-in target [:members input])
        end (ids/slot-id (ids/fn-id "core.strings" :subs) :end)
        member (ids/fn-slot-id input end)
        via (conj scope id)
        label (migration/derived-id :public-root caller via [end])]
    (when (and (not (member-events member)) (not-any? #(= end (:slot-id %)) prior)
               (not (projected label)) (not (origins [[caller via] [end]]))
               (false? (get-in target [:fields end :required])))
      (let [port {:owner owner :input input :events [stamp]
                  :members [{:id member :fn-id input :slot-id end :position (inc (reduce max -1 (map :position prior)))}]}
            marker {:owner caller :adapter-stamps {label stamp}
                    :routes [{:id label :fn-id caller :scope-path via :target-path [end]
                              :value-present false :public-root true :public-name "end"}]}]
        (if literal
          (when-let [frame (methods/literal-frame ctx caller (:id literal) {:scope scope :activation stamp})]
            [port marker frame])
          [port marker])))))


(defn replay-form-action
  "Install the captured optional substring endpoint and the method literal
   together with the callback. Require the complete boot input signature."
  [{:keys [target graph installed original root] :as ctx} plan
   {:keys [install trusted resolve-plan family]} [method handler]]
  (let [caller (ids/fn-id "app.routes" method)
        owner (ids/fn-id "web.crud" handler)
        writer (get-in graph [:binding-by-fn-slot [caller method/method-port]])
        issues (filter #(and (= :cross-reference-input (:code %))
                             (= caller (get-in target [:by-id (:id %) :fn-id]))) (:exceptions plan))
        [literal & others] (remove #(= (:id writer) (:id %)) issues)
        end (ids/slot-id (ids/fn-id "core.strings" :subs) :end)]
    (or
      (when (and (= owner (:ref-fn-id writer)) (some #(= (:id writer) (:id %)) issues)
                 (= (= method :entity-update) (boolean literal)) (empty? others)
                 (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) [caller owner])
                 (= [[end :end true true]] (mapv (juxt :slot-id :ext-name :captured? :optional?)
                                                 (surface/public-free-entries caller graph)))
                 (= [[:default true] [:request false] [:end true]]
                    (mapv (juxt :ext-name :optional?) (surface/public-free-entries owner graph))))
        (when-let [nodes (not-empty (family caller))]
          (let [stamp (last (sort-by (juxt :created-at :id) (revisions/closure-events ctx nodes)))]
            (when (revisions/single-root-event root [stamp])
              (when-let [[trial scope] (callbacks/install-form-action ctx plan trusted writer nodes stamp end capture-selectors)]
                (when-let [support (action-support ctx writer scope stamp literal)]
                  (let [result (install target trial support (if literal [literal] []))]
                    (when-let [after (:target (resolve-plan result))]
                      (when (checked-action? after trusted caller owner) result)))))))))
      plan)))


(defn- checked-delete?
  [target trusted caller]
  (try
    (let [frozen (view/collect-frozen caller target)]
      (when-let [{:keys [context trusted private-fields]} (compile/prepare-references frozen caller trusted)]
        (let [analysis (:analysis (compile/compile-stored context caller trusted))]
          (and (= :checked (:status analysis))
               (= [[:default false :any]]
                  (mapv (juxt :name :required-now? :type) (get-in analysis [:public-input :root :fields])))
               (not-any? #(private-fields (:origin-field-id %)) (vals (get-in analysis [:public-input :routes])))))))
    (catch clojure.lang.ExceptionInfo error
      (when-not (#{"input" "types" "compile"} (some-> error ex-data :type namespace))
        (throw error)))))


(defn replay-delete-action
  "Keep the handler's direct inputs distinct from the mounted default."
  [{:keys [target graph installed original projected origins] :as ctx} plan
   {:keys [install trusted resolve-plan family]} [method handler]]
  (let [caller (ids/fn-id "app.routes" method)
        owner (ids/fn-id "web.crud" handler)
        writer (get-in graph [:binding-by-fn-slot [caller method/method-port]])
        issues (group-by (juxt :code :id) (:exceptions plan))
        [rename & others] (issues [:rename-projection-required owner])]
    (or
      (when (and rename (empty? others) (= owner (:ref-fn-id writer))
                 (= 1 (count (issues [:cross-reference-input (:id writer)])))
                 (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) [caller owner])
                 (= [[:default true true]]
                    (mapv (juxt :ext-name :optional? :captured?) (surface/public-free-entries caller graph)))
                 (= [[:storage-query false] [:request false] [:default true]]
                    (mapv (juxt :ext-name :optional?) (surface/public-free-entries owner graph))))
        (when-let [nodes (not-empty (family caller))]
          (when-let [[trial stamp marker] (callbacks/install-delete ctx plan trusted writer nodes)]
            (when-not (or (projected (:id marker)) (origins [[caller (:scope-path marker)] (:target-path marker)]))
              (let [frame {:owner caller :adapter-stamps {(:id marker) stamp} :routes [marker]}
                    result (install target trial [frame] [rename])]
                (when (checked-delete? (:target (resolve-plan result)) trusted caller) result))))))
      plan)))
