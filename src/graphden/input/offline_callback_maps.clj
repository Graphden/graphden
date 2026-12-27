(ns graphden.input.offline-callback-maps
  "Recover the ordered dictionary reads in original multi-argument route callbacks."
  (:refer-clojure :exclude [selector])
  (:require
    [clojure.set :as set]
    [clojure.walk :as walk]
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.renames :as renames]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.callback-map :as callback-map]
    [graphden.input.callback-storage :as callback-storage]
    [graphden.input.list-builder :as lists]
    [graphden.input.migration :as migration]
    [graphden.input.offline-execution-items :as execution-items]
    [graphden.input.offline-forwarded-defaults :as defaults]
    [graphden.input.offline-query-key :as query-key]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.rows :as input-rows]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.stored-route-scopes :as scopes]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.util.ns-path :as ns-path]))


(def ^:private handler (ids/slot-id (ids/fn-id "app.common" :assoc-handler) :handler))
(def ^:private selector callback-map/selector-id)
(def ^:private selector-ports [:envelope :preferred :secondary :fallback])


(defn- observed
  [graph owner writer abi field-keys]
  (let [{:keys [id slot-id ref-fn-id]} (:row abi)
        edge [owner slot-id ref-fn-id id]
        values (into {} (map #(vector % {:kind :supplied :envelope-key %})) field-keys)
        {:keys [complete? callback-map-probes reads]} (routes/callback-map-origin-index graph owner writer abi values)]
    (when (and complete? (= 1 callback-map-probes))
      (into {} (map (fn [[reader events]] [reader (into #{} (map :origin) events)]))
            (group-by :reader (filter (fn [{:keys [reader]}] (some #{edge} (:callbacks reader))) reads))))))


(defn- key-domains
  [readers samples]
  (reduce-kv
    (fn [by-reader key events]
      (reduce-kv (fn [out reader origins]
                   (if (some #(= key (:envelope-key %)) origins)
                     (update out reader (fnil conj #{}) key)
                     out))
                 by-reader events))
    (zipmap (keys readers) (repeat #{})) samples))


(defn- map-reads
  [graph owner writer abi absent]
  (let [sample (memoize #(observed graph owner writer abi %))
        readers (set (keys absent))
        ;; The cleanup method is invoked through the declared application
        ;; envelope. Include every physical alias of each declared name.
        declared (set (:parameters abi))
        exposed (if (::routes/cleanup? abi) (filter #(declared (:name %)) readers) readers)
        named (into declared (keep :name) exposed)
        physical (into (set (keys (:positional abi))) (map :slot-id) exposed)
        field-keys (into named physical)
        same-readers? #(and (map? %) (= readers (set (clojure.core/keys %))))]
    (when (and (seq readers) (every? #(same-readers? (sample %)) [field-keys named physical]))
      (when-let [samples (reduce (fn [proven key]
                                   (let [events (sample #{key})]
                                     (if (same-readers? events)
                                       (assoc proven key events)
                                       (reduced nil)))) {} field-keys)]
        (let [all (sample field-keys)
              domains (key-domains absent samples)
              reads (into []
                          (map (fn [[reader origins]]
                                 (let [candidates (domains reader)
                                       selected (into #{} (keep :envelope-key) (get all reader))]
                                   (when (and (= 1 (count origins)) (<= (count candidates) 2)
                                              (set/subset? selected candidates)
                                              (= (if (seq candidates) 1 0) (count selected)))
                                     {:reader reader :fallback (first origins)
                                      :keys (when (seq selected)
                                              (into [(first selected)] (sort-by str (set/difference candidates selected))))}))))
                          (sort-by (comp (juxt :uses :slot-id :fn-id) key) absent))]
          (when (every? some? reads) reads))))))


(defn- ordered-lookup
  [owner envelope [scope path] [preferred secondary] fallback]
  (let [id (migration/derived-id :callback-envelope-lookup owner scope path)
        row {:id id :fn-id owner :scope-path scope :target-path path
             :expression-kind "ref" :ref-fn-id selector :value-present false}
        literal (fn [value] {:expression-kind "value" :value-present true :value value})
        values [{:expression-kind "projection" :value-present false :projection-scope-path [] :projection-path [envelope]}
                (literal preferred) (literal secondary) fallback]]
    (into [row]
          (map (fn [port value]
                 (merge {:id (migration/derived-id :callback-envelope-operand id port)
                         :fn-id owner :scope-path (conj scope id)
                         :target-path [(ids/slot-id selector port)]}
                        value))
               selector-ports values))))


(defn- slots-at
  [{:keys [graph functions fields]} scope-owner]
  (into #{} (mapcat #(fields (:input-type-fn-id (functions %))))
        (lookups/inheritance-chain* scope-owner graph)))


(defn- frame-at
  [{:keys [rows]} owner path]
  (if-let [edge (peek path)] (:ref-fn-id (rows edge)) owner))


(defn- plain-projection?
  [{:keys [expression-kind target-path projection-path projection-scope-path] :as row}]
  (and (= "projection" expression-kind) (= [] projection-scope-path)
       (= target-path projection-path) (false? (:value-present row))
       (not-any? some? (map row [:type-override-fn-id :required :description :terminal :public-name]))))


(defn- local-writers
  [{:keys [graph by-port] :as context} owner [scope field]]
  (into []
        (mapcat (fn [length]
                  (let [prefix (subvec scope 0 length)
                        relative (subvec scope length)
                        frame (frame-at context owner prefix)
                        ancestor-ids (lookups/inheritance-chain* frame graph)]
                    (for [ancestor ancestor-ids
                          binding (by-port [ancestor relative field])
                          :when (and (some? (:expression-kind binding))
                                     (not (and (:installed-history context) (seq prefix) (:public-root binding))))]
                      [prefix binding]))))
        (range (inc (count scope)))))


(defn- open-address
  [context owner [_ field :as address]]
  (loop [[current _ :as address] address]
    (let [[[prefix row] & extra] (local-writers context owner address)]
      (cond
        (nil? row) address
        (and (empty? extra) (< (count prefix) (count current)) (plain-projection? row))
        (recur [prefix field])
        :else nil))))


(defn- item-address
  [{:keys [graph rows source-rows original-items] :as context} owner scope
   {:keys [fn-id slot-id list-slot-id item-owner item-id item-position]}]
  (let [[operand & more] (filter #(and (= :seq (:kind %)) (= list-slot-id (:slot-id %)))
                                 (bindings/collect-bindings fn-id graph))
        selected (get (:items operand) item-position)
        original (original-items item-id)
        fragment (source-rows (:binding-id original))
        row (rows item-id)
        local (:scope-path row)
        link (rows (:id fragment))
        builder (:ref-fn-id link)
        position (:position original)
        field (when (and (uuid? builder) (nat-int? position)) (ids/slot-id builder (str "item-" position)))
        source (or (:projection-slot-id selected)
                   (when (and (map? (:value selected)) (not (:literal selected)) (get-in selected [:value :as]))
                     (get-in graph [:slot-by-fn-name [item-owner (keyword (get-in selected [:value :as]))] :id])))
        address [(into scope local) [field]]]
    (when (and operand (empty? more) selected (= item-id (:id selected)) (= slot-id source)
               original (nil? (:ref-fn-id original)) (not (:literal original))
               (= slot-id (get-in graph [:slot-by-fn-name [item-owner (keyword (get-in original [:value :as]))] :id]))
               (= item-owner (or (:binder-fn-id operand) fn-id))
               fragment (:list-append fragment) (= list-slot-id (:slot-id fragment))
               (some #{(:fn-id fragment)} (lookups/inheritance-chain* fn-id graph))
               (= (:fn-id fragment) (:fn-id row) (:fn-id link)) (= [(:id fragment)] local)
               (= [] (:scope-path link)) (= [list-slot-id] (:target-path link))
               (= "ref" (:expression-kind link)) (= builder (:builder-id (lists/origin (:fn-id fragment) list-slot-id (:id fragment))))
               (= item-id (ids/binding-list-item-id (:id fragment) position))
               (= "projection" (:expression-kind row)) (false? (:value-present row))
               (= [] (:projection-scope-path row)) (= [slot-id] (:projection-path row))
               (= [field] (:target-path row))
               (= [[scope row]] (local-writers context owner address)))
      address)))


(defn- reader-address
  [{:keys [graph list-uses] :as context} writer owner {:keys [fn-id uses slot-id item-id] :as reader}]
  (when (= writer (first uses))
    (let [[scope] (scoped/replay-address list-uses [(subvec uses 1) []])
          visible (slots-at context fn-id)
          field (if (visible slot-id)
                  slot-id
                  (let [[one & more] (seq (routes/native-reader-slots graph reader))]
                    (when (empty? more) one)))]
      (when (visible field)
        (let [target (frame-at context owner scope)]
          (cond
            (not= fn-id target)
            (when-not item-id
              (or (query-key/moved-reader context scope fn-id target field)
                  (when (execution-items/checked-key-port? context (peek scope) fn-id target field)
                    [scope [field]])))
            item-id (when (and (= field slot-id) (item-address context owner scope reader))
                      [scope [slot-id]])
            :else [scope [field]]))))))


(defn- optional-writer?
  "A forwarded nullable argument may have a separate optional copy.
   Only that exact copy can supply the original callback fallback."
  [{:keys [installed-history stored-fields members functions source-rows]} slot
   {:keys [fn-id target-path id ref-fn-id expression-kind]}]
  (when (and installed-history (= "ref" expression-kind) (uuid? ref-fn-id)
             (= [fn-id slot ref-fn-id] ((juxt :fn-id :slot-id :ref-fn-id) (source-rows id))))
    (let [field (stored-fields slot)
          copy (defaults/optional-field-id slot)
          ports (members (:input-type-fn-id (functions fn-id)))
          [port & more] (filter #(#{slot copy} (:slot-id %)) ports)]
      (and (defaults/nullable-alias? field) (:required field) (nil? (:org-id field))
           (= [copy] target-path [(:slot-id port)]) (empty? more)
           (= {:value nil} (:input-default port))
           (= (assoc field :id copy :required false) (stored-fields copy))))))


(defn- original-writer-address
  [{:keys [list-uses rows relocated] :as context} writer owner {:keys [binding-id uses slot-id fn-id kind]}]
  (when (and (= :writer kind) (= writer (first uses)))
    (let [[scope] (scoped/replay-address list-uses [(subvec uses 1) []])
          row (rows binding-id)
          field (:target-path row)]
      (when (and row (= fn-id (frame-at context owner scope))
                 (= [] (:scope-path row)) (some? (:expression-kind row))
                 (or (= [slot-id] field) (= field (relocated binding-id))
                     (optional-writer? context slot-id row)
                     (and (:installed-history context)
                          (= field [(migration/derived-id :lexical-field binding-id)])
                          (= [(:fn-id row) slot-id] ((juxt :fn-id :slot-id) (get-in context [:source-rows binding-id])))
                          (or (= fn-id (:fn-id row)) (= [(:fn-id row)] (get-in context [:graph :fn-map fn-id :parent-ids])))
                          (#{"ref" "value"} (:expression-kind row)))))
        [scope field]))))


(defn- read-fallback
  [context writer owner original]
  (if (= :absent (:kind original))
    {:expression-kind "value" :value-present true :value nil}
    (when-let [[scope path] (original-writer-address context writer owner original)]
      {:expression-kind "projection" :value-present false
       :projection-scope-path scope :projection-path path})))


(defn- dictionary-fallback
  [{:keys [graph list-uses stored-fields] :as context} writer owner [scope :as address] original]
  (or (read-fallback context writer owner original)
      (let [{:keys [kind edge uses parameter]} original]
        (when (and (= :positional kind) (= writer (first uses)) (= 4 (count edge)))
          (let [[_ _ target original-edge] edge
                [prefix] (scoped/replay-address list-uses [(conj (subvec uses 1) original-edge) []])
                [field & others] (filter #(= (name parameter)
                                             (or (get-in graph [:slot-map % :name]) (:name (stored-fields %))))
                                         (slots-at context target))
                source [prefix [field]]]
            (when (and field (empty? others) (= original-edge (peek prefix))
                       (= target (frame-at context owner prefix))
                       (<= (count prefix) (count scope)) (= prefix (subvec scope 0 (count prefix)))
                       (not= address source) (empty? (local-writers context owner source)))
              {:expression-kind "projection" :value-present false
               :projection-scope-path prefix :projection-path [field]}))))))


(defn- plain-dictionary-projections
  [context writer owner envelope reads]
  (let [raw (filter :keys reads)
        rows (mapv (fn [{:keys [reader fallback] field-keys :keys}]
                     (when-let [address (some->> (reader-address context writer owner reader) (open-address context owner))]
                       (when-let [default (dictionary-fallback context writer owner address fallback)]
                         (ordered-lookup owner envelope address field-keys default))))
                   raw)]
    (when (and (seq rows) (every? seq rows))
      (let [combined (into [] cat rows)]
        (when (= (count combined) (count (set (map (juxt :scope-path :target-path) combined))))
          combined)))))


(defn- index-rows
  [context rows]
  (assoc context
         :rows rows
         :by-port (group-by (juxt :fn-id :scope-path :target-path) (vals rows))
         :ref-scopes (group-by (juxt :fn-id :scope-path)
                               (filter #(= "ref" (:expression-kind %)) (vals rows)))))


(defn- source-index
  "Each accepted callback changes the target. The original source rows and
   their lookup caches stay fixed for one replay over that source."
  [source]
  {:graph (assoc (lookups/build-lookups {:fns (:fn source) :slots (:slot source) :fn-slots (:fn-slot source)
                                         :bindings (:binding source) :list-items (:binding-list-item source)})
                 :namespace-paths (ns-path/path-map (:ns source)))
   :source-rows (into {} (map (juxt :id identity)) (:binding source))})


(defn- source-context
  [source target index]
  (let [rows (into {} (map (juxt :id identity)) (:input-binding target))
        list-ids (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
        members (group-by :fn-id (:fn-slot target))]
    (index-rows
      (assoc index
             :fields (update-vals members #(into #{} (map :slot-id) %))
             :functions (into {} (map (juxt :id identity)) (:fn target))
             :stored-fields (into {} (map (juxt :id identity)) (:slot target))
             :members members
             :list-uses (scoped/list-uses source rows list-ids (:id (first (:branch source))))
             :relocated (constantly nil))
      rows)))


(defn- planned-source-context
  ([source plan] (planned-source-context source plan (source-index source)))
  ([source plan index]
   (let [entities [:fn :fn-slot :slot :input-binding]
         plan (select-keys plan [:changes :additions])]
     (source-context source (migration/target-snapshot source (update-vals plan #(select-keys % entities))) index))))


(defn- refresh-target
  [base source plan]
  (merge base (planned-source-context source plan (select-keys base [:graph :source-rows]))))


(defn- writer-trace
  [context owner address]
  (loop [address address
         visited #{}]
    (when-not (visited address)
      (let [[[prefix row] & extra] (local-writers context owner address)]
        (when (empty? extra)
          (if (= "projection" (:expression-kind row))
            (recur [(into prefix (:projection-scope-path row)) (:projection-path row)] (conj visited address))
            (cond-> {:address address :visited (conj visited address)} row (assoc :writer (:id row)))))))))


(defn- existing-origin
  [context owner address]
  (some-> (writer-trace context owner address) (dissoc :visited)))


(defn- forwarding-path
  [context owner address]
  (loop [[current :as address] address
         steps []]
    (let [[[prefix row] & extra] (local-writers context owner address)]
      (cond
        (nil? row) {:address address :steps steps}
        (seq extra) nil
        (= "projection" (:expression-kind row))
        (when (and (not-any? #(= address (first %)) steps)
                   (or (< (count prefix) (count current))
                       (and (callback-map/action-result-reader? row)
                            (not= (:fn-id row) (frame-at context owner prefix)))
                       (and (:installed-history context) (= prefix current)
                            (= (:fn-id row) (frame-at context owner prefix))
                            (= (:target-path row)
                               [(get-in context [:stored-fields (first (:projection-path row)) :source-slot-id])]))))
          (when-let [source (callback-map/forwarding-source row)]
            (recur [prefix source] (conj steps [address (:id row)]))))
        (seq steps) {:address address :steps steps :writer (:id row)}
        :else nil))))


(defn- fallback-claim
  [context owner fallback]
  (if (= "projection" (:expression-kind fallback))
    (when-let [{:keys [visited] :as trace}
               (writer-trace context owner [(:projection-scope-path fallback) (:projection-path fallback)])]
      {:logical-fallback (dissoc trace :visited) :protected visited})
    (when fallback {:logical-fallback fallback})))


(defn- matching-selection?
  [claim other]
  (migration/same-edn? (select-keys claim [:keys :logical-fallback])
                       (select-keys other [:keys :logical-fallback])))


(defn- split-forwarded-selection
  [{:keys [rows stored-fields query-label] :as context} owner envelope protected claims & [retained?]]
  (let [per-reader (group-by :physical claims)
        intermediates (into #{} (comp (mapcat #(rest (:steps %))) (map first)) claims)
        parameter #(when query-label (callback-map/query-reader stored-fields (rows %)))
        parts (for [[address [claim & others]] per-reader]
                (let [[[physical projection]] (:steps claim)
                      query (parameter projection)]
                  (when (and (= physical address)
                             (or (= (second address) [(peek (:keys claim))])
                                 (and (= :param-name query)
                                      (query-key/ordered-label? query-label (second address) (:keys claim))))
                             (not (protected address)) (not (intermediates address))
                             (or query (callback-map/generated-forwarding? (rows projection))
                                 (and (:installed-history context) (callback-map/form-projection? owner (rows projection)))
                                 (and (:installed-history context)
                                      (or (callback-map/branch-command-reader? (rows projection))
                                          (callback-map/branch-fallback-matches? rows (first (:address claim))
                                                                                 (rows projection) (:fallback claim))))
                                 (callback-map/ordinary-lexical-reader? rows (rows projection))
                                 (and (:installed-history context)
                                      (callback-map/lexical-reader? {:bindings rows :fields stored-fields} (rows projection)))
                                 (callback-map/cohort-reader? rows (rows projection)))
                             (every? (partial matching-selection? claim) others))
                    (when-let [{:keys [address projection edges claims parts]}
                               (query-key/scoped-selection context owner address projection)]
                      (let [rows (ordered-lookup owner envelope address (:keys claim) (:fallback claim))]
                        (cond-> {:rows rows :forwarded (assoc claims (:id (first rows)) projection)}
                          edges (assoc :query-edges edges :query-parts parts)))))))]
    (when (every? some? parts)
      (let [result (apply merge-with into parts)
            requests (filter #(= :request (parameter (second (first (:steps %))))) claims)]
        (if (and (seq requests) (not retained?))
          (when (= (count claims) (count requests))
            (when-let [unused (query-key/unused-request context owner protected claims)]
              (update result :rows conj unused)))
          result)))))


(defn- forwarded-dictionary-projections
  [context writer owner envelope reads & [group-handler separate?]]
  (let [claims (mapv (fn [{:keys [reader fallback] field-keys :keys}]
                       (when-let [physical (reader-address context writer owner reader)]
                         (if field-keys
                           (when-let [trace (forwarding-path context owner physical)]
                             (let [original fallback
                                   fallback (dictionary-fallback context writer owner physical original)]
                               (when-let [claim (fallback-claim context owner fallback)]
                                 (when (or (nil? (:writer trace))
                                           (and (= (:writer trace) (:binding-id original))
                                                (= (select-keys trace [:address :writer]) (:logical-fallback claim))))
                                   (assoc (merge trace claim) :physical physical :keys field-keys :fallback fallback)))))
                           (when-let [trace (writer-trace context owner physical)]
                             {:protected (:visited trace)}))))
                     reads)
        raw (filter :keys claims)
        protected (into #{} (mapcat :protected) claims)]
    (when (and (seq raw) (every? some? claims))
      (let [groups (for [[address [claim & others :as group]] (group-by :address raw)]
                     (if (and (not-any? :writer group) (not (protected address))
                              (not (and separate? (separate? address)))
                              (every? (partial matching-selection? claim) others))
                       {:rows (ordered-lookup owner envelope address (:keys claim) (:fallback claim))}
                       (or (when group-handler (group-handler protected address group))
                           (split-forwarded-selection context owner envelope protected group))))]
        (when (every? some? groups)
          (apply merge-with into groups))))))


(defn- item-dictionary-projections
  [context writer owner envelope reads]
  (let [claims (mapv (fn [{:keys [reader fallback] field-keys :keys}]
                       (let [physical (reader-address context writer owner reader)
                             address (some->> physical (open-address context owner))
                             reaches (when (and physical (nil? field-keys))
                                       (:address (existing-origin context owner physical)))]
                         {:address address :reaches reaches :keys field-keys :item? (some? (:item-id reader))
                          :fallback (when (and field-keys address)
                                      (dictionary-fallback context writer owner address fallback))}))
                     reads)
        raw (filter :keys claims)
        groups (group-by :address (filter :address claims))
        protected (into #{} (keep :reaches) claims)]
    (when (and (seq raw) (every? #(and (:address %) (:fallback %)) raw))
      (let [rows (for [[address consumers] groups
                       :let [[claim & others] (filter :keys consumers)]
                       :when claim]
                   (when (and (not (protected address))
                              (or (empty? others) (some :item? consumers))
                              (or (not-any? :item? consumers) (every? :keys consumers))
                              (every? #(migration/same-edn? (select-keys claim [:keys :fallback])
                                                            (select-keys % [:keys :fallback])) others))
                     (ordered-lookup owner envelope address (:keys claim) (:fallback claim))))]
        (when (every? some? rows)
          (into [] cat rows))))))


(defn- dictionary-projections
  [context writer owner envelope reads]
  ((if (some (comp :item-id :reader) reads) item-dictionary-projections plain-dictionary-projections)
   context writer owner envelope reads))


(defn- copy-capture
  [owner [scope field] [source path]]
  {:id (migration/derived-id :callback-envelope-original-read owner scope field)
   :fn-id owner :scope-path scope :target-path field :value-present false
   :expression-kind "projection" :projection-scope-path source :projection-path path})


(defn- writer-capture
  [context writer owner [scope path :as address] {:keys [binding-id] :as fallback}]
  (let [current (existing-origin context owner address)
        original (original-writer-address context writer owner fallback)]
    (cond
      (or (= binding-id (:writer current))
          (and original (= original (:address current)))) []
      :else
      (when-let [target (and original (open-address context owner [scope path]))]
        (when-not (= original target)
          [(copy-capture owner target original)])))))


(defn- local-default
  [{:keys [by-port]} target path]
  (let [[row & others] (by-port [target [] path])]
    (when (and row (empty? others) (input-rows/default-source? row)
               (= [] (:projection-scope-path row)))
      (:projection-path row))))


(defn- positional-capture
  [{:keys [graph list-uses] :as context} writer owner [scope [field] :as address] reader
   {:keys [edge uses parameter]}]
  (when (and (= writer (first uses)) (= 4 (count edge)))
    (let [[_ _ target original-edge] edge
          [prefix] (scoped/replay-address list-uses [(conj (subvec uses 1) original-edge) []])
          ports (filter #(= (name parameter) (get-in graph [:slot-map % :name])) (slots-at context target))
          [port & several] ports]
      (when (and (empty? several) (= original-edge (peek prefix))
                 (let [current (frame-at context owner prefix)]
                   (or (= target current)
                       (and (= prefix scope) (= field port) (= :item parameter)
                            (execution-items/checked-key-port? context original-edge target current field))))
                 (<= (count prefix) (count scope)) (= prefix (subvec scope 0 (count prefix))))
        (let [current (existing-origin context owner address)]
          (if port
            (if (or (= [prefix [port]] (:address current))
                    (and (= owner (ids/fn-id "app.mcp" :_mcp-dispatch))
                         (= target (ids/fn-id "app.branches" :_list-branches-as-json-item))
                         (= :item parameter) (= prefix (first (:address current))) (nil? (:writer current))
                         (= [port] (local-default context target (second (:address current))))))
              []
              (when (= address (open-address context owner address))
                [(copy-capture target [(subvec scope (count prefix)) [field]] [[] [port]])]))
            (let [parameters (get-in graph [:fn-map target :lambda-params])]
              ;; An explicit unary callback also routes its sole value to
              ;; the original nested ports before a root field is needed.
              (when (and (or (nil? parameters)
                             (and current (contains? #{[parameter] [(name parameter)]} parameters)))
                         (nil? (:writer current))
                         (= parameter ((renames/hof-lambda-slot-routes target [parameter] graph) (:slot-id reader))))
                []))))))))


(defn- isolated-item-copy?
  [context writer owner counts address fallback copies]
  (let [source (original-writer-address context writer owner fallback)
        [scope _] address
        [parent _] source
        [copy & more] copies]
    (and (= :writer (:kind fallback)) source copy (empty? more)
         (< (count parent) (count scope)) (= parent (subvec scope 0 (count parent)))
         (= {:address address} (existing-origin context owner address))
         (= (:binding-id fallback) (:writer (existing-origin context owner source)))
         (= 1 (get counts address)) (nil? (get-in context [:rows (:id copy)]))
         (= copy (copy-capture owner address source)))))


(defn- fixed-projections
  [context writer owner reads]
  (let [consumers (delay
                    (let [origins (mapv (fn [{:keys [reader]}]
                                          (when-let [address (reader-address context writer owner reader)]
                                            (:address (existing-origin context owner address))))
                                        reads)]
                      (when (every? some? origins) (frequencies origins))))
        rows (mapv (fn [{:keys [reader fallback]}]
                     (when-let [address (reader-address context writer owner reader)]
                       (let [rows (case (:kind fallback)
                                    :writer (writer-capture context writer owner address fallback)
                                    :positional (positional-capture context writer owner address reader fallback)
                                    nil)]
                         (when (or (nil? (:item-id reader)) (= [] rows)
                                   (and (seq rows) (isolated-item-copy? context writer owner @consumers address fallback rows)))
                           rows))))
                   (remove :keys reads))]
    (when (every? some? rows)
      (into [] (comp cat (distinct)) rows))))


(def ^:private handler-owner (ids/fn-id "app.common" :assoc-handler))


(def ^:private route-parts
  #{handler-owner
    (ids/fn-id "app.common" :method-map)
    (ids/fn-id "app.common" :_method-map-with-middleware)})


(defn- route-part?
  [functions target]
  (or (route-parts target)
      (let [description (:constraint (functions target))]
        (and (vector? description)
             (contains? #{"graphden.input/list-constructor/1" "graphden.input/list-constructor/2"}
                        (first description))))))


(defn- route-reference-scopes
  [{:keys [graph functions ref-scopes] :as context} root]
  (letfn [(visit
            [scope seen]
            (let [node (frame-at context root scope)]
              (cond
                (or (= handler-owner node)
                    (seen node) (>= (count scope) 8)) []
                :else
                (into []
                      (mapcat (fn [from]
                                (let [prefix (subvec scope 0 from)
                                      relative (subvec scope from)
                                      owner (frame-at context root prefix)
                                      lineage (lookups/inheritance-chain* owner graph)]
                                  (for [base lineage
                                        edge (ref-scopes [base relative])
                                        :when (route-part? functions (:ref-fn-id edge))]
                                    (conj scope (:id edge))))))
                      (range (inc (count scope)))))))]
    ;; Stop traversal at the actual handler slot; the callback's own
    ;; references do not participate in the route location.
    (loop [pending [[]] found #{} seen #{}]
      (if-let [scope (peek pending)]
        (if (seen scope)
          (recur (pop pending) found seen)
          (let [expanded (visit scope (into #{} (map #(frame-at context root (subvec scope 0 %))) (range (count scope))))]
            (if (= handler-owner (frame-at context root scope))
              (recur (pop pending) (conj found scope) (conj seen scope))
              (recur (into (pop pending) expanded) found (conj seen scope)))))
        found))))


(defn- compare-row
  [row]
  (select-keys row [:fn-id :slot-id :ref-fn-id :value :value-present :type-override-fn-id
                    :resolver-fn-id :required :description :terminal :list-append :list-closed]))


(defn- stable-binding
  [{:keys [branch versions]} {:keys [id org-id] :as row}]
  (let [[version & later] (versions id)]
    (when (and version (empty? later) (nil? org-id) (nil? (:deleted-at version))
               (= branch (:branch-id version)) (pos-int? (:change-revision version))
               (uuid? (:change-id version)) (:created-at version)
               (migration/same-edn? (compare-row row) (compare-row version)))
      version)))


(def ^:private stamp-keys [:branch-id :change-id :change-revision :created-at :author-id :author-label])


(defn- copy-version
  [entity foreign row stamp]
  (assoc (merge row (select-keys stamp stamp-keys))
         foreign (:id row) :id (migration/derived-id :callback-envelope-version entity (:id row) (:id stamp))))


(defn- compact-selector
  [{:keys [view operand-versions source-ids]} target receipt stamp selection]
  (when-let [encoded (callback-storage/encode-selector view target receipt selection)]
    (let [ids (mapv #(callback-storage/operand-id (:id selection) %) callback-storage/ports)
          same-birth? (fn [id]
                        (let [[version & later] (operand-versions id)
                              expected (copy-version :input-binding :input-binding-id
                                                     (get-in view [:bindings id]) stamp)]
                          (and (empty? later) (= expected version)
                               (not (source-ids id)) (not (source-ids (:id version))))))]
      (when (and (same-birth? (:id selection)) (every? same-birth? ids))
        {:encoded encoded :operands ids}))))


(defn- compact-callback
  [{:keys [source-rows function-versions planned-versions selectors] :as data}
   {:keys [id constraint] :as row}]
  (let [[receipt & extra] (callback-map/entries row)
        [writer] receipt
        [original & later] (function-versions id)
        [version & duplicate] (planned-versions id)]
    (when (and receipt (empty? extra) (not (callback-map/packed? row)) original
               (empty? later) version (empty? duplicate)
               (= (:id original) (:id version))
               (nil? (:deleted-at original)) (= (:branch data) (:branch-id original))
               (= constraint (:constraint version)))
      (when-let [stamp (stable-binding data (source-rows writer))]
        (let [selected (into []
                             (keep (partial compact-selector data id receipt stamp))
                             (selectors id))]
          (when (seq selected)
            {:owner id
             :constraint (:constraint (callback-map/pack row (mapv :encoded selected)))
             :operands (into #{} (mapcat :operands) selected)}))))))


(defn compact-selectors
  "Pack only generated selector operands whose identities and historical rows
   are reproduced exactly. Run after the final archive replay."
  [source {:keys [additions changes] :as plan}]
  (let [added-bindings (:input-binding additions)
        source-ids (into #{} (map :id) (concat (:input-binding source) (:input-binding-version source)))
        data {:branch (get-in source [:branch 0 :id])
              :source-rows (into {} (map (juxt :id identity)) (:binding source))
              :source-ids source-ids
              :versions (group-by :binding-id (:binding-version source))
              :operand-versions (group-by :input-binding-id (:input-binding-version additions))
              :function-versions (group-by :fn-id (:fn-version source))
              :planned-versions (group-by :fn-id (:fn-version changes))
              :selectors (group-by :fn-id (filter #(= selector (:ref-fn-id %)) added-bindings))
              :view {:members (group-by :fn-id (:fn-slot additions))
                     :fields (into {} (map (juxt :id identity)) (:slot additions))
                     :bindings (into {} (keep (fn [[id [row & extra]]]
                                                (when (empty? extra) [id row])))
                                     (group-by :id added-bindings))}}
        selected (into [] (keep (partial compact-callback data)) (:fn changes))]
    (if (seq selected)
      (let [constraints (into {} (map (juxt :owner :constraint)) selected)
            removed (into #{} (mapcat :operands) selected)
            attach (fn [id-key rows]
                     (mapv #(if-let [constraint (constraints (id-key %))]
                              (assoc % :constraint constraint)
                              %) rows))]
        (-> plan
            (update-in [:changes :fn] (partial attach :id))
            (update-in [:changes :fn-version] (partial attach :fn-id))
            (update-in [:additions :input-binding] #(filterv (complement (comp removed :id)) %))
            (update-in [:additions :input-binding-version]
                       #(filterv (complement (comp removed :input-binding-id)) %))
            (update-in [:mapping :binding-origins] #(into {} (remove (comp removed val)) %))))
      plan)))


(defn- add-rows
  [plan additions stamp]
  (let [versions (fn [entity foreign rows]
                   (map (fn [row]
                          (copy-version entity foreign
                                        (if (= entity :fn) (dissoc row :parent-ids :org-id :namespace-id)
                                            (dissoc row :org-id))
                                        stamp)) rows))]
    (-> plan
        (update :additions #(merge-with into % additions))
        (update-in [:additions :fn-version] into (versions :fn :fn-id (:fn additions)))
        (update-in [:additions :fn-slot-version] into (versions :fn-slot :fn-slot-id (:fn-slot additions)))
        (update-in [:additions :input-binding-version] into
                   (map #(copy-version :input-binding :input-binding-id % stamp) (:input-binding additions))))))


(defn- member
  [record field position]
  {:id (ids/fn-slot-id record field) :fn-id record :slot-id field :position position})


(defn- selector-additions
  [{:keys [functions selector-declaration]}]
  (when-not (functions selector)
    (let [ns-label (:namespace selector-declaration)
          definition (assoc selector-declaration :name :_callback-envelope-value)
          records (group-by :kind (parse/base-declaration-records definition (:args definition) {}))
          ns-id (:namespace-id (functions (ids/fn-id ns-label :get)))
          descriptor (migration/input-type-record {:id selector})
          callable (-> (:fn records) first (dissoc :kind)
                       (assoc :namespace-id ns-id :input-type-fn-id (:id descriptor)))]
      {:fn [descriptor callable]
       :slot (mapv #(dissoc % :kind) (:slot records))
       :fn-slot (mapv #(migration/input-membership-record callable (dissoc % :kind)) (:fn-slot records))})))


(defn- private-input
  [target writer]
  (let [record (migration/derived-id :callback-envelope-input target writer)
        dictionary (migration/derived-id :callback-envelope-domain target writer)
        field (migration/derived-id :callback-envelope-field target writer)]
    {:field field :record record
     :additions {:fn [{:id record :parent-ids []}
                      {:id dictionary :parent-ids [] :constraint [:map :any :any]}]
                 :slot [{:id field :name "arg" :type-fn-id dictionary :required true}]
                 :fn-slot [(member record field 0)]}}))


(defn- displaced-writer
  [{:keys [rows source-rows] :as context} writer target
   {:keys [reader fallback]}]
  (let [{binding :binding-id raw-slot :slot-id actual :fn-id origin-uses :uses} fallback
        row (rows binding)]
    (when (and (nil? (:item-id reader)) (= :writer (:kind fallback)) (= actual (:fn-id reader) (:fn-id row))
               (= origin-uses (:uses reader))
               (= [] (:scope-path row)) (= [raw-slot] (:target-path row))
               (some? (:expression-kind row)) (stable-binding context (source-rows binding)))
      (when-let [[_ path] (reader-address context writer target reader)]
        (when (not= [raw-slot] path)
          [binding path])))))


(defn- rewrite-paths
  [paths id-key row]
  (if-let [path (paths (id-key row))] (assoc row :target-path path) row))


(defn- bind-lexical-field
  [{:keys [functions fields members rows stored-fields source-rows] :as context} original]
  (let [{:keys [binding-id slot-id fn-id]} original
        row (rows binding-id)
        input (:input-type-fn-id (functions fn-id))
        definition (stored-fields slot-id)
        declared (members input)]
    (when (and (uuid? input) (contains? functions input) (= fn-id (:fn-id row))
               (= "ref" (:expression-kind row)) (= [] (:scope-path row)) (= [slot-id] (:target-path row))
               (stable-binding context (source-rows binding-id))
               (not ((get fields input #{}) slot-id))
               (some? (:name definition))
               (not-any? #(= (:name definition) (:name (stored-fields %))) (slots-at context fn-id)))
      {:origin binding-id
       :member (member input slot-id (inc (reduce max -1 (map :position declared))))})))


(defn- restore-writer-slots
  [{:keys [rows] :as context} writer target reads]
  (let [relocated (into {} (keep (partial displaced-writer context writer target)) reads)
        context (-> context
                    (assoc :relocated relocated)
                    (index-rows (update-vals rows (partial rewrite-paths relocated :id))))
        borrowed (into [] (comp (map :fallback) (filter #(= :writer (:kind %)))
                                (keep (partial bind-lexical-field context)) (distinct)) reads)
        borrowed (into []
                       (mapcat (fn [[_ claims]]
                                 (let [ordered (sort-by (comp :slot-id :member) claims)
                                       position (get-in (first ordered) [:member :position])]
                                   (map-indexed #(assoc-in %2 [:member :position] (+ position %1)) ordered))))
                       (sort-by key (group-by (comp :fn-id :member) borrowed)))
        context (reduce (fn [current {:keys [fn-id slot-id]}]
                          (update-in current [:fields fn-id] (fnil conj #{}) slot-id))
                        context (map :member borrowed))]
    {:context context :relocated relocated :borrowed borrowed}))


(defn- installed-route
  [context source-row scope record {:keys [rows forwarded query-edges query-parts]} fixed]
  (let [{writer :id caller :fn-id target :ref-fn-id} source-row
        rows (into (into (vec rows) fixed) (sort-by :id (vals query-edges)))
        claims (into #{} (keep (fn [{:keys [fn-id id]}] (when (= target fn-id) id))) rows)
        addresses (map (juxt :fn-id :scope-path :target-path) rows)
        occupied? (fn [address]
                    (some :expression-kind ((:by-port context) address)))]
    (when (and (seq claims) (= (* 2 (count query-edges)) (count query-parts))
               (= (count rows) (count (set addresses)))
               (not-any? occupied? addresses)
               (not (occupied? [caller scope [handler]])))
      {:rows rows :scope scope
       :constraint (callback-map/declaration writer caller record claims forwarded)})))


(defn- install
  [plan context {:keys [source scope rows constraint stamp additions relocated borrowed activation]}]
  (let [{writer :id caller :fn-id target :ref-fn-id} source
        retarget (fn [id-key record]
                   (cond-> (rewrite-paths relocated id-key record)
                     (= writer (id-key record)) (assoc :scope-path scope)))
        attach (fn [id-key record]
                 (cond-> record (= target (id-key record)) (assoc :constraint constraint)))
        additions (merge-with into (selector-additions context) additions {:input-binding rows :fn-slot (mapv :member borrowed)})
        shifted (into (conj (set (keys relocated)) writer) (map :origin) borrowed)]
    (-> plan
        (update :exceptions #(filterv (fn [{:keys [code id]}]
                                        (not (and (= :cross-reference-input code) (shifted id)))) %))
        (update-in [:additions :input-binding] #(mapv (partial retarget :id) %))
        (cond-> (not activation) (update-in [:additions :input-binding-version] #(mapv (partial retarget :input-binding-id) %)))
        (update-in [:changes :fn] #(mapv (partial attach :id) %))
        (cond-> (not activation) (update-in [:changes :fn-version] #(mapv (partial attach :fn-id) %)))
        (update-in [:mapping :binding-origins]
                   #(into {} (map (fn [[[[owner scope] path] id]]
                                    [[[owner scope] (get relocated id path)] id]))
                          (dissoc % [[caller []] [handler]])))
        (update-in [:mapping :binding-origins] into
                   (cons [[[caller scope] [handler]] writer]
                         (map (fn [{:keys [fn-id scope-path target-path id]}]
                                [[[fn-id scope-path] target-path] id]) rows)))
        (add-rows additions stamp))))


(defn- read-existed?
  [{:keys [branch function-versions list-uses source-rows] :as context}
   cutoff {:keys [reader fallback]}]
  (let [item-id (:item-id reader)
        item (get-in context [:original-items item-id])
        [birth & later] (get-in context [:item-history item-id])
        columns [:binding-id :position :value :literal :org-id :ref-fn-id]
        paths (into (set (:uses reader)) (:uses fallback))
        frames (into (set (keep identity [(:fn-id reader) (:fn-id fallback)]))
                     (mapcat (fn [[owner _ target]] [owner target])) (:callbacks reader))]
    (and (or (nil? item-id)
             (and item birth (empty? later)
                  (every? (fn [id]
                            (let [version (stable-binding context (source-rows id))]
                              (and version (<= (:change-revision version) cutoff))))
                          (cond-> [(:binding-id item)] (= :writer (:kind fallback)) (conj (:binding-id fallback))))
                  (= branch (:branch-id birth)) (nil? (:deleted-at birth))
                  (pos-int? (:change-revision birth)) (<= (:change-revision birth) cutoff)
                  (migration/same-edn? (mapv item columns) (mapv birth columns))))
         (every? (fn [id]
                   (let [[version & later] (function-versions id)]
                     (and version (empty? later) (= branch (:branch-id version))
                          (nil? (:deleted-at version)) (pos-int? (:change-revision version))
                          (<= (:change-revision version) cutoff))))
                 frames)
         (every? (fn [id]
                   (let [revision (or (get-in list-uses [id :revision])
                                      (some-> (stable-binding context (source-rows id)) :change-revision))]
                     (and revision (<= revision cutoff))))
                 paths))))


(defn- published-parameters
  [{:keys [lambda-params]}]
  (when (and (vector? lambda-params)
             (every? #(or (string? %) (simple-keyword? %)) lambda-params))
    (let [names (mapv keyword lambda-params)]
      (when (and (= (count names) (count (set names))) (every? simple-keyword? names))
        names))))


(defn- installed-use
  [{:keys [branch versions source-rows list-uses item-history projected]} id]
  (if-let [event (get-in list-uses [id :event])]
    (when (and (= id (:item-id event))
               (= event (revisions/single-root-event branch (item-history id))))
      event)
    (let [row (source-rows id)
          event (revisions/single-root-event branch (versions id))
          projected-event (revisions/single-root-event branch (projected id))]
      (when (and row event projected-event (nil? (:org-id row))
                 (= id (:binding-id event) (:input-binding-id projected-event))
                 (= (:created-at event) (:created-at projected-event))
                 (migration/same-edn? (compare-row row) (compare-row event)))
        event))))


(defn- retargeted-use
  "A reader may have changed callees before the first callable version.
   Both reference histories must still be present, in their original slots."
  [{:keys [branch versions projected source-rows]} id]
  (let [[prior current & more :as events] (sort-by :created-at (versions id))
        row (source-rows id)]
    (when (and current (empty? more) row (nil? (:org-id row))
               (= 2 (count (projected id)))
               (every? #(and (revisions/historical-event branch [%])
                             (= [id (:fn-id row) (:slot-id row)] (mapv % [:binding-id :fn-id :slot-id]))
                             (uuid? (:ref-fn-id %)) (not-any? % [:value-present :list-append :org-id])) events)
               (neg? (compare (:created-at prior) (:created-at current)))
               (not= (:ref-fn-id prior) (:ref-fn-id current))
               (migration/same-edn? (compare-row row) (compare-row current))
               (migration/same-edn? (mapv #(migration/path-binding {} % true) events)
                                    (vec (sort-by :created-at (projected id)))))
      current)))


(defn- installed-read-stamp
  [{:keys [installed-history] :as context} reads]
  (let [sites (mapcat (juxt :reader :fallback) reads)
        paths (set (mapcat :uses sites))
        events (mapv #(or (installed-use context %) (retargeted-use context %)
                          (get-in context [:list-uses % :reader-event])
                          (when-let [verify (:replaced-reference context)]
                            (when-let [row (get-in context [:source-rows %])]
                              (verify row)))) paths)]
    (when (and (seq events) (every? some? events)
               (every? (:reader-isolated? installed-history) (keep :fn-id sites))
               (apply = (map (comp class :created-at) events)))
      (last (sort-by (juxt :created-at :id) events)))))


(defn- available-readers
  [context writer target version absent]
  (when (and (seq absent) (every? #(= 1 (count %)) (vals absent)))
    (let [reads (mapv (fn [[reader origins]] {:reader reader :fallback (first origins)}) absent)
          restored (restore-writer-slots context writer target reads)
          view (:context restored)]
      (when (and (every? #(contains? #{:writer :positional :absent} (get-in % [:fallback :kind])) reads)
                 (every? #(reader-address view writer target (:reader %)) reads)
                 (or (:installed-history context)
                     (every? (partial read-existed? view (:change-revision version)) reads)))
        (if (:installed-history context)
          (when-let [event (installed-read-stamp context reads)]
            (assoc restored :activation event :observations absent))
          restored)))))


(defn- original-handler-entry
  [graph caller source]
  (some #(when (= source (::bindings/origin (meta %))) %)
        (bindings/collect-env-bindings caller graph)))


(defn- original-handler-abi
  [graph caller source]
  (when-let [entry (original-handler-entry graph caller source)]
    (routes/callable-writer graph caller entry)))


(def ^:private cleanup-route (ids/fn-id "app.routes" :api-secret-delete))
(def ^:private cleanup-handler (ids/fn-id "app.secrets" :delete-secret-handler))


(defn- usage-selection
  [{:keys [rows] :as context} writer owner envelope {:keys [reader fallback] field-keys :keys}]
  (let [physical (reader-address context writer owner reader)
        {:keys [steps address] occupied :writer} (forwarding-path context owner physical)
        [[scope path :as local] projection] (peek steps)
        [prefix source] address
        original (rows projection)]
    ;; Both aliases share a lexical fallback, but the UUID wins on only
    ;; one side. Select at the final forwarding edge before they converge.
    (when (and (not occupied) projection (= path [(:slot-id reader)])
               (= #{:target-fn-id (:slot-id reader)} (set field-keys))
               (= (ids/fn-id "app.secrets" :_delete-secret-usages) (:fn-id fallback))
               (callback-map/branch-reader? original)
               (= source (callback-map/forwarding-source original))
               (= scope (into prefix (:scope-path original))))
      (when-let [value (read-fallback context writer owner fallback)]
        (let [choice (ordered-lookup owner envelope local field-keys
                                     {:expression-kind "projection" :value-present false
                                      :projection-scope-path prefix :projection-path source})]
          {:rows choice :forwarded {(:id (first choice)) projection}
           :link (assoc value :id (migration/derived-id :callback-target-fallback owner prefix source)
                        :fn-id owner :scope-path prefix :target-path source)})))))


(defn- cleanup-projections
  [{:keys [graph] :as context} writer owner envelope reads]
  (let [groups (group-by (comp :name :reader) (filter :keys reads))
        defaults (group-by (comp :fn-id :reader) (:default groups))
        uri (ids/fn-id "web.ring-adapter" :ring-uri)
        direct (concat (:request groups) (defaults uri))
        selections (distinct (map #(usage-selection context writer owner envelope %) (:target-fn-id groups)))]
    (when (and (= #{:request :default :target-fn-id} (set (keys groups)))
               (seq (defaults uri)) (every? some? selections)
               ;; The step always receives both keys, including nil values.
               (routes/branch-state-keys? graph)
               (every? #(and (= :absent (get-in % [:fallback :kind])) (routes/branch-state-default? graph (:reader %))) (mapcat val (dissoc defaults uri))))
      (when-let [ring (forwarded-dictionary-projections context writer owner envelope direct)]
        (let [links (distinct (map :link selections))]
          (-> ring
              (update :rows into (concat links (mapcat :rows selections)))
              (update :forwarded (fnil into {}) (mapcat :forwarded selections))))))))


(defn- candidate
  [{:keys [graph functions rows function-versions branch stable-targets] :as context}
   {writer :id caller :fn-id target :ref-fn-id :as source}]
  (let [raw (rows writer)
        version (if (:installed-history context)
                  (installed-use context writer)
                  (stable-binding context source))
        [target-version & newer] (function-versions target)
        target-row (functions target)]
    (when (and (stable-targets target) version target-version (empty? newer)
               (= branch (:branch-id target-version)) (nil? (:deleted-at target-version))
               (nil? (:constraint target-row)) (nil? (:constraint target-version)) (nil? (:org-id target-row))
               (< 1 (count (published-parameters target-row)))
               (= [writer caller [] [handler] "ref" target]
                  (mapv raw [:id :fn-id :scope-path :target-path :expression-kind :ref-fn-id])))
      (let [entry (original-handler-entry graph caller source)
            abi (when entry (routes/callable-writer graph caller entry))
            cleanup? (and (:cleanup? context) (= [caller target] [cleanup-route cleanup-handler])
                          (= [:request :default :target-fn-id] (:parameters abi))
                          (scopes/cleanup-partitions {:bindings rows :fns functions} caller))
            abi (cond-> abi cleanup? (assoc ::routes/cleanup? true))]
        (when (and (= source (:row abi)) (= (published-parameters target-row) (:parameters abi)))
          (let [scope-support (route-reference-scopes context caller)]
            (when (= 1 (count scope-support))
              (let [absent (observed graph caller entry abi #{})]
                (when-let [{:keys [context relocated borrowed activation observations]} (available-readers context writer target version absent)]
                  (let [local-observed (map-reads graph caller entry abi absent)
                        {:keys [field record additions]} (private-input target writer)
                        generated (when (seq local-observed)
                                    (if cleanup?
                                      (cleanup-projections context writer target field local-observed)
                                      (or (when-let [rows (dictionary-projections context writer target field local-observed)]
                                            {:rows rows})
                                          (forwarded-dictionary-projections context writer target field local-observed))))
                        fixed (when generated (if cleanup? [] (fixed-projections context writer target local-observed)))]
                    (when (some? fixed)
                      (when-let [claimed (installed-route context source (first scope-support) record generated fixed)]
                        (cond-> (assoc claimed :source source :stamp version :additions additions
                                       :relocated relocated :borrowed borrowed)
                          activation (assoc :activation activation :observations observations))))))))))))))


(defn- unresolved-handlers
  [source plan]
  (let [unresolved (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))]
    (filter #(and (= handler (:slot-id %)) (:ref-fn-id %) (unresolved (:id %))) (:binding source))))


(defn- original-branch
  [{:keys [branch branch-merge]}]
  (let [[root & other] branch]
    (when (and root (empty? other) (nil? (:base-branch-id root)) (empty? branch-merge))
      (:id root))))


(defn- route-context
  [source plan branch]
  (assoc (planned-source-context source plan)
         :branch branch
         :original-items (into {} (map (juxt :id identity)) (:binding-list-item source))
         :item-history (group-by :item-id (:binding-list-item-version source))
         :versions (group-by :binding-id (:binding-version source))
         :function-versions (group-by :fn-id (:fn-version source))))


(defn replay
  "Install complete, original dictionary callback routes after physical input migration."
  ([source plan with-schema selector-declaration]
   (replay source plan with-schema selector-declaration (constantly true)))
  ([source plan with-schema selector-declaration owners]
   (replay source plan with-schema selector-declaration owners false))
  ([source plan with-schema selector-declaration owners cleanup?]
   (let [branch (original-branch source)
         possible (filter (comp owners :fn-id) (unresolved-handlers source plan))]
     (if (and selector-declaration branch (seq possible))
       (let [by-target (group-by :ref-fn-id (:binding source))
             single (into #{} (keep (fn [[target rows]] (when (= 1 (count rows)) target))) by-target)
             base (assoc (route-context source plan branch)
                         :cleanup? cleanup?
                         :selector-declaration selector-declaration
                         :stable-targets single)]
         (with-schema
           #(first
              (reduce (fn [[current context :as state] row]
                        (if-let [accepted (candidate @context row)]
                          (let [updated (install current @context accepted)]
                            [updated (delay (refresh-target base source updated))])
                          state))
                      [plan (delay base)]
                      (sort-by :id (filter (comp single :ref-fn-id) possible))))))
       plan))))


(defn- query-view
  [context {:keys [moves] :as proof}]
  ;; Trace the prospective addresses only in memory. All stored reference
  ;; changes belong to the callback that proved the corresponding readers.
  (let [rows (into (apply dissoc (:rows context) (keys moves)) (map (juxt :id identity)) (vals moves))]
    (query-key/adapt (index-rows context rows) proof)))


(defn replay-query
  "Only after branch defaults are present, recover complete route callbacks
   that consume all three physical readers of a stored query template."
  [source plan with-schema selector-declaration]
  (let [branch (original-branch source)
        possible (unresolved-handlers source plan)]
    (if (and branch selector-declaration (seq possible))
      (let [original (route-context source plan branch)]
        (if-let [proof (query-key/prepare original plan stable-binding)]
          (let [prepared (add-rows plan (:additions proof) (:stamp proof))
                single (into #{} (keep (fn [[target rows]] (when (= 1 (count rows)) target)))
                             (group-by :ref-fn-id (:binding source)))
                base (assoc original :selector-declaration selector-declaration :stable-targets single)
                view #(query-view (refresh-target base source %) proof)]
            (with-schema
              #(let [[after] (reduce
                               (fn [[current context :as state] row]
                                 (let [accepted (candidate @context row)]
                                   (if (some (fn [r]
                                               (= (:id r) (migration/derived-id :closed-query (:fn-id r)
                                                                                (:scope-path r) (first (:target-path r)))))
                                             (:rows accepted))
                                     (let [updated (install current @context accepted)]
                                       [updated (delay (view updated))])
                                     state)))
                               [prepared (delay (view prepared))]
                               (sort-by :id (filter (comp single :ref-fn-id) possible)))]
                 (if (identical? prepared after) plan after))))
          plan))
      plan)))


(defn- late-physical-fallback
  [rows {:keys [id target-path] :as row} & [alternate]]
  (if (callback-map/original-capture? row)
    (rows id)
    (let [[preferred secondary fallback]
          (map #(rows (migration/derived-id :callback-envelope-operand id %)) [:preferred :secondary :fallback])]
      (when (and (= "value" (:expression-kind preferred) (:expression-kind secondary))
                 (true? (:value-present preferred)) (true? (:value-present secondary))
                 (or (and (= target-path [(:value preferred)])
                          (or (nil? (:value secondary)) (= alternate (:value secondary))))
                     (and (some? alternate) (= alternate (:value preferred))
                          (= target-path [(:value secondary)]))))
        fallback))))


(defn- open-form-origin?
  [context owner [scope :as source] projected]
  (or (= {:address source} projected)
      (when (and projected (nil? (:writer projected)))
        (let [[[prefix relay] & extra] (local-writers context owner source)]
          (and (empty? extra) (callback-map/form-data-reader? relay)
               (< (count prefix) (count scope))
               (= {:address [prefix (callback-map/forwarding-source relay)]} projected))))))


(defn- late-form-selection
  [{:keys [rows source-rows] :as context} form-ids {:keys [fn-id id scope-path target-path] :as row}]
  (let [address [scope-path target-path]
        [[prefix projection] & extra] (remove #(= id (:id (second %))) (local-writers context fn-id address))]
    (when (and (empty? extra) (form-ids (:id projection))
               (< (count prefix) (count scope-path)))
      (let [fallback (late-physical-fallback rows row)
            original (when (= "projection" (:expression-kind fallback))
                       (existing-origin context fn-id [(:projection-scope-path fallback) (:projection-path fallback)]))
            source [prefix (:projection-path projection)]
            projected (existing-origin context fn-id source)]
        (when (and (contains? source-rows (:writer original))
                   (or (= original projected) (open-form-origin? context fn-id source projected)))
          [id (:id projection)])))))


(defn- install-forwarding-claims
  [plan claims]
  (let [pairs (update-vals (group-by first claims) #(into {} (map second) %))
        revise (fn [id-key rows]
                 (mapv (fn [row]
                         (if-let [forwarding (pairs (id-key row))]
                           (callback-map/with-forwarding-claims row forwarding)
                           row))
                       rows))]
    (cond-> plan
      (seq pairs) (update-in [:changes :fn] (partial revise :id))
      (seq pairs) (update-in [:changes :fn-version] (partial revise :fn-id)))))


(defn replay-branch-command-forwarding
  "Keep each proved request callback reader where a command gains a standalone operand."
  [source plan]
  (let [added (get-in plan [:additions :input-binding])
        relays (into #{} (filter callback-map/branch-command-reader?) added)
        destinations (into #{} (map :target-path) relays)]
    (if-let [branch (when (seq relays) (original-branch source))]
      (let [{:keys [functions members source-rows stored-fields] :as context} (route-context source plan branch)
            targets (filterv (fn [{:keys [fn-id target-path ref-fn-id] :as reader}]
                               (and (destinations target-path)
                                    (seq (callback-map/entries (functions fn-id)))
                                    (or (= selector ref-fn-id) (callback-map/original-capture? reader))))
                             added)
            owners (set (map :fn-id targets))
            expanded (callback-storage/expand {:fns (select-keys functions owners)
                                               :fields stored-fields
                                               :members members
                                               :bindings (:rows context)})
            rows (:bindings expanded)
            claims (keep (fn [{:keys [id fn-id scope-path target-path] :as reader}]
                           (let [[[prefix relay] & extra] (remove (comp #{id} :id second)
                                                                  (local-writers context fn-id [scope-path target-path]))
                                 [[writer _ _ locals :as receipt] & others] (callback-map/entries (functions fn-id))
                                 fallback (if (callback-map/original-capture? reader)
                                            reader
                                            (when (callback-storage/encode-selector expanded fn-id receipt reader)
                                              (rows (callback-storage/operand-id id :fallback))))]
                             (when (and (empty? extra) (empty? others) (contains? locals id)
                                        (contains? relays relay) (< (count prefix) (count scope-path))
                                        (stable-binding context (source-rows writer))
                                        (callback-map/branch-command-fallback? stored-fields reader relay fallback))
                               [fn-id [id (:id relay)]])))
                         targets)]
        (install-forwarding-claims plan claims))
      plan)))


(defn replay-form-forwarding
  "Record proven overlays where the form migration subsequently adds a relay."
  [source before plan]
  (let [prior (into #{} (map :id) (get-in before [:additions :input-binding]))
        forms (filter #(and (not (prior (:id %))) (callback-map/form-data-reader? %))
                      (get-in plan [:additions :input-binding]))]
    (if (seq forms)
      (let [context (planned-source-context source plan)
            form-ids (into #{} (map :id) forms)
            targets (into #{} (map :target-path) forms)
            claims (->> (get-in plan [:additions :input-binding])
                        (filter #(and (targets (:target-path %))
                                      (or (= selector (:ref-fn-id %)) (callback-map/original-capture? %))))
                        (keep #(when-let [claim (late-form-selection context form-ids %)]
                                 [(:fn-id %) claim])))]
        (install-forwarding-claims plan claims))
      plan)))


(defn- renderer-fallback
  [{:keys [rows original-callbacks input-versions] :as context} owner prefix projection fallback]
  (when (and fallback (= (ids/fn-id "app.branches" :as-json-branch) (:fn-id projection)))
    (let [[edge & others] (original-callbacks owner)
          installed (rows (:id edge))
          [version & later] (input-versions (:id fallback))
          route (:fn-id edge)
          scope (conj (:scope-path installed) (:id edge))
          origin (fn [[path field]] (existing-origin context route [(into scope path) field]))
          source ((juxt :projection-scope-path :projection-path) fallback)
          target [prefix (:projection-path projection)]
          replacement (assoc fallback :projection-scope-path prefix :projection-path (second target))]
      (when (and edge (empty? others) (= handler (:slot-id edge)) (stable-binding context edge)
                 (= [route owner "ref" [handler]]
                    (mapv installed [:fn-id :ref-fn-id :expression-kind :target-path]))
                 (seq (:scope-path installed))
                 version (empty? later) (nil? (:deleted-at version))
                 (= fallback (select-keys (assoc version :id (:id fallback)) (keys fallback)))
                 (callback-map/branch-fallback-matches? rows prefix projection replacement))
        (let [before (origin source)]
          (when (and (uuid? (:writer before)) (= before (origin target)))
            [(:id fallback) target]))))))


(def ^:private branch-shape-writers
  (into #{} (map (partial ids/fn-id "app.branches"))
        [:_diff-source-branch :_source-branch :_target-branch]))


(defn- positional-renderer-fallback
  [{:keys [rows stored-fields source-rows input-versions function-versions] :as context}
   owner prefix projection {:keys [id ref-fn-id] :as reader}]
  (when (and (= owner (ids/fn-id "app.mcp" :_mcp-dispatch)) (= selector ref-fn-id)
             (= (ids/fn-id "app.branches" :as-json-branch) (:fn-id projection))
             (= :branch-row (:value (rows (callback-storage/operand-id id :secondary)))))
    (when-let [fallback (late-physical-fallback rows reader :branch-row)]
      (let [source (:projection-path fallback)
            target (:projection-path projection)
            [[alias-prefix input-alias] & duplicate] (local-writers context owner [prefix target])
            original (source-rows (:id input-alias))
            [version & later] (input-versions (:id fallback))
            [owner-version & earlier] (function-versions owner)
            [alias-version & alias-history] (function-versions (:fn-id input-alias))
            replacement (assoc fallback :projection-path target)]
        (when (and (= prefix alias-prefix (:projection-scope-path fallback)) (empty? duplicate)
                   (= (ids/fn-id "app.branches" :_list-branches-as-json-item) (:fn-id input-alias) (:fn-id original))
                   (= [target [] []] (mapv input-alias [:target-path :scope-path :projection-scope-path]))
                   (= target [(:slot-id original)] [(get-in stored-fields [(peek source) :source-slot-id])])
                   (= source (callback-map/forwarding-source input-alias))
                   (stable-binding context original)
                   version (empty? later) (nil? (:deleted-at version))
                   owner-version (empty? earlier) (nil? (:deleted-at owner-version))
                   alias-version (empty? alias-history) (nil? (:deleted-at alias-version))
                   (= (:branch context) (:branch-id version) (:branch-id owner-version) (:branch-id alias-version))
                   (= fallback (select-keys (assoc version :id (:id fallback)) (keys fallback)))
                   (= {:address [prefix source]} (existing-origin context owner [prefix source])
                      (existing-origin context owner [prefix target]))
                   (callback-map/branch-fallback-matches? rows prefix projection replacement))
          [(:id fallback) [prefix target]])))))


(defn- renderer-input-relay
  [{:keys [rows stored-fields source-rows input-versions function-versions] :as context} owner prefix projection fallback]
  (when (and fallback (= (ids/fn-id "app.branches" :as-json-branch) (:fn-id projection)))
    (let [source ((juxt :projection-scope-path :projection-path) fallback)
          read-path (:projection-path projection)
          [[alias-prefix input-alias] & duplicate] (local-writers context owner [prefix read-path])
          dest (:projection-path input-alias)
          old (when (vector? (first source)) (existing-origin context owner source))
          writer (rows (:writer old))
          [version & later] (input-versions (:id fallback))
          [owner-version & earlier] (function-versions owner)
          stamp (stable-binding context (source-rows (:id writer)))
          alias-stamp (stable-binding context (source-rows (:id input-alias)))
          revision (juxt :branch-id :change-id :change-revision)
          replacement (assoc fallback :projection-scope-path prefix :projection-path read-path)]
      (when (and (= prefix alias-prefix) (empty? duplicate)
                 (= [read-path [] []] (mapv input-alias [:target-path :scope-path :projection-scope-path]))
                 (= dest (callback-map/forwarding-source input-alias))
                 (= read-path [(get-in stored-fields [(peek dest) :source-slot-id])])
                 (= {:address [prefix dest]} (existing-origin context owner [prefix read-path]))
                 (vector? (first source)) (< (count (first source)) (count prefix))
                 (= (first source) (subvec prefix 0 (count (first source))))
                 (= source (:address old)) (= "ref" (:expression-kind writer))
                 (branch-shape-writers (:ref-fn-id writer))
                 (string? (get-in stored-fields [(peek dest) :name]))
                 (= (get-in stored-fields [(peek dest) :name]) (get-in stored-fields [(peek (second source)) :name]))
                 stamp alias-stamp version (empty? later) (nil? (:deleted-at version))
                 owner-version (empty? earlier) (nil? (:deleted-at owner-version))
                 (= (revision stamp) (revision alias-stamp) (revision version) (revision owner-version))
                 (= fallback (select-keys (assoc version :id (:id fallback)) (keys fallback)))
                 (callback-map/branch-fallback-matches? rows prefix projection replacement))
        (let [id (migration/derived-id :archived-branch-renderer-input owner prefix dest (:id writer))]
          {:row {:fn-id owner :id id :scope-path prefix :target-path dest :expression-kind "projection"
                 :value-present false :projection-scope-path (first source) :projection-path (second source)}
           :stamp stamp
           :move [(:id fallback) [prefix read-path]]})))))


(defn- install-renderer-inputs
  [plan context relays]
  (let [origins (get-in plan [:mapping :binding-origins])
        by-port (group-by (juxt (comp :fn-id :row) (comp :scope-path :row) (comp :target-path :row)) relays)
        accepted (keep (fn [[[owner scope field] claims]]
                         (let [[local-candidate & other] (distinct (map #(dissoc % :move :claim) claims))
                               address [[owner scope] field]]
                           (when (and (empty? other) (not (contains? origins address))
                                      (not (contains? (:rows context) (get-in local-candidate [:row :id]))))
                             [address local-candidate claims])))
                       by-port)]
    (reduce (fn [[updated installed] [address {:keys [row stamp]} claims]]
              [(-> updated
                   (update-in [:additions :input-binding] conj row)
                   (update-in [:additions :input-binding-version] conj (copy-version :input-binding :input-binding-id row stamp))
                   (assoc-in [:mapping :binding-origins address] (:id row)))
               (into installed claims)])
            [plan []] (sort-by first accepted))))


(defn replay-branch-forwarding
  "Certify callback readers whose fallback is the branch relay's source."
  [source plan]
  (let [relays (filter callback-map/branch-reader? (get-in plan [:additions :input-binding]))]
    (if (seq relays)
      (let [{:keys [rows] :as context} (assoc (route-context source plan (original-branch source))
                                              :original-callbacks (group-by :ref-fn-id (concat (:binding source) (:binding-list-item source)))
                                              :input-versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version])))
            targets (into #{} (map :target-path) relays)
            ids (into #{} (map :id) relays)
            claims
            (keep (fn [{:keys [id fn-id scope-path target-path ref-fn-id] :as row}]
                    (when (and (or (= selector ref-fn-id) (callback-map/original-capture? row))
                               (targets target-path))
                      (let [[[prefix projection] & extra] (remove #(= id (:id (second %)))
                                                                  (local-writers context fn-id [scope-path target-path]))
                            name (get-in context [:stored-fields (first target-path) :name])
                            fallback (late-physical-fallback rows row (when (string? name) (keyword name)))]
                        (when (and (empty? extra) (ids (:id projection))
                                   (< (count prefix) (count scope-path)))
                          (if (callback-map/branch-fallback-matches? rows prefix projection fallback)
                            {:claim [fn-id [id (:id projection)]]}
                            (if-let [move (or (renderer-fallback context fn-id prefix projection fallback)
                                              (positional-renderer-fallback context fn-id prefix projection row))]
                              {:claim [fn-id [id (:id projection)]] :move move}
                              (when-let [relay (renderer-input-relay context fn-id prefix projection fallback)]
                                (assoc relay :claim [fn-id [id (:id projection)]]))))))))
                  (get-in plan [:additions :input-binding]))
            [plan installed] (install-renderer-inputs plan context (filter :row claims))
            claims (into installed (remove :row) claims)
            moves (into {} (keep :move) claims)
            retarget (fn [id-key rows]
                       (mapv (fn [row]
                               (if-let [[scope path] (moves (id-key row))]
                                 (assoc row :projection-scope-path scope :projection-path path)
                                 row)) rows))
            updated (cond-> plan
                      (seq moves) (update-in [:additions :input-binding] (partial retarget :id))
                      (seq moves) (update-in [:additions :input-binding-version] (partial retarget :input-binding-id)))]
        (install-forwarding-claims updated (map :claim claims)))
      plan)))


(defn replay-execution-forwarding
  "Keep the callback lookup over the same archived execution-input relay."
  [source plan]
  (let [rows (get-in plan [:additions :input-binding])
        targets (into #{} (comp (filter callback-map/execution-input-reader?) (map :target-path)) rows)]
    (if-let [branch (when (seq targets) (original-branch source))]
      (let [{:keys [rows] :as context} (route-context source plan branch)
            claims (keep (fn [{:keys [id fn-id scope-path target-path ref-fn-id] :as row}]
                           (when (and (targets target-path)
                                      (or (= selector ref-fn-id) (callback-map/original-capture? row)))
                             (let [[[prefix projection] & extra] (remove #(= id (:id (second %)))
                                                                         (local-writers context fn-id [scope-path target-path]))
                                   fallback (late-physical-fallback rows row)]
                               (when (and (empty? extra) (callback-map/execution-input-reader? projection)
                                          (< (count prefix) (count scope-path))
                                          (callback-map/exact-projection-fallback? prefix (:projection-path projection) fallback))
                                 [fn-id [id (:id projection)]]))))
                         (get-in plan [:additions :input-binding]))]
        (install-forwarding-claims plan claims))
      plan)))


(defn- delete-request-reads
  [{:keys [functions stored-fields rows members] :as context} target receipt]
  (let [[edge _ carrier locals] receipt
        extractor (ids/fn-id "web.crud" :_delete-parsed-extracted)
        field (ids/slot-id (ids/fn-id "web.crud" :extract-entity-params) :request)
        input-alias (stored-fields field)
        original (:source-slot-id input-alias)
        original-field (stored-fields original)
        arg (get-in members [carrier 0 :slot-id])
        refs (into #{} (comp (filter #(= extractor (:ref-fn-id %))) (map :id)) (vals rows))
        view (callback-storage/expand {:fns (select-keys functions [target])
                                       :bindings rows :members members :fields stored-fields})
        donors (filter #(and (= [target selector [original]] ((juxt :fn-id :ref-fn-id :target-path) %))
                             (locals (:id %))) (vals rows))
        prefix (fn [{:keys [scope-path]}]
                 (when-let [offset (first (keep-indexed (fn [i id] (when (refs id) i)) scope-path))]
                   (subvec scope-path 0 (inc offset))))
        groups (dissoc (group-by prefix donors) nil)
        preferred [:request original]
        encoded [["keyword" "request"] ["uuid" (str original)] nil]]
    (when (and edge (uuid? arg) (uuid? original) (seq groups)
               (= "request" (:name input-alias) (:name original-field))
               (true? (:required input-alias)) (false? (:required original-field))
               (= (:type-fn-id input-alias) (:type-fn-id original-field))
               (= refs (into #{} (map peek) (keys groups)))
               (every? (fn [[scope readers]]
                         (and (empty? (local-writers context target [scope [field]]))
                              (every? (fn [reader]
                                        (when-let [choice (callback-storage/encode-selector view target receipt reader)]
                                          (= encoded (subvec choice 1))))
                                      readers))) groups))
      (into [] (mapcat #(ordered-lookup target arg [% [field]] preferred {:expression-kind "value" :value-present true :value nil}))
            (sort (keys groups))))))


(defn replay-delete-request
  "Carry the verified request lookup through the delete parser's typed alias."
  [source plan]
  (if-let [branch (original-branch source)]
    (let [context (route-context source plan branch)
          target (ids/fn-id "web.crud" :delete-entity-handler)
          declaration (get-in context [:functions target])
          [[binding owner carrier locals forwarded :as receipt] & others] (callback-map/entries declaration)
          edge (get-in context [:source-rows binding])
          stamp (when (= [owner handler target] ((juxt :fn-id :slot-id :ref-fn-id) edge))
                  (stable-binding context edge))
          rows (when (and stamp (empty? others)
                          (= 1 (count (filter #(= target (:id %)) (get-in plan [:changes :fn])))
                             (count (filter #(= target (:fn-id %)) (get-in plan [:changes :fn-version])))))
                 (delete-request-reads context target receipt))]
      (if (seq rows)
        (let [receipt (callback-map/declaration binding owner carrier (into locals (map :id) rows) forwarded)
              stored (assoc declaration :constraint receipt)
              packed? (callback-map/packed? declaration)
              selectors (filterv #(= selector (:ref-fn-id %)) rows)
              view {:members (:members context) :fields (:stored-fields context)
                    :bindings (into (:rows context) (map (juxt :id identity)) rows)}
              encoded (when packed?
                        (mapv #(callback-storage/encode-selector view target (first (callback-map/entries stored)) %) selectors))
              constraint (:constraint (if packed?
                                        (callback-map/pack stored (into (get-in declaration [:constraint 2]) encoded))
                                        stored))
              physical (if packed? selectors rows)
              attach (fn [id-key row] (cond-> row (= target (id-key row)) (assoc :constraint constraint)))]
          (if (and (not-any? (comp (:rows context) :id) rows)
                   (or (not packed?) (every? some? encoded)))
            (-> plan
                (update-in [:changes :fn] #(mapv (partial attach :id) %))
                (update-in [:changes :fn-version] #(mapv (partial attach :fn-id) %))
                (update-in [:mapping :binding-origins] into
                           (map (fn [{:keys [fn-id scope-path target-path id]}]
                                  [[[fn-id scope-path] target-path] id]) physical))
                (add-rows {:input-binding physical} stamp))
            plan))
        plan))
    plan))


(defn- relocated-lexical-writers
  [original before after]
  (into {}
        (keep (fn [{:keys [id scope-path target-path] :as row}]
                (let [old (before id)]
                  (when (and (original id) old (= [] scope-path)
                             (= [(:slot-id (original id))] (:target-path old))
                             (= [(migration/derived-id :lexical-field id)] target-path)
                             (#{"ref" "value"} (:expression-kind row))
                             (= old (assoc row :target-path (:target-path old))))
                    [id target-path]))))
        after))


(defn- relocated-fallback
  [context owner moved versions fallback]
  (when (= "projection" (:expression-kind fallback))
    (let [address [(:projection-scope-path fallback) (:projection-path fallback)]
          [[prefix writer] & extra] (local-writers context owner address)
          field (moved (:id writer))
          [stamp & other] (versions (:id writer))
          history (versions (:id fallback))]
      (when (and field (empty? extra) (= prefix (first address))
                 (pos-int? (:change-revision stamp)) (empty? other) (seq history)
                 (every? (fn [past]
                           (and (= (:branch-id stamp) (:branch-id past))
                                (pos-int? (:change-revision past))
                                (<= (:change-revision stamp) (:change-revision past))
                                (= address [(:projection-scope-path past) (:projection-path past)])))
                         history))
        [(:id fallback) field]))))


(defn- late-lexical-selection
  [{:keys [rows] :as context} lexical-ids {:keys [fn-id id scope-path target-path] :as row}]
  (let [address [scope-path target-path]
        [[prefix projection] & extra] (remove #(= id (:id (second %))) (local-writers context fn-id address))]
    (when (and (empty? extra) (lexical-ids (:id projection)) (< (count prefix) (count scope-path)))
      (let [fallback (late-physical-fallback rows row)
            original (when (= "projection" (:expression-kind fallback))
                       (existing-origin context fn-id [(:projection-scope-path fallback) (:projection-path fallback)]))
            projected (existing-origin context fn-id [prefix (:projection-path projection)])]
        (when (and original (= original projected))
          [fn-id [id (:id projection)]])))))


(defn replay-lexical-forwarding
  "Keep the callback lookup and its exact original fallback after writer relocation."
  [source before plan]
  (let [prior (get-in before [:additions :input-binding])
        current (get-in plan [:additions :input-binding])
        original (into {} (map (juxt :id identity)) (:binding source))
        prior-by-id (into {} (map (juxt :id identity)) prior)
        moved (relocated-lexical-writers original prior-by-id current)]
    (if (seq moved)
      (let [context (planned-source-context source plan)
            old (planned-source-context source before)
            versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
            proof {:bindings (:rows context) :fields (:stored-fields context)}
            lexical (filter #(and (not (prior-by-id (:id %))) (callback-map/lexical-reader? proof %)) current)
            lexical-ids (into #{} (map :id) lexical)
            targets (into #{} (map :target-path) lexical)
            callbacks (filter #(or (= selector (:ref-fn-id %)) (callback-map/original-capture? %)) prior)
            moves (into {} (keep (fn [{:keys [fn-id] :as row}]
                                   (some->> (late-physical-fallback (:rows old) row)
                                            (relocated-fallback old fn-id moved versions)))) callbacks)
            retarget (fn [id-key row]
                       (if-let [field (moves (id-key row))]
                         (assoc row :projection-path field)
                         row))
            context (index-rows context (update-vals (:rows context) (partial retarget :id)))
            claims (keep #(late-lexical-selection context lexical-ids %) (filter (comp targets :target-path) callbacks))]
        (-> plan
            (update-in [:additions :input-binding] #(mapv (partial retarget :id) %))
            (update-in [:additions :input-binding-version] #(mapv (partial retarget :input-binding-id) %))
            (install-forwarding-claims claims)))
      plan)))


(defn- duplicate-reference-overlays
  [rows stored-ids duplicate retained]
  (let [overlays (filter #(some #{duplicate} (:scope-path %)) rows)
        removed (into #{} (map :id) overlays)
        affected (conj removed duplicate)
        address (juxt :fn-id :scope-path :target-path)
        by-port (group-by address rows)]
    (when (and (not-any? stored-ids removed)
               (not-any? #(and (not (removed (:id %))) (some affected (:projection-scope-path %))) rows))
      (when (reduce (fn [rewrites row]
                      (let [rename-path (fn [path] (mapv #(rewrites % %) path))
                            copy (cond-> (update row :scope-path rename-path)
                                   (:projection-scope-path row) (update :projection-scope-path rename-path))
                            [match & extra] (by-port (address copy))]
                        (if (and match (empty? extra) (not (removed (:id match)))
                                 (migration/same-edn? (dissoc copy :id) (dissoc match :id)))
                          (assoc rewrites (:id row) (:id match))
                          (reduced nil))))
                    {duplicate retained} (sort-by (comp count :scope-path) overlays))
        removed))))


(defn- plain-archived-projection?
  [row]
  (and (= "projection" (:expression-kind row)) (false? (:value-present row))
       (not-any? some? (map row [:value :ref-fn-id :resolver-fn-id :type-override-fn-id
                                 :required :description :terminal :public-name]))))


(defn- identical-inherited-projection
  [context known? stamp {:keys [fn-id target-path scope-path projection-scope-path projection-path] :as row}]
  (let [[[prefix inherited] & others] (remove (comp #{(:id row)} :id second)
                                              (local-writers context fn-id [scope-path target-path]))
        version (stamp (:id row))]
    (and (empty? others) (seq prefix) (= projection-scope-path prefix)
         (not (known? (:id inherited))) (not (callback-map/original-capture? inherited))
         (plain-archived-projection? inherited) (= (:org-id row) (:org-id inherited))
         (= [] (:projection-scope-path inherited)) (= projection-path (:projection-path inherited))
         (= scope-path (into prefix (:scope-path inherited)))
         version (= version (stamp (:id inherited))))))


(defn- discard-duplicates
  [source plan eligible?]
  (let [candidates (filter callback-map/original-capture? (get-in plan [:additions :input-binding]))]
    (if-let [branch (when (seq candidates) (original-branch source))]
      (let [{:keys [rows functions source-rows] :as context} (route-context source plan branch)
            originals (into #{} (map :id) (concat (:binding source) (:binding-list-item source) (:input-binding source)))
            versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
            stamp (fn [id]
                    (let [[version & later] (versions id)]
                      (when (and version (empty? later) (= branch (:branch-id version))
                                 (uuid? (:change-id version)) (pos-int? (:change-revision version)) (nil? (:deleted-at version)))
                        (select-keys version [:branch-id :change-id :change-revision]))))
            referenced (into #{} (mapcat #(concat (:scope-path %) (:projection-scope-path %))) (vals rows))
            forwarded (into #{} (mapcat (fn [f] (mapcat (comp vals last) (callback-map/entries f)))) (vals functions))
            removed (into #{}
                          (keep (fn [{:keys [id fn-id] :as row}]
                                  (let [[[edge _ _ local] & others] (callback-map/entries (functions fn-id))]
                                    (when (and (empty? others) (contains? local id) (not (originals id))
                                               (not (referenced id)) (not (forwarded id)) (plain-archived-projection? row)
                                               (stable-binding context (source-rows edge))
                                               (identical-inherited-projection context #(or (originals %) (not (eligible? %))) stamp row))
                                      id)))) candidates)
            discard #(mapv (fn [row] (callback-map/without-local-bindings row removed)) %)]
        (if (seq removed)
          (-> plan
              (update-in [:additions :input-binding] #(filterv (complement (comp removed :id)) %))
              (update-in [:additions :input-binding-version] #(filterv (complement (comp removed :input-binding-id)) %))
              (update-in [:changes :fn] discard)
              (update-in [:changes :fn-version] discard)
              (update-in [:mapping :binding-origins] #(into {} (remove (comp removed val)) %)))
          plan))
      plan)))


(defn remove-redundant-callback-projections
  "Keep the inherited projection when a generated callback read has the same
   physical destination and source after rebasing from its declaration.
   For a late pass, consider only newly installed projections."
  ([source plan]
   (discard-duplicates source plan (constantly true)))
  ([source before plan]
   (if (identical? before plan)
     plan
     (let [prior (into #{} (map :id) (get-in before [:additions :input-binding]))]
       (discard-duplicates source plan (complement prior))))))


(defn replay-shared-execute-validation
  "Reuse the archived execute validation result in its rejection arm."
  [source plan]
  (if-let [branch (original-branch source)]
    (let [id (partial ids/fn-id "app.execution")
          execute (id :execute)
          conditional (ids/fn-id "core.logic" :if)
          then-field (ids/slot-id conditional :then)
          validation-field (ids/slot-id (id :_execute-rejected?) :validation)
          test-field (ids/slot-id conditional :test)
          target (id :_execute-validation-http)
          original-rows (into {} (map (juxt :id identity)) (:binding source))
          revisions {:branch branch :versions (group-by :binding-id (:binding-version source))}
          original-fn (some #(when (= execute (:id %)) %) (:fn source))
          pin (fn [field ref]
                (let [binding (ids/binding-id execute field)
                      row (original-rows binding)]
                  (when (and row (= [execute field ref false] (mapv row [:fn-id :slot-id :ref-fn-id :value-present]))
                             (not-any? some? (map row [:type-override-fn-id :resolver-fn-id :required :terminal :list-append :list-closed]))
                             (stable-binding revisions row))
                    binding)))
          then (pin then-field target)
          validation (pin validation-field target)
          validation-test (pin test-field (id :_execute-rejected?))]
      (if (and (= [conditional] (:parent-ids original-fn)) (nil? (:org-id original-fn)) then validation validation-test)
        (let [rows (get-in plan [:additions :input-binding])
              by-id (into {} (map (juxt :id identity)) rows)
              stored (into (set (keys original-rows)) (map :id) (:input-binding source))
              original? (fn [binding field ref]
                          (when-let [row (by-id binding)]
                            (= [execute [] [field] "ref" ref]
                               (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))))]
          (if-let [removed (when (and (original? then then-field target) (original? validation validation-field target)
                                      (original? validation-test test-field (id :_execute-rejected?)))
                             (duplicate-reference-overlays rows stored then validation))]
            (let [redirect (fn [binding row]
                             (if (= then (binding row))
                               (assoc row :expression-kind "projection" :ref-fn-id nil
                                      :projection-scope-path [] :projection-path [validation-field])
                               row))
                  revise (fn [binding rows]
                           (into [] (comp (remove (comp removed binding))
                                          (map (partial redirect binding))) rows))
                  discard #(mapv (fn [row] (callback-map/without-local-bindings row removed)) %)]
              (-> plan
                  (update-in [:additions :input-binding] (partial revise :id))
                  (update-in [:additions :input-binding-version] (partial revise :input-binding-id))
                  (update-in [:changes :fn] discard)
                  (update-in [:changes :fn-version] discard)
                  (update-in [:mapping :binding-origins] #(into {} (remove (comp removed val)) %))))
            plan))
        plan))
    plan))


(defn- original-nullary?
  [{:keys [graph cuts latest]} {:keys [fn-id ref-fn-id slot-id id]} revision abi]
  (when (and graph latest (pos-int? revision) (<= revision latest) (= [] (:parameters abi)))
    (every? (fn [cut]
              (let [view (graph cut)
                    row (get-in view [:binding-by-fn-slot [fn-id slot-id]])
                    archived (when (= [id ref-fn-id] ((juxt :id :ref-fn-id) row))
                               (original-handler-abi view fn-id row))]
                (and (nil? (get-in view [:fn-map ref-fn-id :lambda-params]))
                     (= [] (:parameters archived))
                     (= (select-keys abi [:type :type-id :positional :captured])
                        (select-keys archived [:type :type-id :positional :captured])))))
            (conj (vec (subseq cuts >= revision < latest)) latest))))


(defn- historical-edge
  [{:keys [branch versions]} {:keys [id org-id] :as row}]
  (let [event (revisions/historical-event branch (versions id))]
    (when (and event (nil? org-id) (= id (:binding-id event))
               (migration/same-edn? (compare-row row) (compare-row event)))
      event)))


(defn- historical-append
  [{:keys [branch versions source-rows rows list-versions] :as context} event]
  (let [id (:binding-id event)
        row (source-rows id)]
    (or (historical-edge context row)
        (when (and (:list-append row) (nil? (:org-id row)))
          (revisions/sealed-append-birth branch (versions id) (get list-versions id)
                                         (get-in rows [id :ref-fn-id]) event)))))


(defn- route-declaration
  "Only prove the route address. A change to the caller's effect policy
   does not change its reader path. Keep every policy on its original
   version and require unchanged declarations on the reader and handler."
  [branch versions id caller]
  (let [events (versions id)]
    (revisions/historical-function branch (if (= id caller) (map #(dissoc % :expects-effects) events) events))))


(defn- historical-route?
  [{:keys [branch function-versions list-uses source-rows] :as context} stamp target reader origin]
  (let [cut (:created-at stamp)
        visible? (fn [event]
                   (and event (= (class cut) (class (:created-at event)))
                        (not (pos? (compare (:created-at event) cut)))))
        fixed? #(visible? (historical-edge context (source-rows %)))]
    (and (seq (:uses reader))
         (every? #(visible? (route-declaration branch function-versions % (:fn-id origin)))
                 [target (:fn-id reader) (:fn-id origin)])
         (every? (fn [id]
                   (if-let [event (get-in list-uses [id :event])]
                     (and (or (= id (:pending-item reader)) (visible? event))
                          (visible? (historical-append context event)))
                     (fixed? id)))
                 (concat (:uses reader) (:uses origin))))))


(defn- delayed-handler
  "Keep a callable at its original declaration when only the list operand
   selecting that callable arrived later in the same historical import."
  [{:keys [branch list-uses source-rows versions members stored-fields] :as context}
   stamp target reader origin scope]
  (let [[item] (:uses reader)
        event (get-in list-uses [item :event])
        writer (source-rows (:binding-id stamp))
        input (:id (migration/input-type-record {:id (:fn-id writer)}))
        type-id (get-in stored-fields [handler :type-fn-id])
        position (inc (reduce max -1 (keep :position (members input))))
        author (juxt :author-id :author-label)]
    (when (and event (uuid? type-id) (= item (:item-id event))
               (revisions/historical-event branch [event])
               (= (author stamp) (author event))
               (= (class (:created-at stamp)) (class (:created-at event)))
               (pos? (compare (:created-at event) (:created-at stamp)))
               (historical-route? context stamp target
                                  (assoc reader :pending-item item) origin))
      (scoped/shared-writer {} (constantly nil) writer
                            {:paths [[scope [handler]]] :projection-births {scope event}}
                            type-id position (versions (:id writer))))))


(defn- closed-handler?
  "A historical target with no authored parameters must have been closed
   before its writer was installed. Both source views must infer the same ABI."
  [fixed target stamp abi]
  (and fixed (= [] (:parameters abi)) (= {} (:positional abi) (:captured abi))
       (@fixed target (:created-at stamp))))


(defn- positional-route-scope
  [{:keys [graph functions rows function-versions branch by-port list-uses reader-history historical?] :as context}
   {writer :id caller :fn-id target :ref-fn-id :as source}]
  (let [parameters (published-parameters (functions target))
        [version & later] (function-versions target)
        stamp ((if historical? historical-edge stable-binding) context source)
        row (rows writer)]
    (when (and (<= (count parameters) 1) version
               (or (empty? later) (and historical? (revisions/historical-function branch (function-versions target))))
               (= branch (:branch-id version)) (nil? (:deleted-at version))
               (= parameters (published-parameters version)) stamp
               (or (some? parameters)
                   (and (or reader-history (:fixed-handlers context))
                        (nil? (:lambda-params (functions target))) (nil? (:lambda-params version))))
               row (= [writer caller [] [handler] "ref" target]
                      (mapv row [:id :fn-id :scope-path :target-path :expression-kind :ref-fn-id])))
      (let [abi (original-handler-abi graph caller source)
            [scope & more] (route-reference-scopes context caller)]
        (when (and scope (empty? more) (= source (:row abi))
                   (cond
                     parameters (= parameters (:parameters abi))
                     historical? (closed-handler? (:fixed-handlers context) target stamp abi)
                     :else (original-nullary? reader-history source (:change-revision stamp) abi))
                   (not-any? :expression-kind (by-port [caller scope [handler]])))
          (let [trace (routes/reference-reader-index graph caller source {})
                [{:keys [reader origin]} & others] (filter #(= writer (get-in % [:origin :binding-id])) (:reads trace))]
            (when (and (:complete? trace) reader (empty? others)
                       (= [handler-owner handler [] nil] ((juxt :fn-id :slot-id :callbacks :item-id) reader))
                       (= [scope [handler]] (scoped/replay-address list-uses [(:uses reader) [handler]])))
              (let [direct? (if historical?
                              (historical-route? context stamp target reader origin)
                              (read-existed? context (:change-revision stamp) {:reader reader :fallback origin}))
                    shared (when (and historical? (not direct?))
                             (delayed-handler context stamp target reader origin scope))]
                (when (or direct? shared)
                  {:scope scope :target target :shared shared
                   :abi (select-keys abi [:type :type-id :parameters :positional :captured])
                   :inferred-nullary? (and (nil? parameters) (nil? (:org-id version))
                                           (nil? (:org-id (functions target))))})))))))))


(defn- with-callable-bodies
  [graph changes]
  (reduce (fn [g {:keys [id constraint]}]
            (if (and (vector? constraint) (= :fn (first constraint)) (get-in g [:fn-map id]))
              (assoc-in g [:fn-map id :constraint] constraint)
              g))
          graph changes))


(defn- route-callers
  "Include every referencing owner, including superseded list operands
   and specializations. A missing owner must block the absence proof."
  [source]
  (let [owners (reduce (fn [m {:keys [binding-id id fn-id]}]
                         (update m (or binding-id id) (fnil conj #{}) fn-id))
                       {} (concat (:binding source) (:binding-version source)))
        edges (concat
                (for [{:keys [id parent-ids]} (:fn source) parent parent-ids] [parent id])
                (for [{:keys [fn-id ref-fn-id resolver-fn-id]} (concat (:binding source) (:binding-version source))
                      target [ref-fn-id resolver-fn-id] :when target]
                  [target fn-id])
                (for [{:keys [binding-id ref-fn-id]} (concat (:binding-list-item source) (:binding-list-item-version source))
                      :when ref-fn-id
                      owner (get owners binding-id [nil])]
                  [ref-fn-id owner]))]
    (reduce (fn [m [target owner]] (update m target (fnil conj #{}) owner)) {} edges)))


(defn- caller-fields
  [graph id]
  (when (get-in graph [:fn-map id])
    (let [surface (surface/surface-names id graph)
          env (bindings/collect-env-bindings id graph)]
      (when (set? (:accepted surface))
        (into (:accepted surface) (keep :env-name) env)))))


(defn- index-callers
  [source original live]
  (let [slots (:slot-map original)
        ports (group-by :fn-id (concat (:binding source) (:binding-version source)
                                       (:fn-slot source) (:fn-slot-version source)))
        declarations (group-by :fn-id (:fn-version source))
        fields (fn [id]
                 (let [chain (lookups/inheritance-chain* id original)
                       labels (map #(some-> (slots (:slot-id %)) :name keyword) (mapcat ports chain))
                       params (filter :lambda-params (mapcat declarations chain))]
                   (when (and (seq chain) (every? (:fn-map original) chain)
                              (every? keyword? labels) (every? published-parameters params))
                     (when-let [early (caller-fields original id)]
                       (when-let [late (caller-fields live id)]
                         (into (set/union early late) (concat labels (mapcat published-parameters params))))))))]
    {:callers (route-callers source) :fields (memoize fields)}))


(defn- uncaptured?
  [callers fields owner names]
  (loop [todo [owner] seen #{}]
    (if (empty? todo)
      true
      (let [id (peek todo)]
        (if (seen id)
          (recur (pop todo) seen)
          (when-let [visible (and (uuid? id) (fields id))]
            (when (not-any? visible names)
              (recur (into (pop todo) (callers id)) (conj seen id)))))))))


(defn- same-route?
  "A newly exposed free name cannot affect the wrapper if no original
   caller can supply it. The positional ABI and existing captures are fixed."
  [{:keys [caller-index]} owner original latest]
  (or (= original latest)
      (let [before (get-in original [:abi :captured])
            after (get-in latest [:abi :captured])]
        (when (and caller-index (map? before) (map? after)
                   (not (:inferred-nullary? original))
                   (= 1 (count (get-in original [:abi :parameters])))
                   (= original (assoc-in latest [:abi :captured] before))
                   (= before (select-keys after (keys before))))
          (let [{:keys [callers fields]} @caller-index
                added (remove #(contains? before (key %)) after)]
            (and (seq added) (every? (comp uuid? key) added) (every? (comp keyword? val) added)
                 (uncaptured? callers fields owner (map val added))))))))


(defn- checked-route-scope
  [context row]
  (try
    (when-let [scope (positional-route-scope context row)]
      (if-let [current (:current-index context)]
        (let [latest (get-in @current [:source-rows (:id row)])]
          (when (and latest (same-route? context (:fn-id row) scope
                                         (positional-route-scope (merge context @current) latest)))
            scope))
        scope))
    (catch clojure.lang.ExceptionInfo error
      ;; An invalid legacy handler stays in the unresolved inventory.
      (when-not (and (:historical? context)
                     (#{:compile/invalid-lambda-params :compile/ambiguous-lambda-params} (:type (ex-data error))))
        (throw error)))))


(defn- exclusive-nullary-targets
  [source targets]
  (let [references (group-by :ref-fn-id (concat (:binding source) (:binding-version source)))
        other-uses (set
                     (concat (mapcat (juxt :ref-fn-id :resolver-fn-id)
                                     (concat (:binding-list-item source) (:binding-list-item-version source)))
                             (keep :resolver-fn-id (concat (:binding source) (:binding-version source)))
                             (mapcat :parent-ids (concat (:fn source) (:fn-version source)))))]
    (into #{} (keep (fn [[writer {:keys [target inferred-nullary?]}]]
                      (when (and inferred-nullary? (not (other-uses target))
                                 (= #{writer} (into #{} (map #(or (:binding-id %) (:id %))) (references target))))
                        target))) targets)))


(defn- install-positional
  [plan targets nullaries]
  (let [address (fn [id]
                  (when-let [{:keys [scope shared]} (targets id)]
                    (or (:address shared) [scope [handler]])))
        extra (keep (comp :additions :shared val) targets)
        move (fn [id-key row]
               (if-let [[scope path] (address (id-key row))]
                 (assoc row :scope-path scope :target-path path)
                 row))
        declaration-row (fn [id-key items]
                          (mapv #(if (nullaries (id-key %)) (assoc % :lambda-params []) %) items))]
    (-> plan
        (update :exceptions #(filterv (fn [{:keys [code id]}]
                                        (not (and (= :cross-reference-input code) (targets id)))) %))
        (cond-> (seq nullaries) (update-in [:changes :fn] (partial declaration-row :id))
                (seq nullaries) (update-in [:changes :fn-version] (partial declaration-row :fn-id))
                (seq nullaries) (update-in [:mapping :inferred-nullary-handlers] (fnil into #{}) nullaries))
        (update-in [:additions :input-binding] #(mapv (partial move :id) %))
        (update-in [:additions :input-binding-version] #(mapv (partial move :input-binding-id) %))
        (cond-> (seq extra) (update :additions #(apply merge-with into % extra)))
        (update-in [:mapping :binding-origins]
                   #(into {} (map (fn [[[[owner _] _ :as prior] id]]
                                    [(if-let [[scope path] (address id)] [[owner scope] path] prior) id])) %))
        (cond-> (seq extra)
          (update-in [:mapping :binding-origins] into
                     (for [{:keys [fn-id scope-path target-path id]} (mapcat :input-binding extra)]
                       [[[fn-id scope-path] target-path] id]))))))


(defn replay-positional
  "Replay a proven unary or nullary handler at its original route map
   insertion. Persist the original nullary ABI for handlers used only there."
  [source plan with-schema & [reader-history]]
  (let [possible (unresolved-handlers source plan)
        live (when (and (seq possible) (next (:branch source))) (revisions/live-root source))
        branch (if live (:id (first (remove :base-branch-id (:branch source)))) (original-branch source))]
    (if (and branch (seq possible))
      (let [base (route-context source plan branch)
            context (if live
                      (assoc base :historical? true
                             :fixed-handlers (delay (scoped/immutable-literal-readers
                                                      source branch (scoped/reasserted-writers source branch)))
                             :list-versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
                             :graph (with-callable-bodies (:graph base) (get-in plan [:changes :fn]))
                             :current-index (delay (update (source-index (assoc live :ns (:ns source)))
                                                           :graph with-callable-bodies (get-in plan [:changes :fn])))
                             :list-uses (scoped/historical-list-uses source (:rows base)
                                                                     (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                                                     branch))
                      (assoc base :reader-history reader-history))
            checked (cond-> context
                      live (assoc :caller-index (delay (index-callers source (:graph context)
                                                                      (:graph @(:current-index context))))))
            proved (with-schema #(into {} (keep (fn [row]
                                                  (when-let [proof (checked-route-scope checked row)]
                                                    [(:id row) proof]))) possible))
            nullaries (exclusive-nullary-targets source proved)
            targets (if live
                      (into {} (remove (fn [[_ {:keys [target inferred-nullary?]}]]
                                         (and inferred-nullary? (not (nullaries target))))) proved)
                      proved)]
        (install-positional plan targets nullaries))
      plan)))


(defn- preview-selection
  [owner envelope address field-keys fallback projection]
  (let [rows (ordered-lookup owner envelope address field-keys fallback)]
    {:rows rows :forwarded {(:id (first rows)) projection}}))


(defn- preview-group
  [context owner envelope protected address [claim & more :as group]]
  (let [raw (ids/slot-id (ids/fn-id "web.ring-adapter" :ring-request) :request)
        [[physical id]] (:steps claim)
        projection (get-in context [:rows id])]
    (cond
      (= address [[] [raw]])
      (let [same #(= [:request raw] (:keys %))
            direct (filter same group)
            queries (remove same group)
            first-read (first direct)]
        (when (and (= 2 (count direct)) (= 3 (count queries))
                   (not (protected address)) (every? (partial matching-selection? first-read) direct)
                   (every? #(= :request (callback-map/query-reader (:stored-fields context)
                                                                   (get-in context [:rows (second (first (:steps %)))]))) queries))
          (when-let [parts (split-forwarded-selection context owner envelope protected queries true)]
            (update parts :rows into (ordered-lookup owner envelope address (:keys first-read) (:fallback first-read))))))

      (and (empty? more) (= 1 (count (:steps claim))) (= physical (:physical claim))
           (= (:keys claim) [(first (second physical)) :ns-id]) (not (protected physical))
           (callback-map/ordinary-lexical-reader? (:rows context) projection)
           (callback-map/exact-projection-fallback? (first address) (second address) (:fallback claim)))
      (preview-selection owner envelope physical (:keys claim) (:fallback claim) id))))


(defn- preview-default
  [context writer owner envelope {:keys [reader fallback] field-keys :keys}]
  (let [address (reader-address context writer owner reader)
        field (ids/slot-id (ids/fn-id "core.collections" :get) :default)
        root (ids/fn-id "app.lookups" :fn-ns-path)
        [[_ row] & extra] (when (= [field :default] field-keys) (local-writers context owner address))]
    (when (and row (empty? extra) (= :absent (:kind fallback))
               (= [root [field] "value" true nil] (mapv row [:fn-id :target-path :expression-kind :value-present :value]))
               (= (:id row) (migration/derived-id :archived-ns-path-default root (:scope-path row) field)))
      (preview-selection owner envelope address field-keys (read-fallback context writer owner fallback) (:id row)))))


(defn replay-preview
  "Use the staged query declarations and the checked HTML writer paths for
   the preview handler's original two-key dictionary callback."
  [source plan selector-declaration html]
  (let [route (ids/fn-id "app.routes" :preview-page)
        owner (ids/fn-id "app.editor" :_pv-handler)
        [row & others] (filter #(= owner (:ref-fn-id %)) (:binding source))
        writer (:id row)
        branch (original-branch source)]
    (when (and branch selector-declaration (= route (:fn-id row)) (empty? others)
               (some #{row} (unresolved-handlers source plan)))
      (let [base (assoc (route-context source plan branch) ::query-key/reuse? true
                        :selector-declaration selector-declaration :stable-targets #{owner})
            stamp (stable-binding base row)
            graph (:graph base)
            entry (original-handler-entry graph route row)
            abi (original-handler-abi graph route row)
            [scope & extra] (route-reference-scopes base route)
            proof (query-key/prepare base plan stable-binding)]
        (when (and proof stamp scope (empty? extra) (= row (:row abi))
                   (= [:storage-query :request] (:parameters abi) (published-parameters (get-in base [:functions owner])))
                   (nil? (get-in base [:functions owner :constraint])))
          (let [absent (observed graph route entry abi #{})
                reads (map-reads graph route entry abi absent)
                prepared (html base writer reads)
                context (query-view (update base :list-uses merge (:uses prepared)) proof)
                {:keys [field record additions]} (private-input owner writer)
                special (keep #(preview-default context writer owner field %) (:remaining prepared))
                regular (remove #(preview-default context writer owner field %) (:remaining prepared))
                titles (map #(preview-selection owner field (:address %) (:keys %) (:fallback %) (:projection %)) (:titles prepared))
                dictionary (forwarded-dictionary-projections context writer owner field regular
                                                             (partial preview-group context owner field))
                fixed (fixed-projections context writer owner regular)]
            (when (and (seq absent) (every? #(= 1 (count %)) (vals absent))
                       (= (count absent) (count reads)) (every? (partial read-existed? context (:change-revision stamp)) reads)
                       (= 24 (count special)) (= 3 (count titles)) dictionary (some? fixed))
              (when-let [claimed (installed-route context row scope record
                                                  (apply merge-with into dictionary (concat titles special)) fixed)]
                (install plan context (assoc claimed :source row :stamp stamp :additions additions
                                             :relocated {} :borrowed []))))))))))


(defn- activated-parameter?
  "Multiple references in the same batch can make a callback callable.
   Require a previously unknown parameter on a reader from this very batch."
  [{:keys [functions installed-history] :as context} activation observations cut {:keys [fn-id declared unknown]}]
  (let [batch (juxt :branch-id :change-id :change-revision)]
    (and (seq unknown) (= declared (published-parameters (functions fn-id)))
         (every? (set declared) unknown)
         ((:reader-isolated? installed-history) fn-id)
         (some (fn [id]
                 (when-let [event (installed-use context id)]
                   (and (= fn-id (:fn-id event)) (uuid? (:ref-fn-id event))
                        (= (batch activation) (batch event))
                        (or (= (:created-at activation) (:created-at event))
                            (and (pos-int? (:change-revision activation))
                                 (uuid? (:change-id activation))
                                 (= (class cut) (class (:created-at event)) (class (:created-at activation)))
                                 (neg? (compare cut (:created-at event)))
                                 (neg? (compare (:created-at event) (:created-at activation))))))))
               (set (mapcat :uses (keys observations)))))))


(defn- handler-activation
  "Some archived handlers predate the callable type itself. Expose their
   envelope only at its actual declaration, after all readers exist."
  [{:keys [graph branch function-versions]} activation]
  (if (:change-revision activation)
    activation
    (let [id (get-in graph [:slot-map handler :type-fn-id])
          [start next-version] (sort-by :created-at (function-versions id))]
      (when (and (uuid? id) (= id (:fn-id start))
                 (revisions/historical-event branch [activation])
                 (revisions/historical-event branch [start])
                 (uuid? (:ref-fn-id activation))
                 (neg? (compare (:created-at activation) (:created-at start)))
                 (not= (:created-at start) (:created-at next-version)))
        start))))


(defn- earlier-layout
  "A later operand can introduce more reads of the same captured writer.
   Admit the earlier call only when the entire emitted layout is identical."
  [proposal prior cut]
  (let [event (:activation prior)
        batch (juxt :branch-id :change-id :change-revision)
        layout #(dissoc % :observations :activation)
        reads (:observations prior)]
    (when (and (seq reads) (pos-int? (:change-revision event)) (uuid? (:change-id event))
               (= (batch event) (batch (:activation proposal)))
               (not (pos? (compare (:created-at event) cut)))
               (every? (fn [[reader answer]] (= answer (get (:observations proposal) reader))) reads)
               (migration/same-edn? (layout proposal) (layout prior)))
      event)))


(defn- extended-layout
  "Allow a single append within an installation. Earlier rows must be
   byte-for-byte identical and all source observations must persist."
  [proposal prior cut]
  (let [layout #(dissoc % :constraint :rows)
        rows (set (:rows proposal))]
    (when (and (earlier-layout (layout proposal) (layout prior) cut)
               (neg? (compare (get-in prior [:activation :created-at]) (get-in proposal [:activation :created-at])))
               (seq (:rows prior)) (< (count (:rows prior)) (count rows))
               (every? rows (:rows prior))
               (:constraint prior) (:constraint proposal))
      {:activation (:activation prior) :prefix prior})))


(defn- installed-activation
  [{:keys [installed-history graph functions function-versions branch] :as context}
   {:keys [source activation observations] :as proposal}]
  (let [{caller :fn-id} source
        type-id (get-in graph [:slot-map handler :type-fn-id])
        body (:constraint (functions type-id))
        versions (function-versions type-id)
        start (first (sort (map :created-at versions)))
        {:keys [cuts] :as timeline} installed-history
        check (fn [cut]
                (let [raw ((:graph timeline) cut)
                      g (with-callable-bodies raw [(functions type-id)])
                      entry (original-handler-entry g caller source)
                      abi (when entry (routes/callable-writer g caller entry))]
                  (and (= source (:row abi))
                       (= (:parameters abi) (published-parameters (functions (:ref-fn-id source))))
                       (if (neg? (compare cut (:created-at activation)))
                         (let [trace (routes/callback-map-origin-index g caller entry abi {})
                               failure (some-> trace :answers ::routes/origins :error ex-data)]
                           (if (:complete? trace)
                             (let [scope (assoc context :graph g :stable-targets #{(:ref-fn-id source)})
                                   prior (candidate scope source)]
                               (or (earlier-layout proposal prior cut)
                                   (extended-layout proposal prior cut)))
                             (when (and (= :compile/invalid-lambda-params (:type failure))
                                        (or (= (:fn-id activation) (:fn-id failure))
                                            (activated-parameter? context activation observations cut failure)))
                               :waiting)))
                         (when (= observations (observed g caller entry abi #{})) activation)))))]
    (and start (contains? cuts (:created-at activation))
         (not (pos? (compare start (:created-at activation))))
         (= :fn (first body))
         (or (uuid? (:ref-fn-id activation))
             (and (= type-id (:fn-id activation)) (= start (:created-at activation))
                  (some #{activation} versions)))
         (every? #(and (= branch (:branch-id %)) (nil? (:deleted-at %))
                       (= (:constraint %) (:constraint (first versions)))) versions)
         (loop [[cut & more] (subseq cuts >= start) first-event nil]
           (if cut
             (when-let [event (check cut)]
               (if (= :waiting event)
                 (when-not first-event (recur more nil))
                 (when (and (or first-event (= cut (:created-at (:activation event event))))
                            (or (not first-event) (= event activation)
                                (and (not (:prefix first-event)) (not (:prefix event)))
                                (= first-event event)))
                   (recur more (or first-event event)))))
             first-event)))))


(defn- install-extended
  [plan context {:keys [source prefix activation constraint rows] :as proposal} definition]
  (let [earlier (set (:rows prefix))
        later (remove earlier rows)
        target (:ref-fn-id source)
        version (fn [event receipt]
                  (copy-version :fn :fn-id (assoc definition :id target :constraint receipt) event))]
    (-> (install plan context (assoc proposal :stamp (:activation prefix) :rows (:rows prefix)))
        (update-in [:additions :fn-version] into [(version (:activation prefix) (:constraint prefix))
                                                  (version activation constraint)])
        (update-in [:additions :input-binding] into later)
        (update-in [:additions :input-binding-version] into
                   (map #(copy-version :input-binding :input-binding-id % activation) later))
        (update-in [:mapping :binding-origins] into
                   (map (fn [{:keys [fn-id scope-path target-path id]}]
                          [[[fn-id scope-path] target-path] id]) later)))))


(defn- callback-definition
  "Retain every archived version. Copy the most recent description when
   the callable declaration stayed identical on the root branch."
  [branch versions]
  (if (next versions)
    (let [contract #(apply dissoc % :description :id stamp-keys)]
      (when (and (every? #(revisions/single-root-event branch [%]) versions)
                 (= (count versions) (count (set (map :created-at versions))))
                 (every? #(migration/same-edn? (contract (first versions)) (contract %)) (rest versions)))
        (last (sort-by :created-at versions))))
    (first versions)))


(defn- install-at-activation
  "Keep the original versions. The envelope and its route become visible
   together with the reference that made the callback callable."
  [plan context {:keys [source activation constraint scope] :as proposal}]
  (let [{target :ref-fn-id writer :id} source
        start (get-in proposal [:prefix :activation] activation)
        definition (callback-definition (:branch context) (filter #(= target (:fn-id %)) (get-in plan [:changes :fn-version])))
        [binding & extra] (get-in context [:projected writer])]
    (when (and definition binding (empty? extra)
               (nil? (:constraint definition)) (empty? (:scope-path binding))
               (every? #(neg? (compare (:created-at %) (:created-at start))) [definition binding]))
      (let [version (fn [entity key row]
                      (copy-version entity key (assoc row :id (key row)) start))
            result (if (:prefix proposal)
                     (install-extended plan context proposal definition)
                     (-> (install plan context (assoc proposal :stamp activation))
                         (update-in [:additions :fn-version] conj (version :fn :fn-id (assoc definition :constraint constraint)))))]
        (-> result
            (update-in [:additions :input-binding-version] conj
                       (version :input-binding :input-binding-id (assoc binding :scope-path scope))))))))


(defn- installed-context
  [{:keys [source graph target root timeline projected histories list-paths replaced-reference]} trusted]
  (let [type-id (get-in graph [:slot-map handler :type-fn-id])
        {:keys [members fns fields by-id]} target
        signature (get-in trusted [selector :signature])
        arguments (into {} (map (fn [[port t]]
                                  [port {:type t :required (get-in signature [:physical-abi :arguments port :required])}]))
                        (:args signature))]
    (when (and timeline list-paths @timeline (= selector (:fn-id signature))
               (= selector-ports (vec (keys (:args signature))))
               (every? :required (vals arguments)))
      (index-rows
        {:graph (with-callable-bodies graph [(fns type-id)])
         :branch root :installed-history @timeline :projected projected :replaced-reference replaced-reference
         :original-items (into {} (map (juxt :id identity)) (mapcat val (:items-by-binding graph)))
         :source-rows (into {} (map (juxt :id identity)) (mapcat val (:bindings-by-fn graph)))
         :versions (:binding histories) :item-history (:item histories) :function-versions (:fn histories)
         :functions fns :members members :stored-fields fields :relocated (constantly nil)
         :fields (update-vals members #(into #{} (map :slot-id) %))
         :selector-declaration (assoc signature :args arguments :return-type (:return signature))
         :list-uses @list-paths :callers (route-callers source)}
        by-id))))


(defn- installed-scope?
  "The shared method path can predate a new route. For a method appended
   separately, require the item and its projection before activation."
  [{:keys [branch projected list-uses source-rows] :as context} scope stamp activation]
  (let [birth (:created-at stamp)
        active (:created-at activation)]
    (every? (fn [[previous id]]
              (when-let [{:keys [created-at item-id binding-id ref-fn-id] :as event} (installed-use context id)]
                (or (= birth created-at)
                    (and (nil? item-id) (= (class birth) (class created-at)) (neg? (compare created-at birth))
                         (revisions/historical-event branch [event])
                         (or (:list-append event)
                             (and (uuid? ref-fn-id)
                                  (= ref-fn-id (:ref-fn-id (first (projected id)))))))
                    (and (= id item-id) (= previous binding-id)
                         (= [previous id] (get-in list-uses [id :path]))
                         (:list-append (source-rows previous))
                         (uuid? ref-fn-id) (= (class birth) (class created-at) (class active))
                         (neg? (compare created-at active))
                         (= [(:id event) id created-at "ref" ref-fn-id]
                            ((juxt :id :input-binding-id :created-at :expression-kind :ref-fn-id)
                             (revisions/single-root-event branch (projected id))))))))
            (partition 2 1 (cons nil scope)))))


(defn- installed-proposal
  [{:keys [branch function-versions installed-history callers] :as context}
   {caller :fn-id target :ref-fn-id :as source}]
  (when (and (= #{caller} (callers target))
             (every? #(and ((:reader-isolated? installed-history) %)
                           (revisions/historical-event branch (function-versions %))) [caller target]))
    (when-let [{:keys [activation relocated borrowed scope stamp] :as proposal}
               (candidate (assoc context :stable-targets #{target}) source)]
      (when-let [event (handler-activation context activation)]
        (let [active (assoc proposal :activation event)]
          (when (and (empty? relocated) (empty? borrowed)
                     (= (:id source) (:binding-id stamp))
                     (every? #(= target (:fn-id %)) (:rows proposal))
                     (installed-scope? context scope stamp event))
            (when-let [first-event (installed-activation context active)]
              (let [start (:activation first-event first-event)]
                (when (installed-scope? context scope stamp start)
                  (if (:prefix first-event)
                    (assoc active :prefix (:prefix first-event))
                    (assoc active :activation start)))))))))))


(defn- share-public-addresses
  [{:keys [source additions constraint rows] :as proposal} labels]
  (let [owner (:ref-fn-id source)
        [receipt] (callback-map/entries {:constraint constraint})
        address (juxt :scope-path :target-path)
        choices (into {} (map (juxt address identity)) rows)
        view {:bindings (into {} (map (juxt :id identity)) rows)
              :members (group-by :fn-id (:fn-slot additions))
              :fields (into {} (map (juxt :id identity)) (:slot additions))}
        {shared true relays false} (group-by #(contains? choices (address %)) labels)
        items (mapv #(callback-storage/encode-public-selector view owner receipt (choices (address %)) %) shared)
        removed (into #{} (mapcat (fn [label]
                                    (let [id (:id (choices (address label)))]
                                      (cons id (map #(callback-storage/operand-id id %) selector-ports))))) shared)]
    (when (and (seq shared) (every? some? items) (= (count removed) (* 5 (count shared)))
               (every? #(= owner (:fn-id %)) labels))
      (assoc proposal
             :direct-relays relays
             :constraint (:constraint (callback-map/pack proposal (vec (sort-by first items))))
             :rows (into (filterv #(not (removed (:id %))) rows) labels)))))


(defn- covered-request-sites?
  "Every original request read beneath this direct-call projection has
   its own mounted selector. An omitted key must still fall back to nil."
  [list-uses {:keys [source rows]} reads {:keys [scope-path public-root] :as relay}]
  (let [below? #(= scope-path (take (count scope-path) %))
        expected (for [[{:keys [uses slot-id]} _] reads
                       :when (= (:id source) (first uses))
                       :let [[scope :as address] (scoped/replay-address list-uses [(subvec uses 1) [slot-id]])]
                       :when (below? scope)]
                   address)
        actual (filter #(and (= selector (:ref-fn-id %)) (below? (:scope-path %))) rows)
        operands (into {} (map (juxt :id identity)) rows)
        value (fn [id port]
                (select-keys (operands (callback-storage/operand-id id port))
                             [:expression-kind :value-present :value]))]
    (and public-root (seq scope-path) (or (= "projection" (:expression-kind relay))
                                          (and (= "request" (:public-name relay)) (nil? (:expression-kind relay))))
         (seq expected) (= (frequencies expected) (frequencies (map (juxt :scope-path :target-path) actual)))
         (every? (fn [{:keys [id target-path]}]
                   (and (= {:expression-kind "value" :value-present true :value :request} (value id :preferred))
                        (= {:expression-kind "value" :value-present true :value (first target-path)} (value id :secondary))
                        (= {:expression-kind "value" :value-present true :value nil} (value id :fallback))))
                 actual))))


(defn covered-request?
  [list-uses proposal reads relay]
  (and (= "projection" (:expression-kind relay))
       (covered-request-sites? list-uses proposal reads relay)))


(defn- named-layout
  [{:keys [prefix] :as proposal} labels]
  (let [public (labels proposal)]
    (when-let [final (share-public-addresses proposal public)]
      (if prefix
        (when (= public (labels prefix))
          (when-let [initial (share-public-addresses prefix public)]
            (when (and (= (:direct-relays initial) (:direct-relays final))
                       (every? (set (:rows final)) (:rows initial)))
              (assoc final :prefix initial))))
        final))))


(defn- after-selector
  "An earlier pass may already have installed the shared selector.
   Keep the verified read interval, but publish no use before its source."
  [{:keys [input-events root]} {:keys [activation] :as proposal}]
  (let [[first-use & later] (sort-by :created-at (get input-events selector))]
    (if (and first-use (pos? (compare (:created-at first-use) (get-in proposal [:prefix :activation :created-at] (:created-at activation)))))
      (when (and (not (:prefix proposal)) (empty? later) (= selector (:fn-id first-use))
                 (revisions/single-root-event root [first-use]))
        (assoc proposal :activation first-use))
      proposal)))


(defn replay-installed
  "Accept an installed map callback only after checking both the original
   timeline and the public inputs of the mounted and direct calls."
  [ctx plan trusted labels verified-plan & [published]]
  (if-let [context (installed-context ctx trusted)]
    (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
          handlers (filter #(and (= handler (:slot-id %)) (:ref-fn-id %) (pending (:id %)))
                           (vals (:source-rows context)))
          proposals (keep (fn [row]
                            (when-let [proposal (some->> (installed-proposal context row) (after-selector ctx))]
                              (if published
                                (when-not (:prefix proposal)
                                  (when-let [layout (share-public-addresses proposal (published (:ref-fn-id row) (:activation proposal)))]
                                    (when-not (:direct-relays layout)
                                      (update layout :rows #(filterv (complement :public-root) %)))))
                                (named-layout proposal labels))))
                          (if published (filter #(published (:ref-fn-id %) nil) handlers) handlers))]
      (first
        (reduce (fn [[current index :as prior] proposal]
                  (let [trial (install-at-activation current index proposal)]
                    (if-let [verified (and trial (verified-plan trial proposal))]
                      ;; Subsequent routes can use the same selector from its first activation.
                      [verified (assoc-in index [:functions selector] {:id selector})]
                      prior)))
                [plan context]
                (sort-by (juxt #(get-in % [:prefix :activation :created-at] (get-in % [:activation :created-at])) (comp :id :source)) proposals))))
    plan))


(defn- request-history?
  "Allow a missing declared request only before the first valid use.
   Every subsequent snapshot must prove the same callable route."
  [cuts inspect]
  (loop [[cut & more] cuts active? false]
    (if cut
      (case (inspect cut)
        :waiting (when-not active? (recur more false))
        :ready (recur more true)
        nil)
      active?)))


(defn- installed-request
  [{:keys [graph functions installed-history function-versions branch callers] :as context}
   {caller :fn-id target :ref-fn-id :as source}]
  (let [type-id (get-in graph [:slot-map handler :type-fn-id])
        versions (function-versions type-id)
        start (first (sort (map :created-at versions)))
        {:keys [cuts reader-isolated?]} installed-history
        stamp (installed-use context (:id source))]
    (when (and stamp (= [:request] (published-parameters (functions target)))
               (= #{caller} (callers target)) (every? reader-isolated? [caller target])
               (contains? cuts start) (not (pos? (compare (:created-at stamp) start)))
               (every? #(and (= branch (:branch-id %)) (nil? (:deleted-at %))
                             (= (:constraint %) (:constraint (first versions)))) versions))
      (when-let [final (checked-route-scope context source)]
        (when (and (:shared final)
                   (request-history?
                     (subseq cuts >= start)
                     (fn [cut]
                       (let [snapshot (with-callable-bodies ((:graph installed-history) cut) [(functions type-id)])]
                         (try
                           (when-let [prior (positional-route-scope (assoc context :graph snapshot) source)]
                             (when (same-route? context caller prior final) :ready))
                           (catch clojure.lang.ExceptionInfo error
                             (let [{:keys [type fn-id declared unknown]} (ex-data error)]
                               (when (= [:compile/invalid-lambda-params target [:request] [:request]]
                                        [type fn-id declared unknown])
                                 :waiting))))))))
          final)))))


(defn replay-installed-requests
  "Recheck delayed unary methods against the installed package timeline.
   Keep the shared writer and list-item timestamps from positional replay."
  [{:keys [source projected] :as ctx} plan trusted verify-plan]
  (if-let [context (installed-context ctx trusted)]
    (let [index (assoc context :historical? true :list-versions projected
                       :caller-index (delay (index-callers source (:graph context) (:graph context))))
          pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))]
      (reduce (fn [current {:keys [id fn-id ref-fn-id] :as row}]
                (if-let [proof (installed-request index row)]
                  (let [trial (install-positional current {id proof} #{})]
                    (or (verify-plan trial [fn-id ref-fn-id]) current))
                  current))
              plan
              (sort-by :id (filter #(and (= handler (:slot-id %)) (:ref-fn-id %) (pending (:id %))
                                         (or (nil? (:request-owner ctx)) (= (:request-owner ctx) (:fn-id %))))
                                   (vals (:source-rows context))))))
    plan))


(defn install-request-handler
  "Move a verified single-caller request into its original method scope.
   This path only accepts writers whose route already existed at creation."
  [{:keys [source projected] :as ctx} plan trusted owner target]
  (when-let [{:keys [graph callers source-rows] :as context} (installed-context ctx trusted)]
    (let [index (assoc context :historical? true :list-versions projected
                       :caller-index (delay (index-callers source graph graph)))
          [row & others] (filter #(and (= owner (:fn-id %)) (= target (:ref-fn-id %))
                                       (= handler (:slot-id %))) (vals source-rows))]
      (when (and row (empty? others) (= #{owner} (callers target))
                 (some #(= [:cross-reference-input (:id row)] ((juxt :code :id) %)) (:exceptions plan)))
        (when-let [proof (checked-route-scope index row)]
          (when (and (nil? (:shared proof)) (= [:request] (get-in proof [:abi :parameters])))
            (install-positional plan {(:id row) proof} #{})))))))


(defn mounted-input
  "Store handler projections shared by direct calls and the mounted dictionary callback."
  [{:keys [list-paths]} parameters activation rows {:keys [writer site fields]} record]
  (let [{route :fn-id target :ref-fn-id} writer
        [scope] (scoped/replay-address @list-paths [(:uses site) [(:slot-id site)]])
        selectors (mapv (fn [{:keys [id scope-path target-path public-name]}]
                          [(str (migration/derived-id :callback-envelope-lookup target scope-path target-path))
                           ["keyword" public-name] ["uuid" (str (fields (keyword public-name)))] nil (str id)])
                        (filter :public-name rows))
        owned (into (set (map (comp parse-uuid first) selectors))
                    (for [[selection] selectors slot callback-storage/ports]
                      (callback-storage/operand-id (parse-uuid selection) slot)))
        receipt (callback-map/declaration (:id writer) route record owned {})]
    (when (= parameters (mapv (comp keyword :public-name) (filter :public-name rows)))
      {:scope scope :activation activation
       :constraint (:constraint (callback-map/pack {:constraint receipt} selectors))
       ;; The handler needs these projections both directly and when mounted.
       :rows (mapv #(if (:public-name %) % (dissoc % :public-root)) rows)})))


(defn install-method
  "Install a checked dictionary layout at the revision where the
   method's dependencies become available. Verify the sole caller,
   method path and callable signature across all supplied cuts."
  [{:keys [origins] :as ctx} plan trusted owner target cuts proof prepare]
  (when-let [{:keys [callers graph source-rows versions branch functions installed-history] :as context}
             (installed-context ctx trusted)]
    (when (= #{owner} (callers target))
      (let [{:keys [writer] :as evidence} (proof graph)
            id (:id writer)
            type (get-in graph [:slot-map handler :type-fn-id])
            history (fn [cut]
                      (with-callable-bodies ((:graph installed-history) cut) [(functions type)]))
            birth (revisions/single-root-event branch (versions id))]
        (when (and birth (= writer (source-rows id))
                   (= [owner target handler] (mapv writer [:fn-id :ref-fn-id :slot-id]))
                   (= id (origins [[owner []] [handler]]))
                   (every? #(= evidence (proof (history %))) cuts))
          (let [{:keys [record additions]} (private-input target id)
                {:keys [activation scope rows] :as proposal} (prepare evidence record)]
            (when (and (= (:created-at activation) (first cuts))
                       (installed-scope? context scope birth activation)
                       (not-any? (fn [{:keys [fn-id scope-path target-path id]}]
                                   (or (origins [[fn-id scope-path] target-path])
                                       (get-in context [:rows id]))) rows))
              (install-at-activation plan context (assoc proposal :source writer :relocated {} :additions additions)))))))))


(def comparison-handlers
  (into #{} (map (partial ids/fn-id "app.branches"))
        [:diff-branches-handler :diff-view-handler :preview-conflicts-handler]))


(defn- comparison-paths
  "A changed clause may have moved below a tail constructor. The current
   operand and both projected events must agree with the archived path."
  [{:keys [original-items list-uses rows projected branch] :as context} reads activation]
  (let [missing (into #{} (comp (mapcat #(get-in % [:reader :uses]))
                                (filter original-items) (remove list-uses)) reads)
        expand (fn [id]
                 (let [{:keys [binding-id ref-fn-id]} (original-items id)
                       edge (rows binding-id)
                       item (rows id)
                       live? (fn [r]
                               (let [e (last (sort-by :created-at (projected (:id r))))
                                     shape (juxt :scope-path :target-path :expression-kind :ref-fn-id)]
                                 (and e (= branch (:branch-id e)) (nil? (:deleted-at e))
                                      (not (pos? (compare (:created-at e) (:created-at activation))))
                                      (= (shape r) (shape e)))))]
                   (when (and (uuid? ref-fn-id) (= ref-fn-id (:ref-fn-id item))
                              (= "ref" (:expression-kind item) (:expression-kind edge))
                              (= [] (:scope-path item)) (= (:fn-id item) (:ref-fn-id edge))
                              (live? edge) (live? item))
                     [id {:path (conj (:scope-path edge) binding-id id)}])))
        extra (into {} (keep expand) missing)]
    (when (= (count missing) (count extra)) (update context :list-uses merge extra))))


(defn- comparison-query
  "The parser already forwards request, limit and default. Keep the
   physical split-string override inside its nonblank branch."
  [{:keys [rows] :as context} writer owner envelope reads routes]
  (let [query (ids/fn-id "app.branches" :_query-params)
        parser (ids/fn-id "core.strings" :parse-query-string)
        split (ids/slot-id (ids/fn-id "core.strings" :str-split) :string)
        coalesce (ids/fn-id "core.logic" :coalesce)
        value (ids/slot-id coalesce :value)
        keyed (filter :keys reads)
        [entry & more] (filter #(= [split] (:keys %)) keyed)
        scope (first (when entry (reader-address context writer owner (:reader entry))))
        prefix (vec (take-while #(not= query (:ref-fn-id (rows %))) scope))
        depth (inc (count prefix))]
    (when (and entry (empty? more) (= 4 (count keyed)) (= (+ depth 3) (count scope))
               (= :writer (get-in entry [:fallback :kind]))
               (= query (get-in entry [:fallback :fn-id])))
      (let [via (subvec scope 0 depth)
            path (subvec scope depth)
            step (migration/derived-id :archived-query-parser-input parser path split)
            projection (migration/derived-id :archived-query-parser-input parser (conj path step) value)
            source (callback-map/forwarding-source (rows projection))
            address (juxt :scope-path :target-path)
            bindings (into {} (map (juxt :id identity)) (:rows routes))
            picks (set (for [r (:rows routes) :when (= selector (:ref-fn-id r))]
                         (mapv #(get-in bindings [(callback-storage/operand-id (:id r) %) :value]) [:preferred :secondary])))]
        (when (and (= coalesce (:ref-fn-id (rows step)))
                   (= source [(migration/derived-id :archived-parser-string (ids/slot-id parser :string))])
                   (= [[] source] (address (rows (get-in entry [:fallback :binding-id]))))
                   (every? #(and (= :absent (get-in % [:fallback :kind])) (picks (:keys %)))
                           (remove #{entry} keyed)))
          (preview-selection owner envelope [(conj scope step) [value]] [split]
                             {:expression-kind "projection" :value-present false
                              :projection-scope-path via :projection-path source} projection))))))


(defn- request-layout
  [graph {:keys [fn-id ref-fn-id] :as writer}]
  (let [entry (original-handler-entry graph fn-id writer)
        abi (when entry (routes/callable-writer graph fn-id entry))
        fields (surface/public-free-entries ref-fn-id graph)
        captures (surface/public-free-entries fn-id graph)
        parameters (if (comparison-handlers ref-fn-id) [:branch-row :request :default] [:request :default])]
    (when (and (= writer (:row abi)) (= parameters (:parameters abi))
               (= (conj parameters :limit) (mapv :ext-name fields))
               (= [[:limit true true ref-fn-id]] (mapv (juxt :ext-name :captured? :optional? :via) captures)))
      (when-let [absent (observed graph fn-id entry abi #{})]
        (when-let [reads (map-reads graph fn-id entry abi absent)]
          {:reads (sort-by (comp (juxt :uses :slot-id :item-id) :reader) reads) :request (:slot-id (first (filter #(= :request (:ext-name %)) fields))) :positions (:positional abi)})))))


(defn- branch-selections
  "An archived merge can look up the physical UUID before the shared
   name. Keep the existing source or target projection as the fallback."
  [{:keys [rows stored-fields]} owner envelope source-of protected address group]
  (let [[scope path] address
        field (first path)
        label (get-in stored-fields [field :name])
        selection
        (fn [{:keys [physical steps fallback] ks :keys}]
          (let [[[via id] & more] steps
                reader (rows id)
                target (second physical)
                origin ((juxt :projection-scope-path :projection-path) fallback)
                comparison? (and (comparison-handlers owner) (= "branch-row" label))]
            (when (and (= physical via) (empty? more) (not (protected physical))
                       (= target (:target-path reader))
                       (or (= ks [(first target) (keyword label)])
                           (and comparison? (= ks [:branch-row (first target)])))
                       (= path (callback-map/forwarding-source reader))
                       (if comparison?
                         (callback-map/branch-fallback-matches? rows scope reader fallback)
                         (= origin (source-of owner address)))
                       (or (and (= "branch-row" label) (callback-map/branch-reader? reader))
                           (and (= "m" label) (= origin address)
                                (callback-map/ordinary-lexical-reader? rows reader))))
              (preview-selection owner envelope physical ks
                                 (if comparison? fallback
                                     {:expression-kind "projection" :value-present false
                                      :projection-scope-path scope :projection-path path}) id))))
        parts (mapv selection group)]
    (when (and (seq parts) (every? some? parts)
               (= (count parts) (count (set (map :physical group)))))
      (apply merge-with into parts))))


(defn- anchored-request
  [context writer scope activation labels {:keys [reads request]} source-of]
  (let [{id :id owner :ref-fn-id} writer
        {:keys [field record additions]} (private-input owner id)
        group (when source-of (partial branch-selections context owner field source-of))
        comparison? (comparison-handlers owner)
        query (ids/fn-id "app.branches" :_query-params)
        {ordinary false params true} (group-by #(boolean (and comparison?
                                                              (some (fn [edge] (= query (get-in context [:rows edge :ref-fn-id])))
                                                                    (get-in % [:reader :uses])))) reads)
        routes (forwarded-dictionary-projections context id owner field ordinary group)
        special (when (and comparison? routes) (comparison-query context id owner field params routes))
        generated (if comparison? (when special (merge-with into routes special)) routes)
        fixed (fixed-projections context id owner reads)
        names (cond-> #{"request" "default" "limit"} comparison? (conj "branch-row"))
        anchor (first (filter #(= (if comparison? "branch-row" "request") (:public-name %)) labels))
        address ((juxt :scope-path :target-path) anchor)
        direct (ordered-lookup owner field address (if comparison? [:branch-row] [:request request])
                               {:expression-kind "value" :value-present true :value nil})]
    ;; Each physical request keeps its own UUID lookup. The shared input
    ;; also needs the named selection when invoked through the method.
    (when (and (seq (:forwarded generated)) (if source-of (seq fixed) (= [] fixed))
               (= (count names) (count labels)) (= names (set (map :public-name labels)))
               (every? #(= owner (:fn-id %)) labels) (uuid? request)
               (some #(= [:request request] (:keys %)) reads)
               (not-any? #(= address ((juxt :scope-path :target-path) %)) (:rows generated)))
      (when-let [route (installed-route context writer scope record (update generated :rows into direct) fixed)]
        (let [proposal (assoc route :source writer :activation activation :relocated {} :additions additions)
              shared (share-public-addresses proposal labels)]
          (when (and shared (empty? (:direct-relays shared)))
            (update shared :rows #(filterv (complement :public-name) %))))))))


(defn install-anchored-request
  "Reuse the installed public labels. Recheck the callback key order,
   including the physical fallbacks, at every active reader revision."
  [{:keys [origins] :as ctx} plan trusted writer scope activation cuts labels source-of]
  (when-let [{:keys [graph functions installed-history callers source-rows rows] :as context}
             (installed-context ctx trusted)]
    (let [{owner :fn-id target :ref-fn-id id :id} writer
          type (get-in graph [:slot-map handler :type-fn-id])
          birth (installed-use context id)]
      (when (and (= #{owner} (callers target)) (= writer (source-rows id)) birth
                 (= handler (:slot-id writer)) (= id (origins [[owner []] [handler]]))
                 (= [scope] (vec (route-reference-scopes context owner)))
                 (= (:created-at activation) (first cuts))
                 (installed-scope? context scope birth activation))
        (when-let [layout (request-layout graph writer)]
          (when (every? (fn [cut]
                          (let [g (with-callable-bodies ((:graph installed-history) cut) [(functions type)])]
                            (= layout (request-layout g writer)))) cuts)
            (when-let [index (if (comparison-handlers target)
                               (comparison-paths context (:reads layout) activation)
                               context)]
              (when-let [proposal (anchored-request index writer scope activation labels layout source-of)]
                (when-not (some (fn [{:keys [id fn-id scope-path target-path]}]
                                  (or (rows id) (origins [[fn-id scope-path] target-path]))) (:rows proposal))
                  (install-at-activation plan context proposal))))))))))


(defn- execution-observations
  [graph writer]
  (let [owner (:fn-id writer)
        entry (original-handler-entry graph owner writer)
        abi (when entry (routes/callable-writer graph owner entry))]
    (when (and (= writer (:row abi)) (= [:storage-query :request] (:parameters abi)))
      (let [absent (observed graph owner entry abi #{})]
        (when (and (seq absent) (every? #(= 1 (count %)) (vals absent)))
          (map-reads graph owner entry abi absent))))))


(defn- shared-rejection
  "The rejection arm now reads the validation writer. Prove that the
   archived callback selected the same keys and fallbacks in both arms."
  [reads then validation]
  (let [branch #(get-in % [:reader :uses 2])
        arms (group-by branch reads)
        repeated (arms then)]
    (when (and (uuid? then) (uuid? validation) (not= then validation) (seq repeated)
               (= (frequencies (walk/postwalk-replace {then validation} repeated))
                  (frequencies (arms validation))))
      (filterv #(not= then (branch %)) reads))))


(defn- execution-layout
  [{:keys [by-port] :as context} {:keys [ref-fn-id id] :as writer} scope activation labels reads]
  (let [direct (set (map :id labels))
        ;; Public projections belong to direct calls. The shared selectors
        ;; are packed into those rows after the callback reads are proved.
        index (update context :by-port
                      #(apply dissoc % (for [[address bindings] by-port
                                             :when (every? (comp direct :id) bindings)] address)))
        {:keys [field record additions]} (private-input ref-fn-id id)
        generated (forwarded-dictionary-projections index id ref-fn-id field reads)
        fixed (when generated (fixed-projections index id ref-fn-id reads))]
    (when (and (seq (:forwarded generated)) (some? fixed))
      (when-let [route (installed-route index writer scope record generated fixed)]
        (let [proposal (assoc route :source writer :activation activation :relocated {} :additions additions)
              shared (share-public-addresses proposal labels)
              relays (:direct-relays shared)
              requests (for [{:keys [reader fallback]} reads :when (= :request (:name reader))]
                         [reader [fallback]])
              ports (set (map (comp :slot-id first) requests))
              request-view (update proposal :rows
                                   #(filterv (fn [row]
                                               (or (not= selector (:ref-fn-id row))
                                                   (ports (first (:target-path row))))) %))]
          (when (and (= 2 (count relays)) (= #{"request" nil} (set (map :public-name relays)))
                     (every? #(= :absent (:kind (first (second %)))) requests)
                     (every? #(covered-request-sites? (:list-uses context) request-view requests %) relays))
            (update shared :rows #(filterv (complement :public-root) %))))))))


(defn install-execution
  "Attach the two-argument execution handler only after the response
   headers close. Verify all key choices across the active history."
  [{:keys [origins] :as ctx} plan trusted writer activation cuts labels then validation]
  (when-let [{:keys [graph functions installed-history callers source-rows rows] :as context}
             (installed-context ctx trusted)]
    (let [{caller :fn-id target :ref-fn-id id :id} writer
          type (get-in graph [:slot-map handler :type-fn-id])
          birth (installed-use context id)
          [scope & extra] (route-reference-scopes context caller)]
      (when (and scope (empty? extra) birth (= #{caller} (callers target)) (= writer (source-rows id))
                 (= handler (:slot-id writer)) (= id (origins [[caller []] [handler]]))
                 (= (:created-at activation) (first cuts)) (installed-scope? context scope birth activation))
        (let [expected (execution-observations graph writer)]
          (when-let [reads (shared-rejection expected then validation)]
            (when-let [proposal (execution-layout context writer scope activation labels reads)]
              (when (and (not-any? (fn [{:keys [id fn-id scope-path target-path]}]
                                     (or (rows id) (origins [[fn-id scope-path] target-path]))) (:rows proposal))
                         (every? (fn [cut]
                                   (let [g (with-callable-bodies ((:graph installed-history) cut) [(functions type)])]
                                     (= expected (execution-observations g writer)))) cuts))
                (when-let [trial (install-at-activation plan context proposal)]
                  [trial scope (:direct-relays proposal)])))))))))


(defn- branch-options-activation
  "The option list opens the seven nested readers of create-branch!.
   Keep the earlier, shorter handler until the entire list is present."
  [{:keys [graph item-history branch]}]
  (let [owner (ids/fn-id "app.branches" :_branch-create-entries)
        [edge & more] (get-in graph [:bindings-by-fn owner])
        items (sort-by :position (get-in graph [:items-by-binding (:id edge)]))
        events (mapv #(revisions/single-root-event branch (item-history (:id %))) items)]
    (when (and (:list-append edge) (empty? more) (= (range 5) (map :position items))
               (every? some? events)
               (every? true? (map (fn [item event]
                                    (and (= (:id item) (:item-id event))
                                         (= (:id edge) (:binding-id event))
                                         (uuid? (:ref-fn-id item))
                                         (= (:ref-fn-id item) (:ref-fn-id event)))) items events))
               (apply = (map (juxt :change-id :change-revision :created-at) events)))
      (first events))))


(defn- branch-command-layout
  [context {:keys [id ref-fn-id] :as writer} scope activation reads]
  (let [{:keys [field record additions]} (private-input ref-fn-id id)
        requests (filter #(= :request (get-in % [:reader :name])) reads)
        generated (forwarded-dictionary-projections
                    context id ref-fn-id field reads
                    (fn [protected _ claims]
                      (split-forwarded-selection context ref-fn-id field protected claims true)))
        fixed (when generated (fixed-projections context id ref-fn-id reads))]
    (when (and (seq (:forwarded generated)) (some? fixed) (seq requests)
               (every? #(and (= :absent (get-in % [:fallback :kind]))
                             (= [:request (get-in % [:reader :slot-id])] (:keys %))) requests))
      (when-let [route (installed-route context writer scope record generated fixed)]
        (assoc route :source writer :activation activation :additions additions :relocated {})))))


(defn install-branch-command
  "Preserve the direct request argument and use the pinned nil default
   only on the mounted POST path. Recheck all later callback dictionaries."
  [{:keys [origins timeline] :as ctx} plan trusted family verify]
  (let [caller (ids/fn-id "app.routes" :branches-create-data)
        owner (ids/fn-id "app.branches" :create-branch-handler)
        writer (get-in ctx [:graph :binding-by-fn-slot [caller handler]])
        id (:id writer)]
    (when (and (= owner (:ref-fn-id writer)) (= id (origins [[caller []] [handler]]))
               (some #(= [:cross-reference-input id] ((juxt :code :id) %)) (:exceptions plan)))
      (when-let [{:keys [graph functions installed-history callers rows] :as context} (installed-context ctx trusted)]
        (let [type (get-in graph [:slot-map handler :type-fn-id])
              [scope & extra] (route-reference-scopes context caller)
              birth (installed-use context id)
              activation (branch-options-activation context)
              nodes (family caller)]
          (when (and scope (empty? extra) birth activation (= #{caller} (callers owner))
                     (installed-scope? context scope birth activation)
                     (seq nodes) (every? (:reader-isolated? @timeline) (filter (:fn-map graph) nodes)))
            (let [cuts (subseq (revisions/closure-cuts ctx nodes) >= (:created-at activation))
                  reads (execution-observations graph writer)]
              (when (and (seq reads) (= (:created-at activation) (first cuts)))
                (when-let [proposal (branch-command-layout context writer scope activation reads)]
                  (when (and (not-any? (fn [{:keys [id fn-id scope-path target-path]}]
                                         (or (rows id) (origins [[fn-id scope-path] target-path]))) (:rows proposal))
                             (every? (fn [cut]
                                       (let [g (with-callable-bodies ((:graph installed-history) cut) [(functions type)])]
                                         (= reads (execution-observations g writer)))) cuts))
                    (when-let [trial (install-at-activation plan context proposal)]
                      (verify trial proposal))))))))))))


(defn- execution-query-reads
  [graph {:keys [fn-id] :as writer}]
  (let [entry (original-handler-entry graph fn-id writer)
        abi (when entry (original-handler-abi graph fn-id writer))]
    (when (and (= writer (:row abi)) (= [:storage-query :fn-id :request] (:parameters abi)))
      (let [absent (observed graph fn-id entry abi #{})]
        (when (and (seq absent) (every? #(= 1 (count %)) (vals absent)))
          (map-reads graph fn-id entry abi absent))))))


(defn- query-selections
  [context owner field protected address claims]
  (when-let [part (split-forwarded-selection context owner field protected claims true)]
    (if (some #(= :request (first (:keys %))) claims)
      ;; Each lookup reads query-params twice and the raw query string once.
      ;; The direct request port can be closed only after all three move.
      (when (and (not (protected address)) (seq (:query-parts part))
                 (= (* 3 (count (:query-parts part))) (count claims) (count (set (map :physical claims))))
                 (every? (fn [{:keys [physical fallback] ks :keys}]
                           (and (= [:request (first (second physical))] ks)
                                (= ["value" true nil] (mapv fallback [:expression-kind :value-present :value]))))
                         claims))
        (assoc part :request-sites #{address} :request-parts (:query-parts part)))
      part)))


(defn- execution-query-layout
  [context {:keys [ref-fn-id id] :as writer} scope activation labels reads]
  (let [{:keys [field record additions]} (private-input ref-fn-id id)
        generated (forwarded-dictionary-projections context id ref-fn-id field reads
                                                    (partial query-selections context ref-fn-id field))
        fixed (when generated (fixed-projections context id ref-fn-id reads))
        sites (:request-sites generated)]
    (when (and (seq sites) (= (count (:request-parts generated)) (count (:query-edges generated))) (some? fixed))
      (when-let [route (installed-route context writer scope record generated fixed)]
        (let [proposal (assoc route :source writer :activation activation :additions additions :relocated {})
              shared (share-public-addresses proposal labels)
              relays (:direct-relays shared)]
          (when (and (= (count relays) (count sites))
                     (= sites (set (map (juxt :scope-path :target-path) relays))))
            shared))))))


(defn install-execution-query
  "Install local nullable-key lookups at their original list revision.
   The shared query definition and other mounted callbacks stay unchanged."
  [{:keys [origins timeline] :as ctx} plan trusted writer nodes labels]
  (when-let [{:keys [graph functions installed-history callers rows] :as context} (installed-context ctx trusted)]
    (let [{caller :fn-id owner :ref-fn-id id :id} writer
          type (get-in graph [:slot-map handler :type-fn-id])
          [scope & extra] (route-reference-scopes context caller)
          birth (installed-use context id)]
      (when (and birth scope (empty? extra) (= #{caller} (callers owner))
                 (= id (origins [[caller []] [handler]]))
                 (seq nodes) (every? (:reader-isolated? @timeline) (filter (:fn-map graph) nodes)))
        (when-let [{:keys [stamp additions] :as proof}
                   (query-key/prepare context plan (fn [c row] (installed-use c (:id row))))]
          (let [cuts (subseq (revisions/closure-cuts ctx nodes) >= (:created-at stamp))
                added (:input-binding additions)
                index (query-view (update context :rows into (map (juxt :id identity) added)) proof)
                reads (execution-query-reads graph writer)]
            (when (and (seq reads) (= (:created-at stamp) (first cuts))
                       (installed-scope? context scope birth stamp))
              (when-let [proposal (execution-query-layout index writer scope stamp labels reads)]
                (let [address (juxt (juxt :fn-id :scope-path) :target-path)]
                  (when (and (not-any? #(or (rows (:id %)) (origins (address %))) (concat added (:rows proposal)))
                             (every? (fn [cut]
                                       (let [g (with-callable-bodies ((:graph installed-history) cut) [(functions type)])]
                                         (= reads (execution-query-reads g writer)))) cuts))
                    (let [prepared (-> (add-rows plan additions stamp)
                                       (update-in [:mapping :binding-origins] into (map (juxt address :id)) added))]
                      (when-let [trial (install-at-activation prepared index proposal)]
                        [trial proposal]))))))))))))


(defn- archived-query-item
  "Older list references can lack a revision number. Require both original
   events and their exact projections on the same branch before activation."
  [{:keys [branch versions projected item-history rows original-items]} stamp id]
  (let [[item & more] (item-history id)
        edge (:binding-id item)
        [binding & extra] (versions edge)
        [a & other-items] (projected id)
        [b & other-edges] (projected edge)
        event (juxt :id :change-id :change-revision :branch-id :created-at :deleted-at :author-id :author-label)
        child (rows id)
        parent (rows edge)]
    (when (and (not-any? seq [more extra other-items other-edges])
               (uuid? edge) (uuid? (:change-id item)) (uuid? (:ref-fn-id item))
               (= branch (:branch-id item) (:branch-id binding))
               (or (= (:change-id item) (:change-id binding))
                   (and (nil? (:change-id binding)) (:created-at binding) (:created-at item)
                        (neg? (compare (:created-at binding) (:created-at item)))))
               (= nil (:change-revision item) (:change-revision binding) (:deleted-at item) (:deleted-at binding))
               (= (event item) (event a)) (= (event binding) (event b))
               (every? #(and (:created-at %) (neg? (compare (:created-at %) (:created-at stamp)))) [item binding])
               (= id (:item-id item) (:input-binding-id a) (:id child))
               (= edge (:binding-id binding) (:input-binding-id b) (:id parent) (:binding-id (original-items id)))
               (= (:ref-fn-id item) (:ref-fn-id a) (:ref-fn-id child) (:ref-fn-id (original-items id)))
               (= (:fn-id child) (:ref-fn-id parent) (:ref-fn-id b))
               (= (:fn-id parent) (:fn-id binding) (:fn-id b)))
      {:path [edge id] :reader-event item})))


(defn- editor-query-model
  [graph {:keys [fn-id ref-fn-id] :as writer} parameters]
  (let [entry (original-handler-entry graph fn-id writer)
        abi (when entry (original-handler-abi graph fn-id writer))
        ports #(mapv (juxt :slot-id :ext-name :optional? :captured?) (surface/public-free-entries % graph))]
    (when (and (= writer (:row abi)) (= parameters (:parameters abi)))
      (let [absent (observed graph fn-id entry abi #{})]
        (when (and (seq absent) (every? #(= 1 (count %)) (vals absent)))
          {:reads (map-reads graph fn-id entry abi absent)
           :inputs [(ports fn-id) (ports ref-fn-id)] :absent absent})))))


(defn install-editor-query
  "Reuse the installed query operands without writing a second history
   for them. Verify the callback and its public readers at every cut."
  [{:keys [origins timeline] :as ctx} plan trusted writer nodes labels parameters prepare]
  (when-let [{:keys [graph functions installed-history callers rows item-history list-uses] :as context}
             (installed-context ctx trusted)]
    (let [{caller :fn-id owner :ref-fn-id id :id} writer
          type (get-in graph [:slot-map handler :type-fn-id])
          [scope & extra] (seq (route-reference-scopes context caller))
          birth (installed-use context id)]
      (when (and birth scope (empty? extra) (= #{caller} (callers owner))
                 (= id (origins [[caller []] [handler]]))
                 (seq nodes) (every? (:reader-isolated? @timeline) (filter (:fn-map graph) nodes)))
        (when-let [{:keys [stamp additions] :as proof}
                   (query-key/prepare (assoc context ::query-key/reuse? true) plan (fn [c row] (installed-use c (:id row))))]
          (let [cuts (subseq (revisions/closure-cuts ctx nodes) >= (:created-at stamp))
                model (editor-query-model graph writer parameters)
                reads (:reads model)
                missing (set (for [observation reads item (get-in observation [:reader :uses])
                                   :when (and (item-history item) (not (list-uses item)))] item))
                paths (into {} (map #(vector % (archived-query-item context stamp %))) missing)]
            (when (and (every? #(rows (:id %)) (:input-binding additions)) (every? some? (vals paths))
                       (seq reads) (= (:created-at stamp) (first cuts))
                       (installed-scope? context scope birth stamp))
              (let [index (query-view (update context :list-uses merge paths) proof)]
                (when-let [proposal (some-> (execution-query-layout index writer scope stamp labels reads) prepare)]
                  (let [address (juxt (juxt :fn-id :scope-path) :target-path)]
                    (when (and (not-any? #(or (rows (:id %)) (origins (address %))) (:rows proposal))
                               (every? (fn [cut]
                                         (let [g (with-callable-bodies ((:graph installed-history) cut) [(functions type)])]
                                           (= model (editor-query-model g writer parameters)))) cuts))
                      (when-let [trial (install-at-activation plan index proposal)]
                        [trial proposal]))))))))))))


(defn- pack-form-readers
  [{:keys [constraint rows additions source] :as proposal}]
  (let [owner (:ref-fn-id source)
        [receipt] (callback-map/entries proposal)
        view {:bindings (into {} (map (juxt :id identity)) rows)
              :members (group-by :fn-id (:fn-slot additions))
              :fields (into {} (map (juxt :id identity)) (:slot additions))}
        encoded (into [] (comp (filter #(and (= selector (:ref-fn-id %)) (seq (:scope-path %))))
                               (keep #(callback-storage/encode-selector view owner receipt %))) rows)
        removed (set (for [[key] encoded port selector-ports]
                       (callback-storage/operand-id (parse-uuid key) port)))]
    (when (and (seq encoded) (= (* 4 (count encoded)) (count removed)))
      (assoc (callback-map/pack proposal (vec (sort-by first (into (get constraint 2) encoded))))
             :rows (filterv #(not (removed (:id %))) rows)))))


(defn- form-route
  [context {owner :ref-fn-id id :id :as writer} scope stamp reads end capture]
  (let [{:keys [field record additions]} (private-input owner id)
        request (ids/slot-id (ids/fn-id "web.crud" :extract-entity-params) :request)
        requests (filter #(= :request (get-in % [:reader :name])) reads)
        ends (filter #(= :end (get-in % [:reader :name])) reads)
        closed (fn [xs path]
                 (every? (fn [{:keys [reader fallback]}]
                           (when-let [at (reader-address context id owner reader)]
                             (let [trace (forwarding-path context owner at)]
                               (and (= :absent (:kind fallback)) (not (:writer trace))
                                    (= path (:address trace)))))) xs))
        generated (forwarded-dictionary-projections context id owner field reads
                                                    (fn [protected _ claims]
                                                      (split-forwarded-selection context owner field protected claims true)))
        fixed (when generated (fixed-projections context id owner reads))
        lookups (filter #(and (= selector (:ref-fn-id %)) (= [end] (:target-path %))) (:rows generated))
        labels (mapv (fn [{:keys [scope-path target-path]}]
                       {:id (migration/derived-id :public-reader owner scope-path target-path)
                        :fn-id owner :scope-path scope-path :target-path target-path :value-present false
                        :expression-kind "projection" :projection-scope-path [] :projection-path [end] :public-root true})
                     lookups)
        selected (set (map (comp str :id) lookups))]
    (when (and (seq requests) (closed requests [[] [request]])
               (every? #(= [:request (get-in % [:reader :slot-id])] (:keys %)) requests)
               (seq labels) (= (count labels) (count selected) (count ends))
               (= (set (map (juxt :scope-path :target-path) labels))
                  (set (for [{:keys [reader]} ends
                             :let [at (reader-address context id owner reader)]]
                         (:address (forwarding-path context owner at)))))
               (every? #(and (= [end :end] (:keys %)) (= :absent (get-in % [:fallback :kind]))) ends)
               (some? fixed))
      (let [root (ordered-lookup owner field [[] [request]] [:request request]
                                 {:expression-kind "value" :value-present true :value nil})]
        (when-let [route (installed-route context writer scope record (update generated :rows into root) fixed)]
          (when-let [shared (share-public-addresses
                              (assoc route :activation stamp :source writer :relocated {} :additions additions) labels)]
            (when-let [constraint (capture shared selected end :end end)]
              (pack-form-readers (assoc shared :constraint constraint)))))))))


(defn install-form-action
  "Keep each original physical form lookup, including its lexical fallback.
   Intern only operands which decode to the same selection."
  [{:keys [origins] :as ctx} plan trusted writer nodes stamp end capture]
  (when-let [{:keys [graph installed-history callers rows] :as context} (installed-context ctx trusted)]
    (let [{caller :fn-id owner :ref-fn-id id :id} writer
          [scope & extra] (seq (route-reference-scopes context caller))
          birth (installed-use context id)
          cuts (subseq (revisions/closure-cuts ctx nodes) >= (:created-at stamp))]
      (when (and birth scope (empty? extra) (= #{caller} (callers owner))
                 (= id (origins [[caller []] [handler]]))
                 (installed-scope? context scope birth stamp)
                 (= [(:created-at stamp)] (vec cuts))
                 (every? (:reader-isolated? installed-history) (filter (:fn-map graph) nodes)))
        (let [history ((:graph installed-history) (:created-at stamp))
              model (editor-query-model graph writer [:default :request])
              same? (fn [id]
                      (and (= (get-in graph [:fn-map id]) (get-in history [:fn-map id]))
                           (= (set (get-in graph [:bindings-by-fn id])) (set (get-in history [:bindings-by-fn id])))))]
          (when (and (seq (:reads model)) (every? same? nodes))
            (when-let [proposal (form-route context writer scope stamp (:reads model) end capture)]
              (let [address (juxt (juxt :fn-id :scope-path) :target-path)]
                (when (not-any? #(or (rows (:id %)) (origins (address %))) (:rows proposal))
                  (when-let [trial (install-at-activation plan context proposal)]
                    [trial scope]))))))))))


(defn- command-label
  [owner prefix row]
  (let [via (into prefix (:scope-path row))
        key (if (:public-name row) :public-root :public-reader)]
    (cond-> (assoc (dissoc row :author-id :author-label :org-id)
                   :fn-id owner :scope-path via :id (migration/derived-id key owner via (:target-path row)))
      (:projection-path row) (update :projection-scope-path #(into prefix %)))))


(defn- rotation-choices
  [context source record field scope labels reads]
  (let [{writer :id owner :ref-fn-id} source
        graph (:graph context)
        selected (filter :keys reads)
        uri (ids/fn-id "web.ring-adapter" :ring-uri)
        {branches true direct false}
        (group-by #(and (= :default (get-in % [:reader :name])) (not= uri (get-in % [:reader :fn-id]))) selected)
        request-key (:slot-id (first (surface/public-free-entries owner graph)))
        generated (forwarded-dictionary-projections context writer owner field direct)
        address (juxt :scope-path :target-path)
        occupied (set (map address (:rows generated)))
        ;; The body reader forwards three physical request aliases. Its
        ;; common input also needs a selection when called by the method.
        [[via path :as body] & extra]
        (remove occupied (map address (filter #(= "request" (get-in context [:stored-fields (first (:target-path %)) :name])) labels)))]
    (when (and generated body (empty? extra)
               (= (ids/fn-id "app.secrets" :_rotate-secret-body-value) (frame-at context owner via))
               (= "request" (get-in context [:stored-fields (first path) :name]))
               (= #{:request :default} (set (map (comp :name :reader) direct)))
               (some #(= [:request request-key] (:keys %)) direct)
               (every? #(= :absent (get-in % [:fallback :kind])) selected)
               (routes/branch-state-keys? graph)
               (every? #(routes/branch-state-default? graph (:reader %)) branches))
      (let [choice (ordered-lookup owner field body [:request request-key]
                                   {:expression-kind "value" :value-present true :value nil})]
        (installed-route context source scope record (update generated :rows into choice) [])))))


(defn- usage-choice
  [{:keys [rows list-uses] :as context} writer owner {:keys [reader fallback] order :keys}]
  (let [{:keys [fn-id uses slot-id]} reader
        predicate (ids/fn-id "web.crud" :_ref-owner-eq?)
        where (ids/fn-id "web.crud" :_ref-owner-where)
        predicate? (= predicate fn-id)
        [via] (scoped/replay-address list-uses [(subvec uses 1) []])
        physical (if predicate?
                   (reader-address context writer owner reader)
                   (when (= (ids/fn-id "core.collections" :assoc-empty) (frame-at context owner via))
                     [via [(ids/slot-id (ids/fn-id "core.collections" :assoc) :value)]]))
        {:keys [address steps] :as trace} (when physical (forwarding-path context owner physical))
        [[site id]] steps
        source (read-fallback context writer owner fallback)]
    (when (and (= writer (first uses)) (#{predicate where} fn-id)
               (= slot-id (ids/slot-id fn-id :target-fn-id))
               (= order (if predicate? [slot-id :target-fn-id] [:target-fn-id slot-id]))
               physical (= physical site) (not (:writer trace))
               (= [(ids/slot-id predicate :target-fn-id)] (second address))
               (= (ids/fn-id "app.secrets" :_delete-secret-usages) (frame-at context owner (first address)))
               (= :writer (:kind fallback))
               (= (first address) (:projection-scope-path source))
               (= [(ids/slot-id (ids/fn-id "app.secrets" :find-fn-usages) :fn-id)] (:projection-path source))
               (or (not predicate?) (callback-map/installed-usage-reader? (rows id))))
      {:site (if predicate? site address) :relay (when predicate? id)
       :order order :source source :steps steps :root address})))


(defn- usage-choices
  "The where constructor and the equality predicate have different physical keys.
   Keep the shared lookup for where and split only disjoint predicate reads."
  [context writer owner field reads]
  (let [choices (mapv (partial usage-choice context writer owner) reads)
        {predicates true queries false} (group-by (comp boolean :relay) choices)
        sites (set (map :site predicates))
        shared (distinct (map #(dissoc % :steps) queries))]
    (when (and (every? some? choices) (seq predicates) (= 1 (count shared))
               (= 1 (count (set (map (juxt :root :source) choices))))
               (= (count predicates) (count sites))
               (not-any? (comp sites first) (mapcat :steps queries)))
      (reduce (fn [generated {:keys [site relay order source]}]
                (let [rows (ordered-lookup owner field site order source)]
                  (cond-> (update generated :rows into rows)
                    relay (assoc-in [:forwarded (:id (first rows))] relay))))
              {:rows []} (concat shared predicates)))))


(defn- deletion-choices
  [{:keys [graph stored-fields] :as context} {writer :id owner :ref-fn-id :as source} record field scope labels reads]
  (let [uri (ids/fn-id "web.ring-adapter" :ring-uri)
        {targets true others false} (group-by #(= :target-fn-id (get-in % [:reader :name])) (filter :keys reads))
        {branches true direct false}
        (group-by #(and (= :default (get-in % [:reader :name])) (not= uri (get-in % [:reader :fn-id]))) others)
        ring (forwarded-dictionary-projections context writer owner field direct)
        usage (usage-choices context writer owner field targets)
        address (juxt :scope-path :target-path)
        occupied (set (map address (:rows ring)))
        defaults (remove occupied (map address (filter #(= "default" (get-in stored-fields [(first (:target-path %)) :name])) labels)))
        branch-keys (set (map :keys branches))]
    (when (and ring usage (= #{:request :default} (set (map (comp :name :reader) direct)))
               (every? #(= :absent (get-in % [:fallback :kind])) others)
               (routes/branch-state-keys? graph)
               (every? #(routes/branch-state-default? graph (:reader %)) branches)
               (= #{(ids/fn-id "app.secrets" :_delete-secret-apply-do-storage-cleanup)
                    (ids/fn-id "app.secrets" :_delete-secret-apply-do-vault-cleanup)}
                  (set (map #(frame-at context owner (first %)) defaults)))
               (= 2 (count defaults)) (= 1 (count branch-keys))
               (every? #(= [:default (first (second %))] (first branch-keys)) defaults))
      (let [fallback {:expression-kind "value" :value-present true :value nil}
            extra (mapcat #(ordered-lookup owner field % (first branch-keys) fallback) defaults)]
        (installed-route context source scope record (update (merge-with into ring usage) :rows into extra) [])))))


(defn- secret-readers
  [{:keys [graph functions installed-history]} source cuts parameters]
  (let [owner (:fn-id source)
        type-id (get-in graph [:slot-map handler :type-fn-id])
        observe (fn [g]
                  (let [entry (original-handler-entry g owner source)
                        abi (when entry (routes/callable-writer g owner entry))]
                    (when (and (= source (:row abi)) (= parameters (:parameters abi)))
                      (let [abi (assoc abi ::routes/cleanup? true)]
                        [abi (observed g owner entry abi #{})]))))
        [abi absent :as current] (observe graph)]
    (when (and (seq absent) (every? #(= current (observe (with-callable-bodies ((:graph installed-history) %) [(functions type-id)]))) cuts))
      (map-reads graph owner (original-handler-entry graph owner source) abi absent))))


(defn replay-secret-route
  "Reuse the installed command's public fields for direct calls and
   select request keys only inside its mounted callback."
  [{:keys [target projected root installed original] :as ctx} plan
   {install-rows :install :keys [trusted family resolve-plan analyze]} operation]
  (let [delete? (= operation :delete)
        method (ids/fn-id "app.routes" (if delete? :api-secret-delete :api-secret-rotate-value))
        owner (ids/fn-id "app.secrets" (if delete? :delete-secret-handler :rotate-secret-handler))
        command (ids/fn-id "app.secrets" (if delete? :_delete-secret-data :_rotate-secret-data))
        parameters (cond-> [:request :default] delete? (conj :target-fn-id))
        expected (into #{:storage-query :limit} parameters)
        choices (if delete? deletion-choices rotation-choices)
        [edge & more] (get-in target [:bindings owner])
        ports (filter :public-root (get-in target [:bindings command]))
        names (set (keep :public-name ports))
        [issue & others] (filter #(and (= :cross-reference-input (:code %))
                                       (= method (get-in target [:by-id (:id %) :fn-id]))) (:exceptions plan))]
    (or
      (when (and issue (empty? others) (empty? more) (= command (:ref-fn-id edge))
                 (= (set (map name expected)) names)
                 (every? #(and (original %) (migration/same-edn? (original %) (installed %))) [method owner]))
        (let [{:keys [source-rows callers graph] :as context} (installed-context ctx trusted)
              source (get source-rows (:id issue))
              stamp (when source (installed-use context (:id source)))
              events (mapv #(revisions/single-root-event root (projected (:id %))) ports)
              active (first events)
              [scope & extra] (when source (route-reference-scopes context method))
              nodes (family method)]
          (when (and stamp (= owner (:ref-fn-id source)) (= handler (:slot-id source))
                     (= #{method} (callers owner)) scope (empty? extra) nodes
                     (every? (:reader-isolated? (:installed-history context)) (filter (:fn-map graph) nodes))
                     (every? some? events) (:change-revision active)
                     (apply = (map (juxt :change-id :change-revision :created-at) events))
                     (installed-scope? context scope stamp active))
            (let [cuts (subseq (revisions/closure-cuts ctx nodes) >= (:created-at active))
                  reads (when (= (:created-at active) (first cuts)) (secret-readers context source cuts parameters))
                  {:keys [field record additions]} (private-input owner (:id source))
                  labels (mapv (partial command-label owner [(:id edge)]) ports)
                  raw (when reads (choices context source record field scope labels reads))
                  proposal (when raw (share-public-addresses (assoc raw :source source :relocated {} :borrowed []
                                                                    :activation active :stamp stamp :additions additions) labels))]
              (when-let [mounted-plan (when proposal (install-at-activation plan context proposal))]
                (let [prefix (conj scope (:id source) (:id edge))
                      rows (mapv (partial command-label method prefix)
                                 (filter #(contains? #{"limit" "storage-query"} (get-in target [:fields (first (:target-path %)) :name])) ports))
                      result (install-rows target mounted-plan [{:owner method :routes rows :events [active]
                                                                 :adapter-stamps (zipmap (map :id rows) (repeat active))}] [])
                      after (:target (resolve-plan result))
                      layout (fn [id expected]
                               (let [a (analyze after id)
                                     fields (get-in a [:public-input :root :fields])]
                                 (and (= :checked (:status a)) (= (count fields) (count expected))
                                      (= expected (set (map :name fields)))
                                      (= (cond-> #{:storage-query}
                                           (and delete? (= owner id)) (conj :target-fn-id))
                                         (set (map :name (filter :required fields)))))))]
                  (when (and after (layout owner expected)
                             (layout method #{:limit :storage-query})) result)))))))
      plan)))


(def ^:private delete-owner (ids/fn-id "web.crud" :delete-entity-handler))
(def ^:private delete-default (ids/slot-id (ids/fn-id "core.collections" :get) :default))


(defn- delete-item-event
  [{:keys [branch original-items item-history projected rows list-uses]} id]
  (let [item (original-items id)
        event (revisions/single-root-event branch (item-history id))
        version (revisions/single-root-event branch (projected id))
        stamp (juxt :id :change-id :change-revision :branch-id :created-at :deleted-at :author-id :author-label)
        edge (:binding-id item)]
    (when (and item event version (uuid? edge) (uuid? (:ref-fn-id item))
               (= [edge id] (get-in list-uses [id :path]))
               (= (:change-revision event) (get-in list-uses [id :revision]))
               (= id (:item-id event) (:input-binding-id version) (:id (rows id)))
               (= edge (:binding-id event))
               (= (:position item) (:position event))
               (= (stamp event) (stamp version))
               (= (:ref-fn-id item) (:ref-fn-id event) (:ref-fn-id version) (:ref-fn-id (rows id)))
               (= (:fn-id version) (:fn-id (rows id)) (:ref-fn-id (rows edge))))
      event)))


(defn- delete-reader-site
  [{:keys [list-uses] :as context} writer {:keys [fn-id uses slot-id] :as reader}]
  (or (reader-address context writer delete-owner reader)
      (let [[via] (scoped/replay-address list-uses [(subvec uses 1) []])]
        (when (and (= writer (first uses))
                   (#{(ids/fn-id "web.crud" :_ref-owner-where) (ids/fn-id "web.crud" :_resolver-owner-where)} fn-id)
                   (= slot-id (ids/slot-id fn-id :target-fn-id))
                   (= (ids/fn-id "core.collections" :assoc-empty) (frame-at context delete-owner via)))
          [via [(ids/slot-id (ids/fn-id "core.collections" :assoc) :value)]]))))


(defn- delete-selection
  "Keep the original lookup order. Move a lookup through a relay only
   before equivalent readers converge, preserving the local fallback."
  [context writer {:keys [reader fallback] order :keys}]
  (when-let [at (delete-reader-site context writer reader)]
    (let [[[prefix row] & extra] (local-writers context delete-owner at)
          original (dictionary-fallback context writer delete-owner at fallback)
          {:keys [steps address] :as trace} (forwarding-path context delete-owner at)
          [last-site] (peek steps)
          coalesce (ids/fn-id "core.logic" :coalesce)
          narrowed? (= coalesce (:ref-fn-id row))
          [[scope path :as site] relay] (cond
                                          narrowed? [[(conj (first at) (:id row)) [(ids/slot-id coalesce :value)]] nil]
                                          (or (= :target-fn-id (:name reader))
                                              (and (= :parsed (:name reader)) (= order (second last-site)))) (peek steps)
                                          :else [at (:id row)])
          [[base stored] & more] (when site (local-writers context delete-owner site))
          default? (= [delete-default :default] order)
          replacement (cond
                        default? {:expression-kind "projection" :value-present false
                                  :projection-scope-path [(first scope)] :projection-path [delete-default]}
                        (or narrowed? (= (ids/fn-id "web.crud" :_delete-apply) (:fn-id stored)))
                        (when-let [source (callback-map/forwarding-source stored)]
                          (assoc original :projection-scope-path base :projection-path source))
                        :else original)]
      (when (and site (seq scope) (= 1 (count path)) original replacement
                 (empty? extra) (empty? more) (or narrowed? (= relay (:id stored)))
                 (cond
                   default? (and (= :absent (:kind fallback))
                                 (= (ids/fn-id "web.crud" :process-delete-entity) (frame-at context delete-owner [(first scope)]))
                                 (or (nil? row) (callback-map/branch-fallback-matches? (:rows context) prefix row original)))
                   narrowed? (and (= (ids/fn-id "storage.versioned" :_rv-mapped-rows) (:fn-id row))
                                  (= order [(:slot-id reader)])
                                  (= (:binding-id fallback) (:writer (forwarding-path context delete-owner site))))
                   (= :absent (:kind fallback)) (and trace (nil? (:writer trace)))
                   :else (and trace (= (:binding-id fallback) (:writer trace))
                              (= address ((juxt :projection-scope-path :projection-path) original)))))
        {:site site :forwarded (:id stored) :order order :fallback replacement}))))


(defn- delete-label
  [owner [scope path] label source]
  (let [kind (if source :public-reader :public-root)]
    (cond-> {:id (migration/derived-id kind owner scope path)
             :fn-id owner :scope-path scope :target-path path :value-present false :public-root true}
      source (assoc :expression-kind "projection" :projection-scope-path (first source) :projection-path (second source))
      (not source) (assoc :public-name (name label)))))


(defn- delete-request
  [{:keys [stored-fields] :as context} writer requests]
  (let [field (ids/slot-id (ids/fn-id "web.crud" :extract-entity-params) :request)
        original (:source-slot-id (stored-fields field))
        traces (map #(forwarding-path context delete-owner (delete-reader-site context writer (:reader %))) requests)
        [address & others] (distinct (map :address traces))]
    (when (and (seq requests) (uuid? original) (empty? others) (= [field] (second address))
               (= "request" (:name (stored-fields field)) (:name (stored-fields original)))
               (= (:type-fn-id (stored-fields field)) (:type-fn-id (stored-fields original)))
               (true? (:required (stored-fields field)))
               (some #(= [:request original] (:keys %)) requests)
               (every? #(= [:request (get-in % [:reader :slot-id])] (:keys %)) requests))
      {:site address :order [:request original] :fallback {:expression-kind "value" :value-present true :value nil}})))


(defn- delete-proposal
  [context {writer :id :as source} scope birth activation reads]
  (let [{:keys [field record additions]} (private-input delete-owner writer)
        choices (filter :keys reads)
        groups (group-by (comp :name :reader) choices)
        request (delete-request context writer (:request groups))
        selections (conj (vec (distinct (map #(delete-selection context writer %) choices))) request)
        storage (sort (map :site (filter #(= :storage-query (first (:order %))) selections)))
        defaults (set (map #(ffirst (:site %)) (filter #(= :default (peek (:order %))) selections)))
        process [(first defaults)]
        fixed (fixed-projections context writer delete-owner reads)]
    (when (and request (seq storage) (= 1 (count defaults)) (seq fixed)
               (every? some? selections) (= (count selections) (count (set (map :site selections))))
               (every? #(= [:storage-query (get-in % [:reader :slot-id])] (:keys %)) (:storage-query groups))
               (= (count storage) (count (:storage-query groups))))
      (let [parts (for [{:keys [site forwarded order fallback]} selections
                        :let [rows (ordered-lookup delete-owner field site order fallback)]]
                    {:rows rows :forwarded (if forwarded {(:id (first rows)) forwarded} {})})
            generated (apply merge-with into parts)
            labels (into [(delete-label delete-owner [process [delete-default]] :default nil)
                          (delete-label delete-owner (:site request) :request nil)
                          (delete-label delete-owner (first storage) :storage-query nil)]
                         (map #(delete-label delete-owner % :storage-query (first storage))) (rest storage))]
        (when-let [route (installed-route context source scope record generated fixed)]
          (when-let [shared (share-public-addresses
                              (assoc route :source source :relocated {} :borrowed [] :stamp birth
                                     :activation activation :additions additions) labels)]
            (pack-form-readers shared)))))))


(defn- delete-activation
  [context reads]
  (let [paths (into #{} (mapcat :uses) (mapcat (juxt :reader :fallback) reads))
        stamp-context (reduce (fn [ctx id]
                                (if-let [event (delete-item-event context id)]
                                  (assoc-in ctx [:list-uses id :reader-event] event)
                                  ctx)) context paths)]
    (installed-read-stamp stamp-context reads)))


(defn install-delete
  "Recover the delete callback at the first complete reader revision. Later
   literal edits keep their own history and cannot change the call graph."
  [{:keys [origins] :as ctx} plan trusted {caller :fn-id id :id :as source} nodes]
  (when-let [{:keys [graph installed-history callers rows] :as context} (installed-context ctx trusted)]
    (let [[scope & extra] (route-reference-scopes context caller)
          birth (installed-use context id)]
      (when (and birth scope (empty? extra) (= #{caller} (callers delete-owner))
                 (= id (origins [[caller []] [handler]]))
                 (= [caller delete-owner] [(ids/fn-id "app.routes" :entity-delete) (:ref-fn-id source)])
                 (= [:storage-query :request] (published-parameters (get-in context [:functions delete-owner])))
                 (every? (:reader-isolated? installed-history) (filter (:fn-map graph) nodes)))
        (let [{:keys [reads]} (editor-query-model graph source [:storage-query :request])
              activation (when (seq reads) (delete-activation context reads))
              captured (routes/captured-readers graph caller :default)
              defaults (keep #(when (= [delete-default :default] (:keys %)) (:reader %)) reads)]
          (when (and activation (installed-scope? context scope birth activation)
                     (seq captured) (= (set captured) (set defaults))
                     (every? #(or (not (pos? (compare (:created-at %) (:created-at activation))))
                                  (and (:binding-id %) (nil? (:deleted-at %)) (nil? (:ref-fn-id %))
                                       (or (:value-present %) (and (:item-id %) (some? (:value %))))))
                             (revisions/closure-events ctx nodes)))
            (when-let [proposal (delete-proposal context source scope birth activation reads)]
              (when (not-any? #(or (rows (:id %)) (origins [[(:fn-id %) (:scope-path %)] (:target-path %)])) (:rows proposal))
                (when-let [trial (install-at-activation plan context proposal)]
                  [trial activation (delete-label caller [(into (conj scope id) (:scope-path (first (:direct-relays proposal))))
                                                          [delete-default]] :default nil)])))))))))


(defn- gallery-default
  "The installed gallery already forwards the archived nil default.
   Its enclosing selector covers the same physical key at all 24 sites."
  [context writer owner {:keys [reader fallback] field-keys :keys}]
  (let [field (ids/slot-id (ids/fn-id "core.collections" :get) :default)]
    (when (and (= [field :default] field-keys) (= :absent (:kind fallback)))
      (let [address (reader-address context writer owner reader)
            [[prefix row] [_ old] & extra] (when address (local-writers context owner address))]
        (when (and old (empty? extra)
                   (= (ids/fn-id "app.editor" :_anon-24960ac77e7ca3c7) (:fn-id row))
                   (= [field] (:target-path row) (:target-path old))
                   (= [(ids/fn-id "app.lookups" :fn-ns-path) "value" true nil]
                      (mapv old [:fn-id :expression-kind :value-present :value]))
                   (callback-map/exact-projection-fallback? [] [field] row)
                   (= (:id row) (migration/derived-id :forwarded-lookup-default (:fn-id row) (:scope-path row) field (:id old))))
          {:address [prefix [field]] :id (:id row)})))))


(defn- preview-layout
  [context {:keys [ref-fn-id id] :as writer} scope activation labels prepared]
  (let [owner ref-fn-id
        {:keys [field record additions]} (private-input owner id)
        hidden (partial gallery-default context id owner)
        gallery (keep hidden (:remaining prepared))
        events (mapv #(revisions/single-root-event (:branch context) (get-in context [:projected (:id %)])) gallery)
        start (last (sort-by :created-at (conj events activation)))
        reads (remove hidden (:remaining prepared))
        titles (map #(preview-selection owner field (:address %) (:keys %) (:fallback %) (:projection %)) (:titles prepared))
        selections (fn [protected address claims]
                     (or (preview-group context owner field protected address claims)
                         (query-selections context owner field protected address claims)))
        dictionary (forwarded-dictionary-projections context id owner field reads selections)
        sites (:request-sites dictionary)
        address (juxt :scope-path :target-path)
        relays (filter #(sites (address %)) labels)
        requests (mapcat #(ordered-lookup owner field (address %) [:request (first (:target-path %))]
                                          {:expression-kind "value" :value-present true :value nil}) relays)
        fixed (fixed-projections context id owner reads)]
    (when (and (= 24 (count gallery)) (apply = (map :address gallery))
               (every? #(and % (= (:change-id activation) (:change-id %))
                             (= (:change-revision activation) (:change-revision %))) events)
               (some #(and (= (:address (first gallery)) (address %)) (= selector (:ref-fn-id %))) (:rows dictionary))
               (= 3 (count titles)) (= 20 (count sites) (count relays))
               (= (count (:request-parts dictionary)) (count (:query-edges dictionary)))
               (some? fixed))
      (when-let [route (installed-route context writer scope record
                                        (apply merge-with into (update dictionary :rows into requests) titles) fixed)]
        (let [proposal (share-public-addresses
                         (assoc route :source writer :activation start :additions additions :relocated {}) labels)]
          (when (empty? (:direct-relays proposal)) proposal))))))


(defn install-preview
  "Verify the installed callback against the staged query and gallery writers."
  [{:keys [origins timeline] :as ctx} plan trusted writer labels html capture]
  (when-let [{:keys [graph functions callers] :as base} (installed-context ctx trusted)]
    (let [{caller :fn-id owner :ref-fn-id id :id} writer
          [scope & others] (route-reference-scopes base caller)
          birth (installed-use base id)
          entry (original-handler-entry graph caller writer)
          abi (original-handler-abi graph caller writer)]
      (when (and birth scope (empty? others) (= #{caller} (callers owner))
                 (= id (origins [[caller []] [handler]])) (= writer (:row abi))
                 (= [:storage-query :request] (:parameters abi) (published-parameters (functions owner)))
                 (every? (:reader-isolated? @timeline) [caller owner]))
        (when-let [{:keys [stamp] :as proof}
                   (query-key/prepare (assoc base ::query-key/reuse? true) plan (fn [c row] (installed-use c (:id row))))]
          (let [absent (observed graph caller entry abi #{})
                reads (map-reads graph caller entry abi absent)]
            (when (and (seq reads) (= (count absent) (count reads)) (every? #(= 1 (count %)) (vals absent))
                       (installed-scope? base scope birth stamp))
              (let [prepared (html base id reads)
                    context (query-view (update base :list-uses merge (:uses prepared)) proof)]
                (when-let [proposal (some-> (preview-layout context writer scope stamp labels prepared) capture)]
                  (when-let [trial (install-at-activation plan context proposal)]
                    [trial proposal]))))))))))


(defn- mcp-selection
  [{:keys [rows] :as context} owner field protected trace?
   {:keys [steps address physical fallback logical-fallback] ks :keys}]
  (let [[[at id] [next-address] & more] steps
        row (rows id)
        [via path :as source] (or next-address address)
        local (local-default context (frame-at context owner via) path)]
    (when (and (= at physical) (not (protected at)) (empty? more)
               (if trace?
                 (and (nil? next-address) (callback-map/generated-forwarding? row)
                      (= [:storage-query (first (second address))] ks)
                      (= {:expression-kind "value" :value-present true :value nil} fallback))
                 (and (= [(first ks)] (second at)) (= "projection" (:expression-kind fallback))
                      (or (callback-map/ordinary-lexical-reader? rows row)
                          (callback-map/branch-command-reader? row)
                          (callback-map/branch-reader? row))
                      (or (= logical-fallback (existing-origin context owner source))
                          (and local (callback-map/branch-reader? row)
                               (= logical-fallback (existing-origin context owner [via local])))))))
      (preview-selection owner field physical ks
                         (if trace? fallback (assoc fallback :projection-scope-path via :projection-path path)) id))))


(defn- mcp-layout
  [context {owner :ref-fn-id id :id :as writer} scope reads activation]
  (let [{:keys [field record additions]} (private-input owner id)
        trace? (fn [[via]] (= (ids/fn-id "app.mcp" :_mcp-exec-trace-rows) (frame-at context owner via)))
        selections (fn [protected address claims]
                     (let [trace (trace? address)
                           parts (map (partial mcp-selection context owner field protected trace) claims)]
                       (when (and (or (not trace) (= 8 (count claims))) (every? some? parts))
                         (apply merge-with into parts))))
        generated (forwarded-dictionary-projections context id owner field reads selections trace?)
        fixed (fixed-projections context id owner reads)]
    (when (and generated fixed)
      (when-let [route (installed-route context writer scope record generated fixed)]
        (assoc route :source writer :activation activation :additions additions
               :relocated {} :borrowed [])))))


(defn install-mcp
  "Keep storage query selectors inside each execution so all trace paths
   share the same request program."
  [{:keys [origins] :as ctx} plan trusted writer prepare direct capture]
  (when-let [{:keys [graph functions callers] :as base} (installed-context ctx trusted)]
    (let [{caller :fn-id owner :ref-fn-id id :id} writer
          [scope & others] (route-reference-scopes base caller)
          birth (installed-use base id)
          entry (original-handler-entry graph caller writer)
          abi (original-handler-abi graph caller writer)]
      (when (and birth scope (empty? others) (= #{caller} (callers owner))
                 (= id (origins [[caller []] [handler]])) (= writer (:row abi))
                 (= [:request :storage-query] (:parameters abi) (published-parameters (functions owner))))
        (let [absent (observed graph caller entry abi #{})
              reads (map-reads graph caller entry abi absent)]
          (when (and (seq reads) (= (count absent) (count reads)) (every? #(= 1 (count %)) (vals absent)))
            (let [[context stamp] (prepare base reads)]
              (when (and stamp (installed-scope? context scope birth stamp))
                (when-let [raw (mcp-layout context writer scope reads stamp)]
                  (let [{:keys [labels branch]} (direct raw)
                        shared (share-public-addresses raw labels)]
                    (when (= 50 (count (:direct-relays shared)))
                      (when-let [proposal (some-> shared pack-form-readers capture (assoc :branch branch))]
                        (when-let [trial (install-at-activation plan context proposal)]
                          [trial proposal])))))))))))))
