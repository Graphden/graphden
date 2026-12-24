(ns graphden.input.offline-inheritance-command
  "Recover the inherited parser's lexical body, UUID list labels and callback arguments."
  (:require
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-query :as query]
    [graphden.input.offline-reader-paths :as paths :refer [prove! one alias-source slot local-row original-reads project]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.stored-route-scopes :as partitions]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(defn- parser
  [n]
  (ids/fn-id "app.inheritance" n))


(def ^:private application (parser :_inheritance-apply))
(def ^:private item (parser :_inheritance-wire-uuid-item))
(def ^:private pair (parser :_inheritance-wire-required-pair))
(def ^:private pair-value #uuid "99e1952a-0a40-546d-bdad-9163cb906ac4")
(def ^:private field #uuid "45ce4b27-d833-55d3-b67d-d7ea750ff131")
(def ^:private value #uuid "cffb14d3-0aa1-5a8e-94b2-c5c9f2c6fd7d")
(def ^:private commands [(parser :_inheritance-command) (ids/fn-id "app.editor" :_inheritance-intent-command)])


(defn- relay
  [t row]
  (let [[scope target] (alias-source t ((juxt :scope-path :target-path) row))]
    (assoc row :scope-path scope :target-path target)))


(defn- installed-alias
  "Only follow a local relay. A projection between sibling scopes is
   private to the nested definition. Check the final terminals after compilation."
  [{:keys [bindings by-id]} [via target :as at]]
  (let [rows (for [n (range 1 (inc (count via)))
                   row (bindings (:ref-fn-id (by-id (nth via (dec n)))))
                   :when (and (= target (:target-path row)) (= (subvec via n) (:scope-path row))
                              (:expression-kind row) (empty? (:projection-scope-path row)))]
               [n row])]
    (if (seq rows)
      (let [[n row] (one rows)]
        (prove! (and (= "projection" (:expression-kind row)) (< n (count via))))
        (recur {:bindings bindings :by-id by-id} [(subvec via 0 n) (:projection-path row)]))
      at)))


(defn- pair-ports
  [t uses graph pair-read capture]
  (let [body (slot t (parser :_inheritance-wire-body) "body")
        reader (one (:readers (routes/supplied-reader-ownership graph pair-value :body)))
        address (scoped/replay-address uses [(:uses reader) [(:slot-id reader)]])]
    (prove! (= [body] (second address)))
    (into [(project pair-value body address)
           (project pair body [(:scope-path pair-read) [body]])]
          (capture (local-row t pair-value value) 3))))


(defn- recover-rows
  [t uses graph lists installed?]
  (let [label (local-row t item field)
        renamed (local-row t item value)
        pair-label (local-row t pair-value field)
        adapter (parser :_inheritance-wire-field)
        constant (ids/fn-id "core.logic" :const)
        read-at (fn [{:keys [slot-id] :as reader}]
                  (let [[path target] (scoped/replay-address uses [(:uses reader) [slot-id]])]
                    ;; The old label writer invoked a single const alias.
                    ;; Its parameter is now the callback's capture.
                    (if (= (:id label) (peek path))
                      (do (prove! (and (= [field] target) (= item (get-in t [:by-id (peek (pop path)) :ref-fn-id]))))
                          [(pop path) target])
                      ((if installed? installed-alias alias-source) t [path target]))))
        ports (fn [id src readers n]
                (let [addresses (vec (sort (distinct (map read-at readers))))]
                  (prove! (= n (count addresses)))
                  (mapv (partial project id src) addresses)))
        capture (fn [row n] (ports (:fn-id row) (first (:target-path row)) (original-reads graph row) n))
        supplied (fn [id n] (ports id (slot t id "item") (:readers (routes/supplied-reader-ownership graph id :item)) n))
        [head & more] (supplied item 3)
        pair-rows (supplied pair-value 2)
        pair-source (one (filter #(= [field] (:target-path %)) pair-rows))
        pair-target (one (filter #(= pair-value (:ref-fn-id %))
                                 (vals (:by-id t))))
        pair-via (one (for [row (get-in t [:bindings pair])
                            :when (and (= "projection" (:expression-kind row)) (= 1 (count (:scope-path row))))]
                        (:scope-path row)))
        pair-read (project pair (slot t pair "item") [(conj pair-via (:id pair-target)) [(slot t pair-value "item")]])
        repairs (when-not installed? (mapv (fn [id]
                                             (one (for [row (get-in t [:bindings id]) :when (= "projection" (:expression-kind row))
                                                        :let [fixed (relay t row)] :when (not= row fixed)] fixed))) lists))]
    (prove! (and (nil? (:expression-kind renamed)) (nil? (:expression-kind pair-label))
                 (= adapter (:ref-fn-id label)) (= [constant] (get-in t [:fns adapter :parent-ids]))
                 (= ["projection" [] [field]] ((juxt :expression-kind :projection-scope-path :projection-path)
                                               (local-row t adapter (ids/slot-id constant :value))))
                 (= (:fn-id pair-target) (get-in t [:by-id (first pair-via) :ref-fn-id]))
                 (every? #(= [value] (:target-path %)) (cons head more))))
    (vec (concat [(assoc head :id (:id renamed))
                  (assoc (one (capture label 1)) :id (:id label))
                  (assoc pair-source :id (:id pair-label)) pair-read]
                 more (remove #{pair-source} pair-rows) repairs
                 (when installed? (pair-ports t uses graph pair-read capture))
                 (when-not installed? (capture (local-row t application (slot t application "command")) 2))
                 (mapcat #(capture (local-row t % field) 6) lists)
                 (when-not installed? (mapcat #(capture (local-row t % (slot t % "body")) 78) commands))))))


(defn- address
  [row]
  [[(:fn-id row) (:scope-path row)] (:target-path row)])


(defn- install
  [t plan lists rows born installed?]
  (let [stamps (group-by :fn-id (get-in plan [:changes :fn-version]))
        stamp (fn [id]
                (let [v (one (stamps id))]
                  (prove! (and (= born (:change-revision v)) (nil? (:deleted-at v)))) v))
        versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
        body (when installed? (slot t (parser :_inheritance-wire-body) "body"))
        ports (cond-> (mapv #(vector % field) (conj lists item))
                installed? (into [[pair-value value] [pair-value body] [pair body]]))
        members (mapv (fn [[id port]]
                        (let [record (get-in t [:fns id :input-type-fn-id])
                              fields (get-in t [:members record])
                              offset (if (and (= id pair-value) (= port body)) 2 1)]
                          (prove! (and record (not-any? #(= port (:slot-id %)) fields)))
                          {:id (ids/fn-slot-id record port) :fn-id record :slot-id port
                           :position (+ offset (reduce max -1 (keep :position fields)))})) ports)
        member-versions (mapv (fn [[id _] row]
                                (let [v (stamp id)]
                                  (merge (select-keys v [:author-id :author-label :change-id :change-revision :branch-id :created-at])
                                         row {:id (migration/derived-id :inherited-member (:id v) (:id row))
                                              :fn-slot-id (:id row)}))) ports members)
        existing (keep #(get-in t [:by-id (:id %)]) rows)
        replacements (into {} (map (juxt :id identity)) (filter #(get-in t [:by-id (:id %)]) rows))
        added (remove #(contains? replacements (:id %)) rows)
        replace-row (fn [key row]
                      (if-let [new (replacements (key row))]
                        (merge row (select-keys new [:scope-path :target-path :expression-kind
                                                     :projection-scope-path :projection-path])
                               {:ref-fn-id nil}) row))
        origins (into {} (map (juxt address :id)) rows)
        repaired (set (map :id (concat [(local-row t item field) (local-row t item value)
                                        (local-row t pair-value field)] (map #(local-row t % field) lists))))
        solved? #(and (= :cross-reference-input (:code %)) (repaired (:id %)))]
    (prove! (and (= 7 (count repaired)) (= (if installed? 3 7) (count existing))
                 (or (not installed?) (= (set (map :id existing)) (set (map :id [(local-row t item field) (local-row t item value) (local-row t pair-value field)]))))
                 (= repaired (set (map :id (filter solved? (:exceptions plan)))))
                 (= (count origins) (count rows) (count (set (map :id rows))))
                 (every? #(= born (:change-revision (one (versions %)))) (into repaired (keys replacements)))
                 (not-any? #(contains? (get-in plan [:mapping :binding-origins]) %) (keys origins))))
    (-> plan
        (update-in [:additions :fn-slot] into members)
        (update-in [:additions :fn-slot-version] into member-versions)
        (update-in [:additions :input-binding] #(into (mapv (partial replace-row :id) %) added))
        (update-in [:additions :input-binding-version]
                   #(into (mapv (partial replace-row :input-binding-id) %)
                          (map (fn [row] (ordinary/projection-version (stamp (:fn-id row)) row))) added))
        (update-in [:mapping :binding-origins] #(merge (apply dissoc % (map address existing)) origins))
        (update :exceptions #(into [] (remove solved?) %)))))


(defn- recover
  [source plan {:keys [births latest cuts graph]} with-original trusted]
  (let [born (births item)
        before (revisions/structured-target-at source plan)
        t (ordinary/index-target (before latest) {})
        lists (vec (sort (for [[id row] (:fns t) :when (= [(parser :_inheritance-wire-uuid-list)] (:parent-ids row))] id)))
        uses (scoped/list-uses source (:by-id t) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                               (:id (first (:branch source))))
        owners (into (conj lists item pair pair-value application) commands)
        rows-at (fn [base cut] (with-original #(recover-rows base uses (graph cut) lists false)))
        rows (rows-at t latest)
        candidate (install t plan lists rows born false)
        after (revisions/structured-target-at source candidate)]
    (prove! (and (= 4 (count lists)) (= 1 (count (:branch source)))
                 (contains? cuts born) (every? #(= born (births %)) owners)))
    (doseq [cut (subseq cuts >= born)]
      (let [current (ordinary/index-target (after cut) {})
            storage (assoc current :bindings (:by-id current))]
        (when-not (= latest cut)
          (prove! (= rows (rows-at (ordinary/index-target (before cut) {}) cut))))
        (doseq [id owners row (get-in current [:bindings id])] (inputs/validate-row! storage row))
        (doseq [id (conj lists item pair pair-value)]
          (let [a (:analysis (compile/compile-stored (view/collect-frozen id current) id trusted))]
            (prove! (= :checked (:status a)))
            (when (some #{id} lists)
              (prove! (= [:body] (mapv :name (get-in a [:public-input :root :fields])))))))))
    candidate))


(defn replay
  "Check the callback, label and command readers as one inherited family."
  [source plan history with-original trusted]
  (if (and (get-in history [:births item])
           (some #(and (= :cross-reference-input (:code %)) (= (ids/binding-id item field) (:id %))) (:exceptions plan)))
    (try
      (recover source plan history with-original trusted)
      (catch clojure.lang.ExceptionInfo e
        (if (or (= ::paths/unsupported (:type (ex-data e)))
                (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                           (some-> e ex-data :type namespace)))
          plan
          (throw e))))
    plan))


(defn- inherited-uuid?
  [idx graph owner analysis]
  (let [parent (parser :_inheritance-wire-required-uuid)
        output (slot idx owner "value")
        old (get-in graph [:binding-by-fn-slot [parent output]])
        row (local-row idx parent output)
        binding (get-in analysis [:scopes [] :bindings [[owner []] [output]]])]
    (and (= :checked (:status analysis))
         (= parent (:origin-fn-id binding))
         (= (:id old) (:id row) (:binding-id binding))
         (= (parser :_inheritance-wire-uuid) (:ref-fn-id old) (:ref-fn-id row))
         (= :value (get-in binding [:reference :mode])))))


(defn- uuid-inputs?
  [idx graph analysis]
  (and (inherited-uuid? idx graph item analysis)
       (= [[:item [[item []] [(slot idx item "item")]]] [:wire-field [[item []] [field]]]]
          (mapv (juxt :name :address) (get-in analysis [:public-input :root :fields])))))


(defn- pair-inputs?
  [idx graph analysis original uses]
  (let [links (into {} (map (juxt :from :source)) (:projections analysis))
        sites (fn [k]
                (original #(:readers (routes/supplied-reader-ownership graph pair-value k))))
        key-reads (sites :item)
        body (one (sites :body))
        input-address (get-in analysis [:public-input :routes [:wire-value :coll :body] :address])]
    (and (inherited-uuid? idx graph pair-value analysis)
         (= [:item :wire-value] (mapv :name (get-in analysis [:public-input :root :fields])))
         (= 2 (count key-reads))
         (= #{[[pair-value []] [(slot idx pair-value "item")]]}
            (set (map (partial paths/terminal links uses pair-value) key-reads)))
         (= input-address (paths/terminal links uses pair-value body)))))


(defn verify-item
  "The coalesce value is inherited from the UUID parser. Only the element
   and the diagnostic field are supplied by the list caller."
  [source plan {:keys [births graph cuts]} original trusted]
  (let [issue {:code :rename-projection-required :entity :fn :id item}
        pair-issue (assoc issue :id pair-value)
        birth (get births item)]
    (if (and birth graph (= birth (get births pair-value)) (contains? cuts birth)
             (some #{issue pair-issue} (:exceptions plan)))
      (try
        (let [at (revisions/structured-target-at source plan)]
          (doseq [cut (subseq cuts >= birth)]
            (let [idx (ordinary/index-target (at cut) {})
                  analysis (:analysis (compile/compile-stored (view/collect-frozen item idx) item trusted))]
              (prove! (uuid-inputs? idx (graph cut) analysis))
              (prove! (pair-inputs? idx (graph cut)
                                    (:analysis (compile/compile-stored (view/collect-frozen pair-value idx) pair-value trusted))
                                    original (scoped/list-uses source (:by-id idx)
                                                               (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                                               (get-in source [:branch 0 :id]))))))
          (update plan :exceptions #(filterv (complement #{issue pair-issue}) %)))
        (catch clojure.lang.ExceptionInfo e
          (if (or (= ::paths/unsupported (:type (ex-data e)))
                  (contains? #{"input" "types" "compile"} (some-> e ex-data :type namespace)))
            plan
            (throw e))))
      plan)))


(def ^:private previews
  {(parser :_inheritance-preview) (parser :_inheritance-command)
   (ids/fn-id "app.editor" :_inheritance-intent-preview) (ids/fn-id "app.editor" :_inheritance-intent-command)})


(defn- check-preview
  [idx graph uses original owner analysis]
  (let [ports (get-in analysis [:public-input :routes])
        writer (local-row idx owner (slot idx owner "command"))
        expected (get previews owner)
        links (into {} (map (juxt :from :source)) (:projections analysis))
        reads (original #(:readers (routes/supplied-reader-ownership graph owner :request)))
        command [[owner [(:id writer)]] [(slot idx expected "request")]]
        request [[owner []] [(slot idx owner "request")]]]
    (prove! (and (= expected (:ref-fn-id writer))
                 (= command (:address (ports [:command :request])))
                 (= request (:address (ports [:request])))
                 (= {command 3 request 1} (frequencies (map (partial paths/terminal links uses owner) reads)))
                 (every? (fn [[path r]]
                           (or (not= :input-field (:kind r))
                               (= :request (first path))
                               (= [:command :request] (take 2 path)))) ports)))))


(defn verify-previews
  "Both request paths are supplied by the stored adapter. Check the original
   model reader and the three parser readers in each unchanged or edited cut."
  [source plan {:keys [births graph cuts]} original trusted]
  (let [issues (set (for [id (keys previews)] {:code :rename-projection-required :entity :fn :id id}))
        birth (get births (first (keys previews)))]
    (if (and birth graph (contains? cuts birth) (every? #(= birth (births %)) (keys previews))
             (every? (set (:exceptions plan)) issues))
      (try
        (let [at (revisions/structured-target-at source plan)
              appends (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
              cache (volatile! {})]
          (doseq [cut (subseq cuts >= birth)]
            (let [idx (ordinary/index-target (at cut) {})
                  uses (scoped/list-uses source (:by-id idx) appends (get-in source [:branch 0 :id]))]
              (doseq [id (keys previews)]
                (let [ctx (view/collect-frozen id idx)
                      snapshot (dissoc ctx :snapshot-id)
                      [previous cached] (get @cache id)
                      parts (partitions/command-partitions ctx id)]
                  (prove! (seq parts))
                  (let [analysis (if (= snapshot previous)
                                   cached
                                   (:analysis (compile/compile-stored (assoc ctx ::partitions/partitions parts) id trusted)))]
                    (prove! (= :checked (:status analysis)))
                    (check-preview idx (graph cut) uses original id analysis)
                    (vswap! cache assoc id [snapshot (select-keys analysis [:status :public-input :projections])]))))))
          (update plan :exceptions #(filterv (complement issues) %)))
        (catch clojure.lang.ExceptionInfo error
          (if (or (= ::paths/unsupported (:type (ex-data error)))
                  (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                             (some-> error ex-data :type namespace)))
            plan
            (throw error))))
      plan)))


(defn- checked-ports?
  [idx graph uses owner analysis]
  (let [links (into {} (map (juxt :from :source)) (:projections analysis))
        reads #(routes/supplied-reader-ownership graph owner %)
        fields (get-in analysis [:public-input :root :fields])
        expected (if (= item owner) [:item :wire-field] [:item :body])
        counts (cond (= item owner) {:item 3} (= pair-value owner) {:item 2 :body 1} :else {:item 3 :body 1})]
    (and (= :checked (:status analysis))
         (= expected (mapv :name fields))
         ;; The inherited coalesce argument was listed but never read from the caller.
         (when-let [supplied (reads :value)] (empty? (:readers supplied)))
         (or (= owner pair) (inherited-uuid? idx graph owner analysis))
         (every? (fn [[k n]]
                   (let [sites (:readers (reads k))
                         terminal [[owner []] [(slot idx owner (name k))]]]
                     (and (= n (count sites))
                          (= #{terminal} (set (map (partial paths/terminal links uses owner) sites))))))
                 counts))))


(defn- pair-writer?
  [idx graph uses analysis]
  (let [row (local-row idx pair-value value)
        sites (original-reads graph row)
        links (into {} (map (juxt :from :source)) (:projections analysis))]
    (and (= 3 (count sites))
         (= #{[[pair-value []] [value]]} (set (map (partial paths/terminal links uses pair-value) sites))))))


(defn- installed-parsers
  [{:keys [target root histories graph list-paths installed original projected]} plan
   {:keys [resolve-plan analyze isolated?]} issues]
  (let [lists (vec (sort (for [[id row] (:fns target)
                               :when (= [(parser :_inheritance-wire-uuid-list)] (:parent-ids row))] id)))
        owners (conj lists item pair pair-value)
        stamp (juxt :branch-id :change-id :change-revision)
        event #(revisions/single-root-event root (get-in histories [:fn %]))
        birth (event item)
        same? #(= (stamp birth) (stamp %))
        uses @list-paths]
    (prove! (and (= 4 (count lists)) (:change-revision birth)
                 (every? (fn [id]
                           (and (same? (event id)) (installed id) (migration/same-edn? (installed id) (original id))
                                (isolated? id)
                                (every? #(same? (revisions/single-root-event root (projected (:id %))))
                                        (get-in target [:bindings id])))) owners)))
    (let [rows (recover-rows target uses graph lists true)
          candidate (install target plan lists rows (:change-revision birth) true)
          idx (:target (resolve-plan candidate))
          storage (assoc idx :bindings (:by-id idx))
          issue {:code :cross-reference-input :entity :binding :id (:id (local-row target pair-value value))}]
      (prove! idx)
      (doseq [id owners]
        (doseq [row (get-in idx [:bindings id])] (inputs/validate-row! storage row))
        (let [analysis (analyze idx id)]
          (when (= pair-value id) (prove! (pair-writer? idx graph uses analysis)))
          (prove! (if (some #{id} lists)
                    (and (= :checked (:status analysis))
                         (= [:body] (mapv :name (get-in analysis [:public-input :root :fields]))))
                    (checked-ports? idx graph uses id analysis)))))
      (update candidate :exceptions #(filterv (complement (conj issues issue)) %)))))


(defn replay-installed
  "Restore the independently installed UUID callbacks without moving
   command writers that predate this package revision."
  [ctx plan checks]
  (let [issues (set (for [id [item pair-value]] {:code :rename-projection-required :entity :fn :id id}))]
    (if (every? (set (:exceptions plan)) issues)
      (try
        (installed-parsers ctx plan checks issues)
        (catch clojure.lang.ExceptionInfo error
          (if (= ::paths/unsupported (:type (ex-data error))) plan (throw error))))
      plan)))


(def command-parser (parser :parse-inheritance-command))


(defn- reader-stamp
  [{:keys [root projected]} change path]
  (let [events (mapv #(revisions/single-root-event root (projected %)) path)]
    (when (and (seq events) (every? #(= change ((juxt :change-id :change-revision) %)) events))
      (last (sort-by (juxt :created-at :id) events)))))


(defn command-frame
  "Install each command projection at the last edge of its own reader
   path. The earlier parser version has no such edges."
  [{:keys [target root histories graph list-paths installed original projected origins timeline] :as ctx}]
  (let [id command-parser
        [before after :as versions] (sort-by :created-at (get-in histories [:fn id]))
        change ((juxt :change-id :change-revision) after)]
    (when (and (= 2 (count versions)) (revisions/historical-event root [before])
               (revisions/single-root-event root [after]) (:change-revision after)
               (neg? (compare (:created-at before) (:created-at after)))
               (installed id) (migration/same-edn? (installed id) (original id))
               ((:reader-isolated? @timeline) id))
      (try
        (let [body (slot target id "body")
              sites (:readers (routes/supplied-reader-ownership graph id :body))
              pairs (mapv (fn [{:keys [uses slot-id]}]
                            (let [[via :as at] (scoped/replay-address @list-paths [uses [slot-id]])
                                  row (project id body (installed-alias target at))]
                              [row (reader-stamp ctx change via)])) sites)
              rows (mapv first pairs)
              stamps (mapv second pairs)]
          (when (and (= 78 (count rows) (count (set (map address rows))) (count (set (map :id rows))))
                     (every? some? stamps)
                     (not-any? #(or (origins (address %)) (projected (:id %)) (get-in target [:by-id (:id %)])) rows))
            {:owner id :input (get-in target [:fns id :input-type-fn-id])
             :routes (vec (sort-by :id rows)) :adapter-stamps (zipmap (map :id rows) stamps)}))
        (catch clojure.lang.ExceptionInfo error
          (when-not (= ::paths/unsupported (:type (ex-data error))) (throw error)))))))


(defn command-input?
  "Check every original read against the final compiled body, including batch callbacks."
  [{:keys [graph list-paths target]} analysis]
  (let [sites (:readers (routes/supplied-reader-ownership graph command-parser :body))
        links (into {} (map (juxt :from :source)) (:projections analysis))]
    (and (= :checked (:status analysis))
         (= [:body] (mapv :name (get-in analysis [:public-input :root :fields])))
         (= 78 (count sites))
         (= #{[[command-parser []] [(slot target command-parser "body")]]}
            (set (map (partial paths/terminal links @list-paths command-parser) sites))))))


(defn- request-relay
  [target owner writer source-field]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        ports (get-in target [:members input])
        json (ids/fn-id "web.crud" :parse-json-body)]
    (if (= json (:ref-fn-id writer))
      (when (= source-field (migration/derived-id :json-request-field json))
        {:id source-field :member {:fn-id input :slot-id source-field :id (ids/fn-slot-id input source-field)
                                   :position (inc (reduce max -1 (keep :position ports)))}})
      (let [{port :field :keys [type membership]} (query/request-port owner input ports (:id writer))]
        (when (and (= (:constraint type) (get-in target [:fns (:id type) :constraint]))
                   (not (get-in target [:fields (:id port)])))
          {:id (:id port) :slots {(:id port) port} :member membership})))))


(defn- command-request
  [{:keys [target root graph histories installed original projected member-events origins] :as ctx} owner isolated?]
  (let [[writer & more] (get-in target [:bindings owner])
        edge (:id writer)
        child (:ref-fn-id writer)
        call (revisions/historical-event root (projected edge))
        source (revisions/historical-event root (get-in histories [:binding edge]))
        input (get-in target [:fns owner :input-type-fn-id])]
    (when (and call source child (empty? more) (empty? (:scope-path writer))
               (= [command-parser] (get-in target [:fns owner :parent-ids]))
               (= child (:ref-fn-id source) (:ref-fn-id call))
               (= (:created-at source) (:created-at call))
               (= [(:slot-id source)] (:target-path writer))
               (= "body" (get-in target [:fields (:slot-id source) :name]))
               (installed owner) (migration/same-edn? (installed owner) (original owner))
               (isolated? child) ((:reader-isolated? @(:timeline ctx)) owner)
               (not-any? #(= "request" (get-in target [:fields (:slot-id %) :name])) (get-in target [:members input])))
      (let [[port & others] (filter #(= "request" (get-in target [:fields (:slot-id %) :name]))
                                    (get-in target [:members (get-in target [:fns child :input-type-fn-id])]))
            port-id (:slot-id port)
            event (revisions/single-root-event root (member-events (:id port)))
            layout (request-relay target owner writer port-id)
            sites (:readers (routes/supplied-reader-ownership graph owner :request))]
        (when (and layout port-id event (empty? others) (= 3 (count sites))
                   (every? #(= edge (first (:uses %))) sites)
                   (not (member-events (:id (:member layout)))))
          (let [row (project owner (:id layout) [[edge] [port-id]])
                stamp (last (sort-by :created-at [event call]))]
            (when-not (or (projected (:id row)) (origins (address row)))
              {:owner owner :input input :members [(:member layout)] :routes [row] :slots (:slots layout)
               :events [stamp] :adapter-stamps {(:id row) stamp}})))))))


(defn command-requests
  "Reuse the HTTP parser's optional argument. For the editor use the nullable
   query port, which is not the required Ring field of the inner reader."
  [ctx isolated?]
  (keep #(command-request ctx % isolated?) commands))


(defn- verified-request?
  [{:keys [graph list-paths target]} owner analysis required? expected]
  (let [sites (:readers (routes/supplied-reader-ownership graph owner :request))
        links (into {} (map (juxt :from :source)) (:projections analysis))
        [argument & more] (get-in analysis [:public-input :root :fields])]
    (and (= :checked (:status analysis)) (empty? more)
         (= :request (:name argument)) (= required? (:required-now? argument))
         (= expected (count sites))
         (= #{[[owner []] [(slot target owner "request")]]}
            (set (map (partial paths/terminal links @list-paths owner) sites))))))


(defn request-input?
  [ctx owner analysis]
  (verified-request? ctx owner analysis false 3))


(defn- request-member
  [idx owner]
  (let [[port & more] (filter #(= "request" (get-in idx [:fields (:slot-id %) :name]))
                              (get-in idx [:members (get-in idx [:fns owner :input-type-fn-id])]))]
    (when (empty? more) port)))


(defn- operation-frame
  [{:keys [graph target histories root member-events projected origins installed original]} [owner command]]
  (let [[writer & extra] (filter :ref-fn-id (get-in target [:bindings owner]))
        edge (:id writer)
        source (request-member target owner)
        destination (request-member target command)
        written (revisions/historical-event root (projected edge))
        declared (revisions/historical-event root (get-in histories [:binding edge]))
        local (revisions/historical-event root (member-events (:id source)))
        available (revisions/single-root-event root (member-events (:id destination)))]
    (when (and (installed owner) (migration/same-edn? (installed owner) (original owner))
               source destination written declared local available (empty? extra)
               (= (:created-at declared) (:created-at written))
               (= command (:ref-fn-id declared) (:ref-fn-id written) (:ref-fn-id writer))
               (= [] (:scope-path writer)) (= [(:slot-id declared)] (:target-path writer))
               (= "command" (get-in target [:fields (:slot-id declared) :name]))
               (true? (get-in target [:fields (:slot-id source) :required]))
               (false? (get-in target [:fields (:slot-id destination) :required])))
      (let [row (project owner (:slot-id source) [[edge] [(:slot-id destination)]])
            stamp (last (sort-by (juxt :created-at :id) [local available written]))
            sites (:readers (routes/supplied-reader-ownership graph owner :request))]
        (when (and (= 4 (count sites)) (= 3 (count (filter #(= edge (first (:uses %))) sites)))
                   (not (projected (:id row))) (not (origins (address row))))
          {:owner owner :input (:fn-id source) :routes [row] :events [stamp]
           :adapter-stamps {(:id row) stamp}})))))


(defn operation-frames
  "Use one request for the original model read and all three parser reads."
  [ctx pending]
  (keep (fn [[owner command :as entry]]
          (when (and (pending owner) (not (pending command))
                     (not-any? pending (get-in ctx [:target :fns owner :parent-ids])))
            (operation-frame ctx entry)))
        (sort (assoc previews application (first commands)))))


(defn operation-input?
  [ctx owner analysis]
  (verified-request? ctx owner analysis true 4))
