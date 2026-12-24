(ns graphden.input.offline-form-dispatch
  "Restore the installed conditional that selects an entity parser by type."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.field-default :as defaults]
    [graphden.input.migration :as migration]
    [graphden.input.offline-equality-captures :as equality]
    [graphden.input.offline-installed-forms :as forms]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def dispatcher (ids/fn-id "web.crud" :_create-entity-data-by-type))
(def attempt (ids/fn-id "web.crud" :_create-entity-data-attempt))
(def handler (ids/fn-id "web.crud" :_create-entity-data-or-error))


(defn- single
  [[one & more]]
  (when (empty? more) one))


(defn- read-sites
  [{:keys [graph histories]} owner name]
  (let [readers (:readers (routes/supplied-reader-ownership graph owner name))
        expand (fn [id]
                 (if-let [items (get-in histories [:item id])]
                   [(:binding-id (first items)) id] [id]))]
    (when (and (seq readers) (every? #(and (seq (:uses %)) (empty? (:callbacks %))) readers))
      (mapv (fn [{:keys [uses slot-id]}] [(vec (mapcat expand uses)) [slot-id]]) readers))))


(defn- project
  [owner scope path field]
  {:id (migration/derived-id :entity-parser-input owner scope path)
   :fn-id owner :scope-path scope :target-path path :expression-kind "projection"
   :value-present false :projection-scope-path [] :projection-path [field]})


(defn- frame
  [{:keys [target projected origins member-events]} owner members pairs]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        rows (mapv first pairs)
        stamps (mapv second pairs)]
    (when (and input (every? some? stamps) (every? some? rows)
               (= (count rows) (count (set (map :id rows))))
               (not-any? #(or (projected (:id %)) (get-in target [:by-id (:id %)])
                              (origins [[owner (:scope-path %)] (:target-path %)])) rows)
               (not-any? #(member-events (:id %)) members))
      {:owner owner :input input :members members :routes rows
       :events (sort-by (juxt :created-at :id) stamps)
       :adapter-stamps (zipmap (map :id rows) stamps)})))


(defn- named-field
  [target id name]
  (single (filter #(= name (get-in target [:fields (:slot-id %) :name]))
                  (get-in target [:members (get-in target [:fns id :input-type-fn-id])]))))


(defn- operand
  [{:keys [root histories target projected]} row]
  (let [id (:id row)
        versions (get-in histories [:item id])
        event (last (sort-by :created-at versions))
        stamp (last (sort-by :created-at (projected id)))
        actor (:ref-fn-id row)]
    (when (and (<= 1 (count versions) 2) (= (count versions) (count (projected id)))
               (= (count versions) (count (set (map :created-at versions))))
               (every? #(and (revisions/historical-event root [%]) (= (:position row) (:position %))
                             (= (:binding-id row) (:binding-id %)) (= id (:item-id %))) versions)
               (every? #(and (revisions/historical-event root [%]) (= id (:input-binding-id %))
                             (= [] (:scope-path %)) (= "ref" (:expression-kind %))) (projected id))
               (= (mapv (juxt :created-at :ref-fn-id) (sort-by :created-at versions))
                  (mapv (juxt :created-at :ref-fn-id) (sort-by :created-at (projected id))))
               (= actor (:ref-fn-id event) (:ref-fn-id stamp) (get-in target [:by-id id :ref-fn-id])))
      stamp)))


(defn- pair-rows
  [{:keys [target graph installed original] :as ctx} clause selector-field data-field [test body]]
  (let [equal (ids/fn-id "core.logic" :equal?)
        checker (:ref-fn-id test)
        wrapper (:ref-fn-id body)
        rows (get-in target [:bindings checker])
        literal (single (filter :value-present rows))
        port (single (filter :projection-path rows))
        field (:slot-id (named-field target wrapper "form-data"))
        test-path [clause (:id test)]
        body-path [clause (:id body)]
        check-stamp (operand ctx test)
        body-stamp (operand ctx body)
        key-path [(ids/slot-id equal :b)]]
    (when (and check-stamp body-stamp field (= 2 (count rows)) (= [equal] (get-in graph [:fn-map checker :parent-ids]))
               (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) [checker wrapper])
               (= key-path (:target-path literal)) (= [] (:scope-path literal)) (string? (:value literal))
               (= [(ids/slot-id equal :a)] (:target-path port)) (= [] (:projection-scope-path port))
               (= (:projection-path port) [(:slot-id (named-field target checker "type-str"))])
               (= [:form-data] (:names (surface/surface-names wrapper graph))))
      ;; Scope the nullable equality instance to this comparison only.
      ;; A missing type falls through instead of entering the error handler.
      [[(project dispatcher test-path (:projection-path port) selector-field) check-stamp]
       [{:id (migration/derived-id :entity-selector-domain dispatcher test-path key-path)
         :fn-id dispatcher :scope-path test-path :target-path key-path :value-present false
         :type-override-fn-id defaults/nullable-text-id} check-stamp]
       [(project dispatcher body-path [field] data-field) body-stamp]])))


