(ns graphden.input.offline-validation-inputs
  "Restore parsed requests shared by validation and an installed try body."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-callback-maps :as callbacks]
    [graphden.input.offline-public-inputs :as public]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-record-updates :as updates]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(defn- projection
  [owner source [via path]]
  {:id (migration/derived-id :public-reader owner via path) :fn-id owner
   :scope-path via :target-path path :expression-kind "projection"
   :value-present false :projection-scope-path [] :projection-path [source]})


(defn- parsed-reader
  [{:keys [graph target]} owner parsed]
  (let [writer (get-in graph [:binding-by-fn-slot [owner parsed]])
        {:keys [complete? reads]} (routes/reference-reader-index graph owner writer {})
        [{:keys [reader origin]} & more] reads
        [apply-id body :as via] (:uses reader)
        edge (get-in target [:by-id body])
        callee (get-in target [:by-id apply-id :ref-fn-id])]
    (when (and complete? reader (empty? more) (= (:id writer) (:binding-id origin))
               (= 2 (count via)) (= :parsed (:name reader))
               (= [[callee (first (:target-path edge)) (:fn-id reader) body]] (:callbacks reader))
               (= (:fn-id reader) (:ref-fn-id edge))
               (some #(and (:public-root %) (= "parsed" (:public-name %))
                           (= [body] (:scope-path %)) (= [(:slot-id reader)] (:target-path %)))
                     (get-in target [:bindings callee])))
      (projection owner parsed [via [(:slot-id reader)]]))))


(defn- stable-steps
  [{:keys [projected root]} rows]
  (let [ids (set (mapcat :scope-path rows))
        steps (into {} (map (fn [id] [id (revisions/single-root-event root (projected id))])) ids)]
    (when (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) (vals steps))
      steps)))


