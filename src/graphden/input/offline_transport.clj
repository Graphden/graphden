(ns graphden.input.offline-transport
  "Recover archived lexical values in the response encoder and cache predicate."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-header-paths :as headers]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-inputs :as public]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private encoder (ids/fn-id "web.http" :encode-response))
(def ^:private process-response (ids/fn-id "web.http" :process-response))
(def ^:private wrapper (ids/fn-id "web.http" :encode-stringify-wrap))
(def ^:private fresh (ids/fn-id "web.http" :_fresh-response))
(def ^:private immutable (ids/fn-id "web.http" :_fresh-immutable?))
(def ^:private response-headers (ids/fn-id "web.http" :_response-headers))
(def ^:private response-slot (ids/slot-id response-headers :response))
(def ^:private value-slot (ids/slot-id (ids/fn-id "core.logic" :const) :value))


(def ^:private encoder-declarations
  {encoder {:value [:_enc-final 1] :brotli-quality [:literal 2]
            :compressible-pattern [:literal 2] :min-encode-size [:literal 2]}
   process-response {:unencoded-response [:_resp-connection-closed 18]}
   wrapper {:response [:_call-base-handler 1] :request [:supplied 6]}})


(def ^:private cache-declarations
  {immutable {:response [:_fresh-response 1]}})


(def ^:private store (ids/fn-id "web.http" :_fresh-with-maybe-store))
(def ^:private maybe-store (ids/fn-id "web.http" :_response-cache-maybe-store))
(def ^:private cache-key (ids/fn-id "web.http" :_response-cache-key))
(def ^:private store-request (ids/slot-id (ids/fn-id "web.http" :_call-base-handler) :request))
(def ^:private store-declarations {store {:when? [:_fresh-immutable? 1]}})


(def ^:private cache-wrap (ids/fn-id "web.http" :response-cache-wrap))
(def ^:private call-handler (ids/fn-id "web.http" :_call-base-handler))
(def ^:private call-handler-slot (ids/slot-id call-handler :base-handler))
(def ^:private handler-slot (ids/slot-id cache-wrap :base-handler))
(def ^:private wrap-declarations {cache-wrap {:request [:supplied 24]}})