(defn- member
  [input field position]
  {:id (ids/fn-slot-id input field) :fn-id input :slot-id field :position position})


(defn selector-frame
  [{:keys [graph installed original target] :as ctx} issues]
  (let [rows (get-in target [:bindings attempt])
        input (get-in target [:fns dispatcher :input-type-fn-id])
        [kind data] (map (fn [name] (single (filter #(= name (get-in target [:fields (first (:target-path %)) :name])) rows)))
                         ["type-str" "form-data"])
        ports (mapv #(first (:target-path %)) [kind data])
        clause (:id (single (get-in graph [:bindings-by-fn dispatcher])))
        items (sort-by :position (get-in graph [:items-by-binding clause]))
        pairs (partition 2 (drop-last 2 items))]
    (when (and input (= [dispatcher] (get-in graph [:fn-map attempt :parent-ids]))
               (installed dispatcher) (migration/same-edn? (installed dispatcher) (original dispatcher))
               (= 2 (count rows) (count issues)) (= (set (map :id rows)) (set (map :id issues)))
               (every? uuid? ports) (every? #(equality/annotation ctx (:id %)) rows)
               (= [:union :null :text] (get-in target [:fns defaults/nullable-text-id :constraint]))
               (= [true nil] (mapv :value (take-last 2 items))) (every? #(and (nil? (:ref-fn-id %)) (get-in target [:by-id (:id %) :value-present])) (take-last 2 items))
               (= (range 16) (map :position items))
               (every? #(= {:names [:type-str :form-data] :accepted #{:type-str :form-data}}
                           (surface/surface-names % graph)) [dispatcher attempt]))
      (let [matches? (fn [name position]
                       (let [sites (read-sites ctx dispatcher name)]
                         (and (every? #(<= 2 (count (first %))) sites)
                              (= (set (map #(vector clause (:id (nth % position))) pairs))
                                 (set (map #(subvec (first %) 0 2) sites))))))
            groups (mapv (partial pair-rows ctx clause (first ports) (second ports)) pairs)]
        (when (and (every? some? groups) (matches? :type-str 0) (matches? :form-data 1))
          (when-let [result (frame ctx dispatcher (mapv (partial member input) ports [1 2]) (mapcat identity groups))]
            (assoc result :births (zipmap ports (map #(equality/annotation ctx (:id %)) [kind data])))))))))


(defn- original-call
  [{:keys [root projected target]} id]
  (let [row (get-in target [:by-id id])
        event (revisions/historical-event root (projected id))]
    (when (and event (= "ref" (:expression-kind row) (:expression-kind event))
               (= (:ref-fn-id event) (:ref-fn-id row)) (= [] (:scope-path row) (:scope-path event))
               (= (:target-path event) (:target-path row)) (= id (:input-binding-id event)))
      event)))


(defn- request-relay
  "The type lookup gained a local request port at a numbered revision.
   The form body still reads directly through the original request paths."
  [{:keys [target root member-events] :as ctx} lookup form]
  (let [port (named-field target (:ref-fn-id lookup) "request")
        request (:slot-id port)
        activation (revisions/single-root-event root (member-events (:id port)))
        sites (read-sites ctx handler :request)
        groups (group-by ffirst sites)
        direct (get groups (:id form))
        nested (get groups (:id lookup))
        route (fn [[path target-path]]
                (let [events (map #(original-call ctx %) path)]
                  (when (every? some? events)
                    [(project handler path target-path request) (last (sort-by (juxt :created-at :id) events))])))]
    (when (and activation (pos-int? (:change-revision activation))
               (= (ids/fn-id "web.ring-adapter" :ring-request-shape) (get-in target [:fields request :type-fn-id]))
               (= 2 (count groups)) (= 3 (count direct) (count (set direct))) (seq nested)
               (= (set (map (fn [[path field]] [(subvec path 1) field]) nested))
                  (set (read-sites ctx (:ref-fn-id lookup) :request))))
      (let [body (mapv route direct)]
        (when (every? some? body)
          [request (conj body [(project handler [(:id lookup)] [request] request) activation])])))))


(defn handler-frame
  [{:keys [graph stock installed original target timeline] :as ctx} issues selection]
  (let [rows (get-in target [:bindings handler])
        input (get-in target [:fns handler :input-type-fn-id])
        ports (mapv :slot-id (:members selection))
        [lookup form :as writers] (mapv (fn [id] (single (filter #(= [id] (:target-path %)) rows))) ports)
        body (single (filter #(= attempt (:ref-fn-id %)) rows))
        fields (sort-by :position (filter #(some #{(:slot-id %)} ports) (get-in stock [:members input])))
        calls (mapv #(original-call ctx (:id %)) rows)]
    (when (and input body lookup form (= 4 (count rows)) (every? some? calls)
               (= 2 (count issues)) (= (set (map :id issues)) (set (map :id writers)))
               (= ports (mapv :slot-id fields)) (apply = (map :created-at calls))
               (every? #(and ((:reader-isolated? @timeline) %) (installed %)
                             (migration/same-edn? (installed %) (original %)))
                       [handler (:ref-fn-id lookup) (:ref-fn-id form)])
               (= {:names [:request] :accepted #{:request}} (surface/surface-names handler graph)))
      (when-let [[request relay] (request-relay ctx lookup form)]
        (let [members (conj (vec fields) (member input request 4))
              inputs (mapv #(vector (project handler [(:id body)] [%] %) (first calls)) ports)]
          (frame ctx handler members (into inputs relay)))))))


(def validations
  (mapv #(ids/fn-id "web.crud" %) [:_update-validation :_create-validation]))


(defn- reader-port
  [target label [path _]]
  (some (fn [n]
          (let [scope (subvec path 0 n)
                owner (get-in target [:by-id (peek scope) :ref-fn-id])]
            (when-let [port (named-field target owner (name label))]
              [scope [(:slot-id port)]])))
        (range 1 (inc (count path)))))


(defn- validation-route
  [{:keys [target member-events root]} owner steps source [path [field :as fields]]]
  (let [reader (get-in target [:by-id (peek path) :ref-fn-id])
        port (named-field target reader (get-in target [:fields field :name]))
        activation (revisions/single-root-event root (member-events (:id port)))
        stamps (cons activation (map steps path))]
    (when (and (= field (:slot-id port)) (every? some? stamps))
      [(project owner path fields source) (last (sort-by (juxt :created-at :id) stamps))])))


(defn- parsed-sites
  [{:keys [graph histories]} owner field]
  (let [writer (get-in graph [:binding-by-fn-slot [owner field]])
        {:keys [complete? reads]} (routes/reference-reader-index graph owner writer {})
        expand (fn [id]
                 (if-let [items (get-in histories [:item id])]
                   [(:binding-id (first items)) id] [id]))]
    (when (and complete? (seq reads)
               (every? #(and (seq (:uses %)) (empty? (:callbacks %))) (map :reader reads)))
      ;; Reads of the writer's own field already resolve lexically.
      (vec (for [{:keys [uses slot-id]} (map :reader reads) :when (not= field slot-id)]
             [(vec (mapcat expand uses)) [slot-id]])))))


(defn validation-frame
  [{:keys [target graph stock installed original timeline] :as ctx} owner issue]
  (let [parsed (named-field stock owner "parsed")
        field (:slot-id parsed)
        request (:slot-id (named-field target handler "request"))
        writer (get-in target [:by-id (:id issue)])
        birth (original-call ctx (:id issue))
        input (get-in target [:fns owner :input-type-fn-id])]
    (when (and birth request parsed (= owner (:fn-id writer)) (= [field] (:target-path writer))
               (= input (:fn-id parsed)) (= 1 (:position parsed))
               (= (ids/fn-id "web.ring-adapter" :ring-request-shape) (get-in target [:fields request :type-fn-id]))
               ((:reader-isolated? @timeline) owner) (installed owner)
               (migration/same-edn? (installed owner) (original owner))
               (= {:names [:request] :accepted #{:request}} (surface/surface-names owner graph)))
      (let [requests (distinct (map (partial reader-port target :request) (read-sites ctx owner :request)))
            data (parsed-sites ctx owner field)]
        (when (and (seq requests) (every? some? requests) (seq data))
          (let [ids (set (mapcat first (concat requests data)))
                steps (into {} (map #(vector % (forms/reader-version ctx %))) ids)
                route (partial validation-route ctx owner steps)
                pairs (concat (map (partial route request) requests) (map (partial route field) data))]
            (when-let [result (frame ctx owner [parsed (member input request 2)] pairs)]
              (assoc result :births {field birth request birth}))))))))


(defn write-family
  [operation]
  (mapv #(ids/fn-id "web.crud" (keyword (str "_" operation "-apply" %)))
        ["-do-invalidate" "-do-notify" "-success" ""]))


(defn- result-sites
  [{:keys [graph list-paths]} owner field]
  (let [writer (get-in graph [:binding-by-fn-slot [owner field]])
        {:keys [complete? reads]} (routes/reference-reader-index graph owner writer {})]
    (when (and complete? (seq reads)
               (every? (fn [{:keys [origin reader]}]
                         (and (= (:id writer) (:binding-id origin)) (empty? (:callbacks reader)))) reads))
      (mapv (fn [{:keys [reader]}] (scoped/replay-address @list-paths [(:uses reader) [(:slot-id reader)]])) reads))))


(defn- local-label?
  [target label [path field]]
  (some (fn [n]
          (let [owner (get-in target [:by-id (nth path (dec n)) :ref-fn-id])
                suffix (subvec path n)]
            (some #(and (:public-root %) (= (name label) (:public-name %))
                        (= suffix (:scope-path %)) (= field (:target-path %)))
                  (get-in target [:bindings owner]))))
        (range 1 (inc (count path)))))


(defn- write-sites
  "Only relay a supplied value as far as the first declared port.
   A private reader can also terminate in an existing local label."
  [{:keys [target] :as ctx} owner analysis result label]
  (let [raw (if (and result (= :result label))
              (result-sites ctx owner result)
              (read-sites ctx owner label))
        ports (set (map (partial reader-port target label) raw))
        exposed (set (for [[k r] (get-in analysis [:public-input :routes])
                           :when (and (= :input-field (:kind r)) (= label (peek k)))
                           :let [[[_ path] field] (:address r)]]
                       [path field]))]
    (when (and (seq exposed) (not (contains? ports nil)) (every? ports exposed)
               (every? (partial local-label? target label) (remove exposed ports))
               (every? (fn [[_ [id]]]
                         (let [field (get-in target [:fields id])]
                           (and (false? (:required field)) (= (ids/primitive-fn-id :any) (:type-fn-id field))))) exposed))
      (vec (sort exposed)))))


(defn- projection-births
  [pairs]
  (update-vals (group-by (comp first :projection-path first) pairs)
               #(first (sort-by (juxt :created-at :id) (map second %)))))


(defn write-frame
  [{:keys [target timeline graph installed original stock] :as ctx} owner analysis issue]
  (let [result (when issue (named-field stock owner "result"))
        input (get-in target [:fns owner :input-type-fn-id])
        prior (get-in target [:members input])
        position (inc (reduce max -1 (keep :position (cond-> prior result (conj result)))))
        {:keys [names accepted]} (surface/surface-names owner graph)
        labels (cond-> names result (conj :result))
        sites (mapv (partial write-sites ctx owner analysis (:slot-id result)) labels)]
    (when (and input analysis (installed owner) (migration/same-edn? (installed owner) (original owner))
               ((:reader-isolated? @timeline) owner) (= accepted (set names))
               (#{[:parsed] [:parsed :result]} names) (every? seq sites)
               (or (not issue)
                   (and result (= names [:parsed]) (= input (:fn-id result))
                        (= [(:slot-id result)] (get-in target [:by-id (:id issue) :target-path])))))
      (let [fields (mapv #(first (sort (map (comp first second) %))) sites)
            members (mapv (partial member input) (take (count names) fields) (iterate inc position))
            sources (cond-> (zipmap labels fields) result (assoc :result (:slot-id result)))
            steps (into {} (map #(vector % (forms/reader-version ctx %))) (set (mapcat first (mapcat identity sites))))
            pairs (mapcat (fn [label addresses]
                            (map (partial validation-route ctx owner steps (sources label)) addresses)) labels sites)
            birth (when result (original-call ctx (:id issue)))]
        (when (and (or (not result) birth)
                   (not-any? (set (map :slot-id prior)) (vals sources)))
          (when-let [f (frame ctx owner (cond-> members result (conj result)) pairs)]
            (assoc f :births (cond-> (projection-births pairs)
                               result (assoc (:slot-id result) birth)))))))))


(def processes
  (mapv #(ids/fn-id "web.crud" %) [:process-create-entity :process-update-entity]))


(defn- process-ports
  [{:keys [target] :as ctx} owner label writer]
  (let [sites (if writer (result-sites ctx owner writer) (read-sites ctx owner label))
        ports (set (map (partial reader-port target label) sites))]
    (when (and (seq ports) (every? some? ports))
      (vec (sort ports)))))


(defn- process-routes
  [ctx owner ports sources births]
  (let [ids (set (mapcat first (mapcat val ports)))
        steps (into {} (map #(vector % (forms/reader-version ctx %))) ids)
        route (fn [label site]
                (let [source (sources label)]
                  (when-let [[row stamp] (validation-route ctx owner steps source site)]
                    (let [birth (births source)]
                      [row (if (and birth (pos? (compare (:created-at birth) (:created-at stamp)))) birth stamp)]))))]
    (mapv (fn [[label site]] (route label site))
          (for [label [:default :request :validation :parsed] site (ports label)] [label site]))))


(defn process-frame
  "Both the presence test and its rejection response read one validation.
   Date the response projection no earlier than the validation writer."
  [{:keys [graph stock target installed original timeline] :as ctx} owner issues]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        validation (named-field stock owner "validation")
        parsed (named-field stock owner "parsed")
        v (:slot-id validation)
        p (:slot-id parsed)
        writers (mapv #(get-in target [:by-id (:id %)]) issues)
        births (into {} (map #(vector (first (:target-path %)) (original-call ctx (:id %)))) writers)
        request (:slot-id (named-field target handler "request"))]
    (when (and input v p request (= 2 (count writers)) (= #{v p} (set (keys births)))
               (= [3 4] (mapv :position [validation parsed])) (= input (:fn-id parsed) (:fn-id validation))
               (every? some? (vals births)) (installed owner) (migration/same-edn? (installed owner) (original owner))
               ((:reader-isolated? @timeline) owner)
               (= {:names [:default :request] :accepted #{:default :request}} (surface/surface-names owner graph)))
      (let [ports-for (partial process-ports ctx owner)
            checks (ports-for :validation v)
            [fallback :as defaults] (ports-for :default nil)
            field (first (second fallback))
            ports {:validation (remove #(= [v] (second %)) checks)
                   :parsed (ports-for :parsed p) :default defaults :request (ports-for :request nil)}
            sources {:validation v :parsed p :default field :request request}]
        (when (and (= 2 (count checks)) (= 1 (count defaults) (count (:parsed ports)) (count (:validation ports)))
                   (seq (:request ports)) (some #(= [request] (second %)) (:request ports))
                   (= false (get-in target [:fields field :required])))
          (let [members [validation parsed (member input field 5) (member input request 6)]
                pairs (process-routes ctx owner ports sources births)]
            (when-let [f (frame ctx owner members pairs)]
              (assoc f :births (merge (projection-births pairs) births)))))))))


(def action-handlers
  (zipmap (map #(ids/fn-id "web.crud" %) [:create-entity-handler :update-entity-handler]) processes))


(defn- handler-port
  [{:keys [target] :as ctx} owner edge child input label position]
  (let [field (:slot-id (named-field target child (name label)))
        sites (read-sites ctx owner label)
        nested (read-sites ctx child label)]
    (when (and field (seq sites) (= (count nested) (count sites))
               (= (set sites) (set (map (fn [[path address]] [(into [edge] path) address]) nested))))
      (when-let [event (forms/reader-version ctx edge)]
        (when-let [pair (validation-route ctx owner {edge event} field [[edge] [field]])]
          [(member input field position) pair])))))


(defn action-frame
  "Forward the handler's two original inputs through the checked process.
   Keep the child's optional default separate from the mandatory request."
  [{:keys [target graph installed original timeline] :as ctx} owner]
  (let [child (action-handlers owner)
        [row & more] (get-in target [:bindings owner])
        input (get-in target [:fns owner :input-type-fn-id])
        prior (get-in target [:members input])
        position (inc (reduce max -1 (keep :position prior)))
        labels [:default :request]
        port (partial handler-port ctx owner (:id row) child input)]
    (when (and child input (= child (:ref-fn-id row)) (empty? more)
               (every? #(and ((:reader-isolated? @timeline) %) (installed %)
                             (migration/same-edn? (installed %) (original %))
                             (= {:names labels :accepted (set labels)} (surface/surface-names % graph))) [owner child]))
      (let [ports (mapv port labels [position (inc position)])
            members (mapv first ports)
            pairs (mapv second ports)]
        (when (and (every? some? ports)
                   (= [false true] (mapv #(get-in target [:fields (:slot-id %) :required]) members))
                   (not-any? (set (map :slot-id prior)) (map :slot-id members)))
          (when-let [f (frame ctx owner members pairs)]
            (assoc f :births (projection-births pairs))))))))