(defn- supplied
  [{:keys [graph list-paths]} owner label]
  (let [sites (:readers (routes/supplied-reader-ownership graph owner label))]
    (when (and (seq sites) (every? #(and (seq (:uses %)) (empty? (:callbacks %))) sites))
      (set (map #(scoped/replay-address @list-paths [(:uses %) [(:slot-id %)]]) sites)))))


(defn- history
  [{:keys [histories root projected]} bindings]
  (let [versions (fn [id] (sort-by :created-at (get-in histories [:binding id])))
        events (mapcat (comp versions :id) bindings)]
    (when (and (every? #(revisions/historical-event root [%]) events)
               (every? (fn [{:keys [id ref-fn-id]}]
                         (let [rows (versions id)]
                           (and (seq rows) (= ref-fn-id (:ref-fn-id (last rows)))
                                (= (count rows) (count (set (map :created-at rows))))
                                (every? #(and (= id (:binding-id %)) (uuid? (:ref-fn-id %)) (not (:value-present %))) rows)
                                (migration/same-edn? (mapv #(migration/path-binding {} % true) rows)
                                                     (vec (sort-by :created-at (projected id))))))) bindings))
      (vec (sort-by (juxt :created-at :id) events)))))


(defn- proposal
  [{:keys [target origins] :as ctx} owner input members request-routes fallback events]
  (let [by-name (into {} (map (fn [m] [(get-in target [:fields (:slot-id m) :name]) (:slot-id m)])) members)
        reads (supplied ctx owner :default)
        request (supplied ctx owner :request)
        parsed (parsed-reader ctx owner (by-name "parsed"))
        extra (mapv (partial projection owner fallback) (sort reads))
        rows (into (conj request-routes parsed) extra)
        steps (stable-steps ctx rows)]
    (when (and parsed steps (seq reads) (uuid? fallback)
               (not (some #{fallback} (vals by-name))) (= #{[fallback]} (set (map second reads)))
               (= (set (map (comp first :scope-path) request-routes)) (set (map ffirst request)))
               (every? #(and (= "projection" (:expression-kind %)) (= 1 (count (:scope-path %)))
                             (= [] (:projection-scope-path %)) (= [(by-name "request")] (:projection-path %))) request-routes)
               (not-any? #(or (get-in target [:by-id (:id %)])
                              (origins [[owner (:scope-path %)] (:target-path %)])) rows))
      (let [birth (first (sort-by (juxt :created-at :id)
                                  (map #(last (sort-by (juxt :created-at :id) (map steps (:scope-path %)))) extra)))]
        {:owner owner :input input :routes rows :steps steps :events events :births {fallback birth}
         :members (conj (mapv #(update % :position inc) members)
                        {:id (ids/fn-slot-id input fallback) :fn-id input :slot-id fallback :position 3})}))))


(defn frame
  "Use the pinned request routes, but derive default reads from the installed
   list occurrences. Keep both versions of the original validation test."
  [{:keys [graph installed original target stock timeline] :as ctx} owner issues]
  (when (and (= 2 (count issues)) (installed owner) (migration/same-edn? (installed owner) (original owner)))
    (let [input (get-in stock [:fns owner :input-type-fn-id])
          local (get-in target [:members input])
          known (set (map :id local))
          members (remove #(known (:id %)) (get-in stock [:members input]))
          field #(get-in target [:fields (:slot-id %) :name])
          bindings (nth (installed owner) 3)
          extra (filterv #(not (get-in target [:by-id (:id %)])) (get-in stock [:bindings owner]))]
      (when (and (= input (get-in target [:fns owner :input-type-fn-id]))
                 (= 5 (count bindings)) (= 3 (count local) (count members) (count extra))
                 (= #{"test" "then" "else"} (set (map field local)))
                 (= #{"parsed" "validation" "request"} (set (map field members)))
                 (= #{3 4 5} (set (map :position members)))
                 (= (set (map :id issues)) (set (map :id (filter #(#{"parsed" "validation"} (field %)) bindings))))
                 ((:root-only? @timeline) owner))
        (let [[fallback request :as entries] (surface/public-free-entries owner graph)]
          (when (and (= [:default :request] (mapv :ext-name entries)) (:optional? fallback) (not (:optional? request)))
            (when-let [events (history ctx bindings)]
              (proposal ctx owner input members extra (:slot-id fallback) events))))))))


(def owner (ids/fn-id "app.mcp" :_mcp-exec-validation))
(def producer (ids/fn-id "app.mcp" :_mcp-exec-parsed))


(defn- observations
  [graph writer closure]
  (let [binding (get-in graph [:binding-by-fn-slot [owner (:slot-id writer)]])]
    (when (= writer binding)
      (let [trace (routes/reference-reader-index graph owner binding {})
            [[origin readers] & more] (seq (:readers-by-origin trace))]
        (when (and (:complete? trace) (every? closure (:frame-fn-ids trace))
                   (empty? more) (seq readers) (= (:id writer) (:binding-id origin))
                   (= producer (:ref-fn-id binding)) (empty? (:uses origin)))
          (assoc (public/observed-reads graph owner {}) :parsed (set readers)))))))


(defn- activation
  "Only publish at an actual operand edit. The current public and lexical
   reads must agree at every subsequent change in the reachable graph."
  [{:keys [timeline root] :as ctx} closure writer expected switched]
  (let [events (revisions/closure-events ctx closure)
        graph (:graph @timeline)
        matches? (fn [cut]
                   (try
                     (= expected (observations (graph cut) writer closure))
                     (catch clojure.lang.ExceptionInfo error
                       (when-not (= ::routes/unsupported (:type (ex-data error))) (throw error)))))
        start (last (take-while matches? (sort #(compare %2 %1) (distinct (map :created-at events)))))
        [event & extra] (filter #(= start (:created-at %)) events)]
    (when (and event (empty? extra) (:item-id event) (revisions/historical-event root [event])
               (= event (get-in switched [(:item-id event) :reader-event])))
      event)))


(defn projections
  [{:keys [graph list-paths] :as ctx} closure writer analysis switched]
  (when-let [{:keys [names parsed] :as observed} (observations graph writer closure)]
    (when (= [:storage-query :request] (mapv second names))
      (when-let [rows (public/captured-record-projections analysis @list-paths owner (:slot-id writer) :parsed parsed)]
        (when-let [stamp (activation ctx closure writer observed switched)]
          [rows stamp])))))


(defn shared-request
  "The validator is also called through a stored reference. Expose one
   ordinary request port at the root for both direct and nested callers."
  [labels slot writer]
  (let [{requests true other false} (group-by #(= [slot] (:target-path %)) labels)
        [leader & extra] requests]
    (when (and leader (empty? extra) (= "request" (:public-name leader))
               (:public-root leader) (= owner (:fn-id leader))
               (= [writer] (:scope-path leader)) (nil? (:expression-kind leader)))
      (conj (vec other) (projection owner slot [[writer] [slot]])))))


(def execute-tool (ids/fn-id "app.mcp" :_mcp-tool-execute))


(defn- only
  [[one & more]]
  (when (empty? more) one))


(defn inherited-row
  "Resolve the else branch by identity. The fallback's specialization
   inherits the same nullable row as its single parent. Keep the missing
   annotation in the return-type origin for the original version."
  [{:keys [root histories target stock installed original]} plan]
  (let [run (ids/fn-id "app.mcp" :_mcp-exec-run)
        parent (ids/fn-id "app.execution" :_execute-fn-row)
        apply-id (ids/fn-id "app.execution" :_execute-apply)
        branch (ids/binding-id run (ids/slot-id (ids/fn-id "core.logic" :if) :else))
        caller (get-in target [:by-id branch :ref-fn-id])
        field (ids/slot-id apply-id :fn-row)
        edge (when caller (ids/binding-id caller field))
        writer (get-in target [:by-id edge])
        child (:ref-fn-id writer)
        result (get-in target [:fns parent :return-type-fn-id])
        version #(revisions/single-root-event root (get-in histories [:fn %]))
        event (revisions/single-root-event root (get-in histories [:binding edge]))
        stable? (fn [id]
                  (let [birth (version id)]
                    (and birth (= id (:fn-id birth)) (installed id)
                         (migration/same-edn? (installed id) (original id))
                         (not (pos? (compare (:created-at birth) (:created-at event)))))))
        definition (only (filter #(= child (:id %)) (get-in plan [:changes :fn])))
        current (only (filter #(= child (:fn-id %)) (get-in plan [:changes :fn-version])))]
    (when (and event (uuid? child) (uuid? result) (every? stable? [caller parent child result])
               (= [apply-id] (get-in target [:fns caller :parent-ids]))
               (= [parent] (get-in target [:fns child :parent-ids]))
               (= [edge caller field child] (mapv event [:binding-id :fn-id :slot-id :ref-fn-id]))
               (= [caller [] [field] "ref"] (mapv writer [:fn-id :scope-path :target-path :expression-kind]))
               (= result (:return-type-fn-id (version parent)) (get-in stock [:fns child :return-type-fn-id]))
               definition current (= (:id current) (:id (version child)))
               (not-any? :return-type-fn-id [definition current (version child) (get-in target [:fns child])])
               (not (get-in plan [:mapping :return-type-origins child])))
      (let [attach (fn [id rows] (mapv #(cond-> % (= id (:id %)) (assoc :return-type-fn-id result)) rows))]
        [child (assoc-in target [:fns child :return-type-fn-id] result)
         (-> plan
             (update-in [:changes :fn] (partial attach child))
             (update-in [:changes :fn-version] (partial attach (:id current)))
             (assoc-in [:mapping :return-type-origins child]
                       {:source-type-fn-id nil :target-type-fn-id result :source-versions {(:id current) nil}}))]))))


(defn tool-activation
  "The trace reader previously exposed extra condition arguments. Date
   its callers' shared public labels at the first uninterrupted agreement
   of both the names and the physical reads of the full group."
  [{:keys [timeline graph root] :as ctx} closure owners]
  (let [events (revisions/closure-events ctx closure)
        cuts (into (sorted-set) (map :created-at) events)
        ordered (sort owners)
        graph-at (:graph @timeline)
        snapshot (fn [g] (mapv #(public/observed-reads g % {}) ordered))
        current (snapshot graph)
        matches? #(= current (snapshot (graph-at %)))
        start (last (take-while matches? (rseq (vec cuts))))
        batch (filter #(= start (:created-at %)) events)]
    (when (and (seq batch) (every? #(revisions/single-root-event root [%]) batch)
               (apply = (map (juxt :change-id :change-revision :author-id :author-label) batch)))
      (first (sort-by :id batch)))))


(def ^:private execution (partial ids/fn-id "app.execution"))
(def ^:private http-validator (execution :_execute-validation-http))
(def ^:private http-execute (execution :execute))
(def ^:private handler (execution :execute-handler))


(defn- http-observation
  [graph id writers]
  (try
    (assoc (public/observed-reads graph id {})
           :references (update-vals writers #(set (paths/original-reads graph %))))
    (catch clojure.lang.ExceptionInfo e
      (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data e))) (throw e)))))


(defn- http-activation
  [{:keys [timeline graph root] :as ctx} family id writers switched]
  (let [at (:graph @timeline)
        expected (http-observation graph id writers)
        matches? #(= expected (http-observation (at %) id writers))]
    (when (and expected (= [[:storage-query false] [:request false]]
                           (mapv (comp vec rest) (:names expected))))
      (let [cut (last (take-while matches? (reverse (revisions/closure-cuts ctx family))))
            [event & extra] (filter #(= cut (:created-at %)) (revisions/closure-events ctx family))]
        (when (and event (empty? extra) (:item-id event) (revisions/historical-event root [event])
                   (= event (get-in switched [(:item-id event) :reader-event])))
          [event (:references expected)])))))


(defn- rebase-export
  [id edge row]
  (let [via (into [edge] (:scope-path row))
        key (if (:public-name row) :public-root :public-reader)]
    (cond-> (assoc row :id (migration/derived-id key id via (:target-path row))
                   :fn-id id :scope-path via)
      (:projection-path row) (update :projection-scope-path #(into [edge] %)))))


(defn- checked-http
  [{:keys [target projected]} {:keys [analyze add-frame]} candidate-frame stamp]
  (let [{id :owner :keys [routes]} candidate-frame
        ids (set (map :id routes))]
    (when (and (seq ids) (= (count routes) (count ids))
               (not-any? #(or (projected %) (get-in target [:by-id %])) ids))
      (let [result (add-frame target candidate-frame)
            a (analyze result id)]
        (when (and (= :checked (:status a))
                   (= [[:storage-query true] [:request false]]
                      (mapv (juxt :name :required) (get-in a [:public-input :root :fields]))))
          [(assoc candidate-frame :adapter-stamps (zipmap ids (repeat stamp))) result])))))


(defn- http-validation
  [{:keys [target graph list-paths] :as ctx} {:keys [candidate add-frame analyze] :as ops} row stamp readers]
  (when-let [candidate-frame (candidate http-validator)]
    (let [slot (first (:target-path row))
          [request & extra] (:routes candidate-frame)
          a (analyze (add-frame target candidate-frame) http-validator)
          captures (public/captured-record-projections a @list-paths http-validator slot :parsed readers)]
      (when (and (seq captures) request (empty? extra)
                 (= [(:id row)] (:scope-path request))
                 (= (:target-path request) (:projection-path request)))
        (let [local (update candidate-frame :routes into captures)
              checked (analyze (add-frame target local) http-validator)
              entries (surface/public-free-entries http-validator graph)
              exports (public/supplied-labels http-validator entries checked graph @list-paths)]
          (when (and (seq exports) (every? :public-root exports)
                     (= ["storage-query"] (keep :public-name exports)))
            (checked-http ctx ops (update local :routes into exports) stamp)))))))


(defn- same-validation?
  "Both arms changed from the open validator to its HTTP specialization
   together. Share only if each archived pair is the same unmodified call."
  [{:keys [projected root]} then validation]
  (let [events #(sort-by :created-at (projected (:id %)))
        versions (events validation)
        shape (juxt :branch-id :change-id :change-revision :created-at :ref-fn-id)]
    (and (= [(execution :_execute-validation) http-validator] (mapv :ref-fn-id versions))
         (= (mapv shape versions) (mapv shape (events then)))
         (every? #(and (= root (:branch-id %)) (= [] (:scope-path %))
                       (= "ref" (:expression-kind %))
                       (not-any? some? (map % [:deleted-at :type-override-fn-id :required :resolver-fn-id :terminal])))
                 (concat versions (events then))))))


(defn- execute-frame
  [{:keys [target list-paths projected root member-events] :as ctx} ops validator stamp writers reads]
  (let [{:keys [parsed validation]} writers
        input (get-in target [:fns http-execute :input-type-fn-id])
        existing (get-in target [:members input])
        field #(first (:target-path %))
        conditional (ids/fn-id "core.logic" :if)
        by-slot (into {} (map (juxt field identity)) (get-in target [:bindings http-execute]))
        then (by-slot (ids/slot-id conditional :then))
        members (mapv (fn [position row]
                        {:fn-id input :slot-id (field row) :position position :id (ids/fn-slot-id input (field row))})
                      (range (count existing) (+ 2 (count existing))) [validation parsed])
        birth #(first (sort-by :created-at (projected (:id %))))
        births (into {} (map (juxt field birth)) [validation parsed])
        request (:target-path (first (:routes validator)))
        capture (fn [name]
                  (for [site (reads name)]
                    (paths/project http-execute (field (writers name))
                                   (scoped/replay-address @list-paths [(:uses site) [(:slot-id site)]]))))
        via [(:id parsed)]
        label {:id (migration/derived-id :public-root http-execute via request)
               :fn-id http-execute :scope-path via :target-path request
               :public-name "request" :public-root true :value-present false}
        reader (assoc (projection http-execute (first request) [[(:id validation)] request])
                      :public-root true :projection-scope-path via)]
    (when (and (= [conditional] (get-in target [:fns http-execute :parent-ids]))
               (= 3 (count existing)) (= 5 (count by-slot))
               (= (execution :_execute-rejected?) (:ref-fn-id (by-slot (ids/slot-id conditional :test))))
               (= (execution :_execute-apply-bound) (:ref-fn-id (by-slot (ids/slot-id conditional :else))))
               (= (execution :_execute-parsed) (:ref-fn-id parsed))
               (same-validation? ctx then validation)
               (revisions/single-root-event root (projected (:id parsed)))
               (not-any? #(or (member-events (:id %)) (some (comp #{(:slot-id %)} :slot-id) existing)) members)
               (= [2 1] (mapv (comp count reads) [:parsed :validation]))
               (every? #(empty? (:callbacks %)) (mapcat val reads)))
      (let [routes (into (vec (concat (capture :parsed) (capture :validation) [label reader]))
                         (map (partial rebase-export http-execute (:id validation)))
                         (filter :public-root (:routes validator)))
            candidate-frame {:owner http-execute :input input :members members :births births
                             :edits {(:id then) {:expression-kind "projection" :ref-fn-id nil
                                                 :projection-scope-path [] :projection-path (:target-path validation)}}
                             :routes routes}]
        (checked-http ctx ops candidate-frame stamp)))))


(defn installed-http
  "Recover the parser, validation and response as one checked pipeline.
   An invalid request reuses the result that selected the rejection arm."
  [{:keys [target installed original graph timeline] :as ctx} plan {:keys [install family switched] :as ops}]
  (let [ids [http-validator http-execute handler]
        issues (filterv #(some #{(get-in target [:by-id (:id %) :fn-id])} ids) (:exceptions plan))
        rows (map #(get-in target [:by-id (:id %)]) issues)
        by-owner (group-by :fn-id rows)
        validation (only (by-owner http-validator))
        writers (into {} (map (fn [row] [(keyword (get-in target [:fields (first (:target-path row)) :name])) row]))
                      (by-owner http-execute))
        response (only (get-in target [:bindings handler]))]
    (or
      (when (and (= 3 (count issues)) (every? #(= :cross-reference-input (:code %)) issues)
                 (= (execution :_execute-parsed) (:ref-fn-id validation))
                 (= #{:parsed :validation} (set (keys writers)))
                 (= http-execute (:ref-fn-id response))
                 (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) ids))
        (let [closure (family handler)]
          (when (and (seq closure) (every? (:reader-isolated? @timeline) (filter (:fn-map graph) closure)))
            (when-let [[stamp sites] (http-activation ctx closure http-validator {:parsed validation} switched)]
              (when-let [[same reads] (http-activation ctx closure http-execute writers switched)]
                (when (= stamp same)
                  (when-let [[v t] (http-validation ctx ops validation stamp (:parsed sites))]
                    (when-let [[e x] (execute-frame (assoc ctx :target t) ops v stamp writers reads)]
                      (let [exports (mapv (partial rebase-export handler (:id response)) (filter :public-root (:routes e)))]
                        (when-let [[h] (checked-http (assoc ctx :target x) ops {:owner handler :routes exports} stamp)]
                          (install target plan [v e h] issues)))))))))))
      plan)))


(defn request-defaults
  "Close the mounted copies of request fields that remain public for direct calls."
  [id prefix relays stamp]
  (let [rows (mapv (fn [{:keys [scope-path target-path]}]
                     (let [path (into prefix scope-path)]
                       {:id (migration/derived-id :archived-request id path target-path)
                        :fn-id id :scope-path path :target-path target-path
                        :expression-kind "value" :value-present true :value nil}))
                   relays)]
    {:owner id :routes rows :adapter-stamps (zipmap (map :id rows) (repeat stamp))}))


(defn- mounted-execution
  [{:keys [target projected origins]} {:keys [analyze add-frame install]} plan id defaults]
  (let [before (analyze target id)
        fields (filter #(= :input-field (:kind %)) (vals (get-in before [:public-input :routes])))
        ports (set (map :address fields))
        address (juxt (juxt :fn-id :scope-path) :target-path)
        rows (:routes defaults)]
    (when (and (= :checked (:status before))
               (= 2 (count ports) (count fields) (count rows))
               (= ports (set (map address rows)))
               (every? #(= [:request :any false true] (mapv % [:name :type :required-now? :whole-bindable?])) fields)
               (not-any? #(or (origins (address %)) (projected (:id %))) rows))
      (let [after (add-frame target defaults)
            method (analyze after id)
            direct (analyze after handler)]
        (when (and (= :checked (:status method) (:status direct))
                   (empty? (get-in method [:public-input :root :fields]))
                   (= [[:storage-query true] [:request false]]
                      (mapv (juxt :name :required) (get-in direct [:public-input :root :fields]))))
          (install target plan [defaults] []))))))


(defn installed-execution-route
  "Keep the handler's public ports for direct calls. Mounted selectors
   already supply the request, so the two unused relays close to nil."
  [{:keys [target graph timeline installed original] :as ctx} plan
   {:keys [family trusted resolve-plan] :as ops}]
  (let [id (ids/fn-id "app.routes" :api-execute)
        row (only (filter #(= handler (:ref-fn-id %)) (get-in target [:bindings id])))
        writer (get-in graph [:binding-by-fn-slot [id (first (:target-path row))]])
        calls (filter #(empty? (:scope-path %)) (get-in target [:bindings http-execute]))
        validation (only (filter #(= http-validator (:ref-fn-id %)) calls))
        then (only (filter #(= [(ids/slot-id (ids/fn-id "core.logic" :if) :then)] (:target-path %)) calls))
        labels (mapv #(select-keys % [:id :fn-id :scope-path :target-path :public-name :projection-path
                                      :projection-scope-path :expression-kind :value-present :public-root])
                     (filter :public-root (get-in target [:bindings handler])))]
    (or
      (when (and writer validation then (= (:id row) (:id writer))
                 (some #(= [:cross-reference-input (:id row)] ((juxt :code :id) %)) (:exceptions plan))
                 (= ["projection" [] (:target-path validation)]
                    ((juxt :expression-kind :projection-scope-path :projection-path) then))
                 (= {:names [] :accepted #{}} (surface/surface-names id graph))
                 (installed id) (migration/same-edn? (installed id) (original id)))
        (try
          (let [nodes (family id)
                stamp (updates/header-activation ctx)
                cuts (subseq (revisions/closure-cuts ctx nodes) >= (:created-at stamp))]
            (when (and (seq nodes) (every? (:reader-isolated? @timeline) (filter (:fn-map graph) nodes)))
              (when-let [[trial scope relays] (callbacks/install-execution ctx plan trusted writer stamp cuts
                                                                           labels (:id then) (:id validation))]
                (when-let [current (resolve-plan trial)]
                  (mounted-execution current ops trial id (request-defaults id (conj scope (:id row)) relays stamp))))))
          (catch clojure.lang.ExceptionInfo e
            (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data e))) (throw e)))))
      plan)))