(defn- observations
  [graph owner writers]
  (let [entries (surface/surface-entries owner graph)
        names (:accepted (surface/surface-names owner graph))
        markers (zipmap (sort names) (repeatedly #(Object.)))
        trace #(routes/forwarding-origin-index graph owner (surface/translate-arguments entries %))
        omitted (trace {})
        supplied (trace markers)
        selected (fn [index {:keys [id field]}]
                   (into #{} (keep (fn [{:keys [origin reader]}]
                                     (when (if (#{:request :base-handler} field)
                                             (and (= :supplied (:kind origin))
                                                  (identical? (markers field) (:value origin)))
                                             (and (= id (:binding-id origin)) (empty? (:uses origin))))
                                       reader))) (:reads index)))
        reads (fn [{:keys [field] :as writer}]
                (let [sites (selected supplied writer)
                      before (if (#{:request :base-handler} field)
                               (into #{} (keep #(when (and (= :absent (get-in % [:origin :kind]))
                                                           (sites (:reader %))) (:reader %))) (:reads omitted))
                               (selected omitted writer))]
                  (when (and (= sites before) (seq sites)
                             (every? #(and (empty? (:callbacks %)) (nil? (:item-id %))) sites))
                    sites)))]
    (when (and (:complete? omitted) (:complete? supplied))
      (into {} (map (fn [writer] [(:id writer) (reads writer)])) writers))))


(defn- stable-readers
  [{:keys [graph] :as history} owner writers]
  (let [birth (get-in history [:births owner])
        at (fn [cut]
             (let [original (graph cut)]
               (when (every? (fn [{:keys [fn-id slot-id id]}]
                               (= id (get-in original [:binding-by-fn-slot [fn-id slot-id] :id]))) writers)
                 (observations original owner writers))))
        sites (at (:latest history))]
    (when (and birth sites (every? some? (vals sites))
               (every? #(= sites (at %)) (subseq (:cuts history) >= birth < (:latest history))))
      sites)))


(defn- destination
  "A migrated intermediate may already forward this exact reader. Supply
   that projection's source once instead of shadowing its destination."
  [{:keys [uses emitted by-owner]} {:keys [fn-id slot-id] :as reader}]
  (let [[scope path :as direct] (scoped/replay-address uses [(:uses reader) [slot-id]])]
    (when (and (seq scope) (= fn-id (:ref-fn-id (emitted (peek scope)))))
      (or (some (fn [i]
                  (let [owner (:ref-fn-id (emitted (scope i)))
                        suffix (subvec scope (inc i))
                        [row & more] (filter #(= [suffix path] ((juxt :scope-path :target-path) %))
                                             (by-owner owner))]
                    (when (and row (empty? more) (= "projection" (:expression-kind row))
                               (= [] (:projection-scope-path row)) (= 1 (count (:projection-path row))))
                      [(subvec scope 0 (inc i)) (:projection-path row)])))
                (range (dec (count scope))))
          direct))))


(defn- claim
  [{:keys [members fields] :as context} {:keys [id fn-id slot-id field stamp]} readers]
  (let [input (migration/derived-id :input-type fn-id)
        current (members input)
        paths (set (for [reader readers
                         :let [[scope :as direct] (destination context reader)]]
                     (if (and (= cache-wrap fn-id)
                              (= store (get-in context [:emitted (first scope) :ref-fn-id])))
                       [[(first scope)] [store-request]]
                       direct)))]
    (when (and (seq paths) (not (contains? paths nil))
               (or (not= cache-wrap fn-id) (= 9 (count paths)))
               (not-any? #(= (name field) (:name (fields (:slot-id %)))) current))
      {:owner fn-id :writer id :stamp stamp :name (name field)
       :position (inc (reduce max -1 (keep :position current)))
       :member {:id (ids/fn-slot-id input slot-id) :fn-id input :slot-id slot-id}
       :reads (mapv (fn [[scope path]]
                      {:id (migration/derived-id :archived-transport-reader id scope path)
                       :fn-id fn-id :scope-path scope :target-path path :expression-kind "projection"
                       :projection-scope-path [] :projection-path [slot-id] :value-present false})
                    (sort paths))})))


(defn- move-result
  "The inherited const has one physical argument. Keep the original value
   reference and its version IDs when correcting the same-frame address."
  [plan {:keys [id fn-id slot-id stamp]}]
  (let [before [[fn-id []] [slot-id]]
        after [[fn-id []] [value-slot]]
        origins (get-in plan [:mapping :binding-origins])
        move (fn [key rows] (mapv #(cond-> % (= id (key %)) (assoc :target-path [value-slot])) rows))
        [version & more] (filter #(= id (:input-binding-id %)) (get-in plan [:additions :input-binding-version]))]
    (when (and (= id (get origins before)) (not (contains? origins after))
               (not-any? #(= [fn-id [] [value-slot]] ((juxt :fn-id :scope-path :target-path) %))
                         (get-in plan [:additions :input-binding]))
               (= (:id stamp) (:id version)) (empty? more) (= [slot-id] (:target-path version)))
      (-> plan
          (update-in [:additions :input-binding] (partial move :id))
          (update-in [:additions :input-binding-version] (partial move :input-binding-id))
          (update-in [:mapping :binding-origins] #(-> % (dissoc before) (assoc after id)))
          (update :exceptions #(filterv (fn [issue] (not= [:cross-reference-input id] ((juxt :code :id) issue))) %))))))


(defn- supplied-reads
  "An implicit input has no binding of its own. Prove the same supplied
   and omitted reads on each archived cut of its owner."
  [{:keys [graph latest cuts births]} uses owner field expected]
  (let [read-at (fn [cut] (field (observations (graph cut) owner [{:field field :id field}])))
        readers (read-at latest)]
    (when (and (births owner) (= expected (count readers))
               (every? #(= readers (read-at %)) (subseq cuts >= (births owner) < latest)))
      (into #{} (map #(scoped/replay-address uses [(:uses %) [(:slot-id %)]])) readers))))


(defn- encoder-handler
  "The response initializer is the only consumer of the public handler.
   Keep the handler at its original physical slot across the inherited call."
  [{:keys [uses] :as context} history writers]
  (let [{:keys [id stamp]} (some #(when (= :response (:field %)) %) writers)
        paths #{[[id] [call-handler-slot]]}
        reader {:uses [id] :slot-id call-handler-slot :fn-id call-handler}
        port {:id id :fn-id wrapper :field :base-handler :slot-id call-handler-slot :stamp stamp}]
    (when (and (= paths (supplied-reads history uses wrapper :base-handler 1))
               (= paths (supplied-reads history uses fresh :base-handler 1)))
      (when-let [claimed (claim context port [reader])]
        {:claim (dissoc claimed :writer)
         :verified (assoc port :readers paths)}))))


(defn- archived-request?
  "Match only the implicit projections emitted from the cache-key writer.
   Unrelated rows, versions or explicit overrides cannot be superseded."
  [{:keys [graph stamps by-owner]} plan key-row addresses]
  (let [writer (some #(when (= (:id key-row) (:id %)) %) (get-in graph [:bindings-by-fn store]))
        stamp (ordinary/archived-writer-stamp stamps writer)
        expected (when stamp
                   (:additions (scoped/shared-writer {} (constantly nil) writer
                                                     {:public (mapv #(hash-map :address % :source store-request) addresses)}
                                                     nil 0 [stamp])))
        rows (filterv #(= [store-request] (:projection-path %)) (by-owner store))
        ids (set (map :id rows))
        versions (filter #(ids (:input-binding-id %)) (get-in plan [:additions :input-binding-version]))]
    (and stamp (= cache-key (:ref-fn-id writer)) (= (:id key-row) (:id writer))
         (= 16 (count addresses) (count rows) (count ids) (count versions))
         (= (set rows) (set (:input-binding expected)))
         (= (set versions) (set (:input-binding-version expected)))
         (not-any? (fn [[scope path]] (contains? (get-in plan [:mapping :binding-origins]) [[store scope] path])) addresses))))


(defn- relay-request
  "Feed the two invocations of the inherited encoder independently. Each
   replaces exactly its six implicit reads. Preserve all four key reads."
  [{:keys [by-owner] :as context} plan history writer]
  (let [one (fn [owner target]
              (let [[edge & more] (filter #(= target (:ref-fn-id %)) (by-owner owner))]
                (when (and edge (empty? more) (empty? (:scope-path edge))) edge)))
        key-row (one store cache-key)
        value (one store fresh)
        response (one immutable fresh)
        scopes [[(:id value)] [(:id writer) (:id response)]]
        paths (supplied-reads history (:uses context) store :request 16)
        inherited (filter #(and (= "projection" (:expression-kind %))
                                (= [] (:projection-scope-path %))
                                (= "request" (get-in context [:fields (first (:projection-path %)) :name])))
                          (by-owner wrapper))
        [request & more] (distinct (map :projection-path inherited))
        targets (set (for [scope scopes row inherited]
                       [(into scope (:scope-path row)) (:target-path row)]))
        carried (filter #(targets [(:scope-path %) (:target-path %)]) (by-owner store))
        removed (set (map :id carried))
        remaining (remove targets paths)]
    (when (and key-row value response (= 6 (count inherited)) (= 1 (count request)) (empty? more)
               (= 12 (count targets) (count carried) (count removed))
               (= 4 (count remaining)) (every? #(= (:id key-row) (ffirst %)) remaining)
               (archived-request? context plan key-row paths))
      {:plan (-> plan
                 (update-in [:additions :input-binding] #(filterv (fn [r] (not (removed (:id r)))) %))
                 (update-in [:additions :input-binding-version] #(filterv (fn [r] (not (removed (:input-binding-id r)))) %)))
       :reads (mapv (fn [scope]
                      {:id (migration/derived-id :archived-transport-reader (:id key-row) scope request)
                       :fn-id store :scope-path scope :target-path request :expression-kind "projection"
                       :projection-scope-path [] :projection-path [store-request] :value-present false}) scopes)
       :verified {:field :request :slot-id store-request :readers paths}})))


(defn- handler-member?
  "The rename diagnostic covers the whole inheritance chain. Discharge
   it only for the sole inherited alias with the original membership stamp."
  [{:keys [graph fields members member-versions]} plan stamp]
  (let [origin (ids/fn-slot-id cache-wrap handler-slot)
        input (migration/derived-id :input-type cache-wrap)
        copy (migration/derived-id :membership cache-wrap origin)
        aliases (filter #(some? (:source-slot-id (fields (:slot-id %))))
                        (mapcat #(get-in graph [:fn-slots-by-fn %]) (lookups/inheritance-chain* cache-wrap graph)))
        [version & later] (filter #(= origin (:fn-slot-id %)) member-versions)
        generation (juxt :branch-id :change-id :change-revision)]
    (and (= [[cache-wrap handler-slot origin]] (mapv (juxt :fn-id :slot-id :id) aliases))
         (= {:id origin :fn-id cache-wrap} (get-in plan [:mapping :memberships copy]))
         (= [copy] (mapv :id (filter #(= handler-slot (:slot-id %)) (members input))))
         version (empty? later) (nil? (:deleted-at version))
         (= [cache-wrap handler-slot] ((juxt :fn-id :slot-id) version))
         (= (generation version) (generation stamp))
         (= [(assoc version :fn-id input :fn-slot-id copy
                    :id (migration/derived-id :membership-version cache-wrap (:id version)))]
            (filterv #(= copy (:fn-slot-id %)) (get-in plan [:additions :fn-slot-version]))))))


(defn- relay-handler
  "The wrapper already owns its handler input. Route its two original
   call sites without opening another handler on either miss path."
  [{:keys [uses fields emitted by-owner] :as context} plan history writer]
  (let [paths (supplied-reads history uses cache-wrap :base-handler 2)
        slot call-handler-slot
        local-destination (fn [[scope path]]
                            (let [parent (pop scope)
                                  inlet (some #(when (and (= "projection" (:expression-kind %))
                                                          (= [(peek scope)] (:scope-path %))
                                                          (= [] (:projection-scope-path %))
                                                          (= path (:target-path %) (:projection-path %))) %)
                                              (by-owner wrapper))]
                              (if (and inlet (= fresh (:ref-fn-id (emitted (peek parent)))))
                                [parent path]
                                [scope path])))
        declared (fields handler-slot)
        issue {:code :rename-projection-required :entity :fn :id cache-wrap}]
    (when (and (= 2 (count paths)) (some #{issue} (:exceptions plan))
               (handler-member? context plan (:stamp writer))
               (= slot (:source-slot-id declared))
               (= (:type-fn-id declared) (:type-fn-id (fields slot)))
               (every? (fn [[scope path]]
                         (and (= [slot] path)
                              (= store (:ref-fn-id (emitted (first scope))))
                              (= call-handler (:ref-fn-id (emitted (peek scope)))))) paths))
      {:plan (update plan :exceptions #(filterv (complement #{issue}) %))
       :reads (mapv (fn [[scope path]]
                      {:id (migration/derived-id :archived-transport-reader (:id writer) scope path)
                       :fn-id cache-wrap :scope-path scope :target-path path :expression-kind "projection"
                       :projection-scope-path [] :projection-path [handler-slot] :value-present false})
                    (sort (map local-destination paths)))
       :verified {:field :base-handler :slot-id handler-slot :readers paths}})))


(defn- checked-response?
  [analysis target]
  (let [address [[immutable []] [response-slot]]
        {:keys [reference expected-type expression]} (get-in analysis [:scopes [] :bindings address])]
    (and (= (ids/fn-id "core.system" :ring-response-shape)
            (get-in target [:fields response-slot :type-fn-id]))
         (= {:kind :ref :fn-id fresh} expression)
         (= :value (:mode reference))
         (types/record-type? expected-type)
         (= #{:status :headers :body} (set (keys expected-type)))
         (types/record-type? (:actual-type reference))
         (types/subtype? (:actual-type reference) expected-type))))


(defn- checked?
  [trusted groups target]
  (every?
    (fn [owner]
      (let [analysis (:analysis (compile/analyze-stored (view/collect-frozen owner target) owner trusted))
            projections (into {} (map (juxt :from :source)) (:projections analysis))
            routes (get-in analysis [:public-input :routes])
            public (set (map :address (vals routes)))]
        (and (= :checked (:status analysis))
             (or (not= immutable owner) (checked-response? analysis target))
             (or (not (#{wrapper fresh} owner)) (not (contains? routes [:response])))
             (or (not (#{wrapper fresh cache-wrap} owner))
                 (= #{[:request] [:base-handler]}
                    (set (filter #(#{:request :base-handler} (peek %)) (keys routes)))))
             (every? (fn [{:keys [slot-id field readers]}]
                       (let [root [[owner []] [slot-id]]]
                         (and (if (#{:request :base-handler} field)
                                (= [:input-field true root] ((juxt :kind :whole-bindable? :address) (routes [field])))
                                (not (public root)))
                              (every? (fn [[scope path]]
                                        (loop [at [[owner scope] path] seen #{}]
                                          (or (= root at)
                                              (and (projections at) (not (seen at))
                                                   (recur (projections at) (conj seen at)))))) readers))))
                     (groups owner)))))
    (if (groups encoder) [encoder process-response wrapper fresh] (keys groups))))


(defn- prepare-writer
  [{:keys [stamps emitted graph declarations]} writer]
  (let [{:keys [id slot-id fn-id ref-fn-id value-present value]} writer
        field (keyword (get-in graph [:slot-map slot-id :name]))
        [source expected] (get-in declarations [fn-id field])
        stamp (ordinary/archived-writer-stamp stamps writer)
        row (emitted id)
        kind (cond value-present "value" ref-fn-id "ref")]
    (when (and stamp expected row
               (= [fn-id [] [slot-id] kind ref-fn-id value]
                  (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id :value]))
               (not-any? some? (map writer [:org-id :resolver-fn-id :required :terminal :list-append :list-closed]))
               (case source
                 :literal (and value-present (nil? ref-fn-id))
                 :supplied (and (not value-present) (nil? ref-fn-id) (uuid? (:type-override-fn-id writer)))
                 (= ref-fn-id (ids/fn-id "web.http" source))))
      (assoc writer :field field :expected expected :stamp stamp))))


(defn- prepare-group
  [graph plan writers sites]
  (let [[writer] writers
        [result] (filter #(= :value (:field %)) writers)
        reader (first (sites (:id (or result writer))))]
    (cond
      result
      (when (and (= encoder (:fn-id reader)) (empty? (:uses reader))
                 (= #{value-slot} (routes/native-reader-slots graph reader)))
        (move-result plan result))

      (= cache-wrap (:fn-id writer))
      (when (= (:type-override-fn-id writer) (get-in graph [:slot-map (:slot-id writer) :type-fn-id]))
        plan)

      (or (and (= store (:fn-id writer)) (= maybe-store (:fn-id reader))
               (= (ids/slot-id maybe-store :when?) (:slot-id writer) (:slot-id reader)))

          (and (= immutable (:fn-id writer)) (= response-headers (:fn-id reader))
               (= response-slot (:slot-id writer) (:slot-id reader))))
      plan)))


(defn- recover
  [source plan history trusted declarations candidates]
  (let [graph ((:graph history) (:latest history))
        branch (get-in source [:branch 0 :id])
        rows (get-in plan [:additions :input-binding])
        emitted (into {} (map (juxt :id identity)) rows)
        lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
        context {:graph graph :declarations declarations :member-versions (:fn-slot-version source)
                 :stamps {:branch branch :writers (group-by :binding-id (:binding-version source))
                          :functions (group-by :fn-id (:fn-version source))}
                 :fields (:slot-map graph) :emitted emitted :by-owner (group-by :fn-id rows)
                 :members (group-by :fn-id (get-in plan [:additions :fn-slot]))
                 :uses (scoped/list-uses source emitted lists branch)}
        writers (mapv (partial prepare-writer context) candidates)
        groups (group-by :fn-id writers)]
    (when (and (every? some? writers)
               (= (update-vals declarations (comp set keys)) (update-vals groups #(set (map :field %)))))
      (let [sites (into {} (mapcat (fn [[owner entries]] (stable-readers history owner entries))) groups)
            others (remove #(= :value (:field %)) writers)]
        (when (every? #(= (:expected %) (count (sites (:id %)))) writers)
          (when-let [moved (prepare-group graph plan writers sites)]
            (let [claims (mapv #(claim context % (sites (:id %))) others)
                  verified (group-by :fn-id
                                     (map (fn [writer]
                                            (assoc writer :readers
                                                   (mapv #(scoped/replay-address (:uses context) [(:uses %) [(:slot-id %)]])
                                                         (sites (:id writer))))) others))]
              (if (groups encoder)
                (when-let [{writer-claim :claim verified-handler :verified} (encoder-handler context history writers)]
                  (let [verified (update verified wrapper conj verified-handler)]
                    (ordinary/install-group source moved (conj claims writer-claim)
                                            (partial checked? trusted (assoc verified fresh (verified wrapper))))))
                (if-let [relay-fn (cond (groups store) relay-request (groups cache-wrap) relay-handler)]
                  (when-let [relay (relay-fn context moved history (first writers))]
                    (when (first claims)
                      (ordinary/install-group source (:plan relay)
                                              (update-in claims [0 :reads] into (:reads relay))
                                              (partial checked? trusted (update verified (:fn-id (first writers))
                                                                                conj (:verified relay))))))
                  (ordinary/install-group source moved claims (partial checked? trusted verified)))))))))))


(defn- replay-group
  [source plan history trusted declarations]
  (let [issues (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        candidates (filterv #(and (declarations (:fn-id %)) (issues (:id %))) (:binding source))]
    (if (and (:graph history) (= (reduce + (map count (vals declarations))) (count candidates)))
      (try (or (recover source plan history trusted declarations candidates) plan)
           (catch clojure.lang.ExceptionInfo error
             (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
               plan
               (throw error))))
      plan)))


(defn replay
  "Recover the encoder before the cache predicate that consumes its output.
   Verify each group independently, preserving unrelated diagnostics."
  [source plan history trusted]
  (let [moved (reduce (fn [candidate declarations] (replay-group source candidate history trusted declarations))
                      plan [encoder-declarations cache-declarations store-declarations wrap-declarations])]
    (headers/replay source moved history trusted)))


(defn- fallback-ports
  "A reference can already relay the lookup fallback. In that case the
   exposed port is an ancestor of the physical read in the original call."
  [analysis slot paths]
  (let [ports (for [[_ {[[owner via] path] :address :as port}] (get-in analysis [:public-input :routes])
                    :when (= path [slot])]
                (when (and (= owner wrapper) (seq via) (= :input-field (:kind port)) (:whole-bindable? port)
                           (some #(and (<= (count via) (count %)) (= via (subvec % 0 (count via)))) paths))
                  via))]
    (when (and (seq ports) (every? some? ports) (= (count ports) (count (set ports))))
      (mapv (fn [via]
              {:id (migration/derived-id :transport-default wrapper via [slot])
               :fn-id wrapper :scope-path via :target-path [slot] :expression-kind "projection"
               :projection-scope-path [] :projection-path [slot] :value-present false})
            (sort ports)))))


(defn- wrapper-frame
  [{:keys [graph target projected origins list-paths]} {:keys [analyze add-frame route-steps]}
   {:keys [members input events] :as frame}]
  (let [slot (:slot-id (last (surface/public-free-entries wrapper graph)))
        field (get-in target [:fields slot])
        reads (:readers (routes/supplied-reader-ownership graph wrapper :default))
        paths (mapv #(first (scoped/replay-address @list-paths [(:uses %) [slot]])) reads)
        position {"base-handler" 1 "request" 2 "response" 3}
        ordered (mapv #(assoc % :position (position (get-in target [:fields (:slot-id %) :name]))) members)]
    (when (and (= 3 (count ordered)) (= #{1 2 3} (set (map :position ordered)))
               (= "default" (:name field)) (false? (:required field))
               (nil? (:source-slot-id field)) (not-any? #(= slot (:slot-id %)) members)
               (every? #(and (= slot (:slot-id %)) (empty? (:callbacks %)) (nil? (:item-id %))) reads))
      (when-let [ports (fallback-ports (analyze (add-frame target frame) wrapper) slot paths)]
        (let [routes (into (:routes frame) ports)
              steps (route-steps routes events false false)]
          (when (and (not-any? #(or (projected (:id %)) (origins [[wrapper (:scope-path %)] [slot]])) ports)
                     (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) (vals steps))
                     (apply = (map (comp class :created-at) (concat events (vals steps)))))
            (assoc frame :routes routes :steps steps
                   :members (conj ordered {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot :position 4}))))))))


(defn installed-wrapper
  "Restore the installed wrapper after the parent encoder has independently
   acquired its own input routes. Check the inherited handler annotation too."
  [{:keys [graph target installed original timeline] :as ctx} plan
   {:keys [candidate install add-frame analyze] :as ops}]
  (let [owners [wrapper fresh]
        rows (mapcat #(get-in target [:bindings %]) owners)
        issues (mapv #(hash-map :code :cross-reference-input :entity :binding :id (:id %)) rows)
        [annotation] (get-in target [:bindings fresh])
        signature [[:base-handler false] [:request false] [:default true]]]
    (or (when (and (= 3 (count issues)) (every? (set (:exceptions plan)) issues)
                   (= [wrapper] (get-in target [:fns fresh :parent-ids]))
                   (= [call-handler-slot] (:target-path annotation)) (= [] (:scope-path annotation))
                   (not-any? annotation [:expression-kind :resolver-fn-id :type-override-fn-id :required :terminal])
                   (installed wrapper) (migration/same-edn? (installed wrapper) (original wrapper))
                   (every? (fn [owner]
                             (and ((:reader-isolated? @timeline) owner)
                                  (= signature (mapv (juxt :ext-name :optional?)
                                                     (surface/public-free-entries owner graph))))) owners))
          (when-let [base (candidate wrapper)]
            (when-let [frame (wrapper-frame ctx ops base)]
              (let [trial (add-frame target frame)]
                (when (every? (fn [owner]
                                (= [[:base-handler true] [:request true] [:default false]]
                                   (mapv (juxt :name :required-now?)
                                         (get-in (analyze trial owner) [:public-input :root :fields])))) owners)
                  (install target plan [frame] issues))))))
        plan)))


(defn- cache-frame
  [{:keys [origins projected target]} {:keys [route-steps]} {:keys [owner routes events] :as frame}]
  (let [steps (route-steps routes events false false)]
    (when (and (seq events) (seq routes)
               (= (count routes) (count (set (map (juxt :scope-path :target-path) routes))))
               (not-any? #(or (projected (:id %)) (get-in target [:by-id (:id %)])
                              (origins [[owner (:scope-path %)] (:target-path %)])) routes)
               (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) (vals steps))
               (apply = (map (comp class :created-at) (concat events (vals steps)))))
      (assoc frame :steps steps))))


(defn- response-defaults
  "Each fresh response supplies its own nested lookups. Stop the outer
   fallback at the response input, retaining independent cache key reads."
  [target slot {:keys [routes] :as frame}]
  (let [fallback? #(= [slot] (:projection-path %))
        prefix (fn [{:keys [scope-path]}]
                 (when-let [index (first (keep-indexed (fn [i edge]
                                                         (when (= fresh (get-in target [:by-id edge :ref-fn-id])) i))
                                                       scope-path))]
                   (subvec scope-path 0 (inc index))))
        groups (group-by prefix (filter fallback? routes))
        calls (dissoc groups nil)
        collapsed (mapv (fn [via]
                          {:fn-id store :id (migration/derived-id :transport-default store via [slot])
                           :scope-path via :target-path [slot] :expression-kind "projection"
                           :projection-scope-path [] :projection-path [slot] :value-present false})
                        (sort (keys calls)))]
    (when (and (= [1 2] (sort (map count (keys calls))))
               (every? #(and (= [slot] (:target-path %)) (= [] (:projection-scope-path %))
                             (= "projection" (:expression-kind %)) (not (:public-root %)))
                       (mapcat val calls)))
      (assoc frame :routes (into (filterv #(not (and (fallback? %) (prefix %))) routes) collapsed)))))


(defn- cache-default
  [target slot {:keys [input routes members] :as frame}]
  (let [[edge & others] (filter #(= store (:ref-fn-id %)) (get-in target [:bindings cache-wrap]))
        via [(:id edge)]]
    (when (and edge (empty? others) (= [] (:scope-path edge))
               (not-any? #(= slot (:slot-id %)) members))
      (assoc frame
             :members (conj (vec members) {:fn-id input :slot-id slot :id (ids/fn-slot-id input slot)
                                           :position (inc (reduce max -1 (map :position members)))})
             :routes (conj (vec routes) {:fn-id cache-wrap :id (migration/derived-id :transport-default cache-wrap via [slot])
                                         :scope-path via :target-path [slot] :expression-kind "projection"
                                         :projection-path [slot] :projection-scope-path [] :value-present false})))))


(defn- cache-frames
  [{:keys [graph target] :as ctx} {:keys [candidate add-frame analyze] :as ops}]
  (let [predicate (candidate immutable)
        write (candidate store)
        wrap (candidate cache-wrap)]
    (when (and predicate write wrap)
      (let [snapshot (add-frame target predicate)
            analysis (analyze snapshot immutable)
            ports (into {} (for [[path {[_ [slot]] :address}] (get-in analysis [:public-input :routes])
                                 :when (= 2 (count path))]
                             [slot (peek path)]))
            labels (public/labels immutable ports analysis)
            slot (:slot-id (last (surface/public-free-entries cache-wrap graph)))]
        (when (and (= 3 (count labels)) (= :default (ports slot))
                   (= "default" (get-in target [:fields slot :name]))
                   (false? (get-in target [:fields slot :required])))
          (let [frames [(update predicate :routes into labels)
                        (response-defaults target slot write) (cache-default target slot wrap)]]
            (when (every? some? frames)
              (mapv (partial cache-frame ctx ops) frames))))))))


(defn installed-cache
  "Recheck the cache predicate, write and wrapper together. The key must
   still read the request directly, including on hits that skip the handler."
  [{:keys [graph installed original target timeline] :as ctx} plan {:keys [analyze add-frame install] :as ops}]
  (let [owners [immutable store cache-wrap]
        pending (set (:exceptions plan))
        rename {:entity :fn :code :rename-projection-required :id cache-wrap}
        issues (for [owner owners row (get-in target [:bindings owner])
                     :let [issue {:entity :binding :code :cross-reference-input :id (:id row)}]
                     :when (pending issue)] issue)
        matches? (fn [trial owner]
                   (let [entries (surface/public-free-entries owner graph)
                         fields (get-in (analyze trial owner) [:public-input :root :fields])]
                     (and (= 3 (count entries)) (= :default (:ext-name (last entries)))
                          (= (mapv (juxt :ext-name :optional?) entries)
                             (mapv (juxt :name (complement :required-now?)) fields)))))]
    (or (when (and (pending rename) (= 4 (count issues))
                   (every? #(and (installed %) (migration/same-edn? (installed %) (original %))
                                 ((:reader-isolated? @timeline) %)) owners))
          (when-let [frames (cache-frames ctx ops)]
            (when (every? some? frames)
              (let [trial (reduce add-frame target frames)]
                (when (every? (partial matches? trial) owners)
                  (install target plan frames (conj issues rename)))))))
        plan)))
