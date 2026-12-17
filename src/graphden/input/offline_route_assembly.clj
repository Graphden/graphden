(ns graphden.input.offline-route-assembly
  "Retain the original positional readers of the Reitit route data walk."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-html-page :as positional]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private postwalk (ids/fn-id "core.collections" :postwalk))
(def ^:private update-keys-id (ids/fn-id "core.collections" :update-keys))
(def ^:private conditional (ids/fn-id "core.logic" :cond))
(def ^:private router (ids/fn-id "web.reitit" :router))
(def ^:private default-handler (ids/fn-id "web.reitit" :_router-default-handler))
(def ^:private error-router (ids/fn-id "web.reitit" :text-error-router))
(def ^:private app-router (ids/fn-id "app.server" :_router))
(def ^:private app-mounts (ids/fn-id "app.routes.groups" :all))
(def ^:private app-handler (ids/fn-id "app.server" :_app-ring-response))
(def ^:private ring-response (ids/fn-id "web.ring-adapter" :router-ring-response))

(def ^:private published-mounts
  (let [fall-through (ids/fn-id "web.reitit" :router-or-nil)]
    [[app-router app-mounts error-router]
     [(ids/fn-id "app.registry" :registry-router) (ids/fn-id "app.registry" :_registry-routes) fall-through]
     [(ids/fn-id "app.mcp" :mcp-router) (ids/fn-id "app.mcp" :_mcp-routes) fall-through]]))


(def ^:private default-responses
  [[:r404 :_r404-body :not-found-response]
   [:r405 :_r405-body :method-not-allowed-response]
   [:r500 :_r500-body :error-response]])


(defn- allocation
  [graph owner native]
  (when (= native (:id (lookups/root-fn owner (:fn-map graph) graph)))
    (let [field (ids/slot-id native :f)
          binding (get-in graph [:binding-by-fn-slot [owner field]])]
      (when (and (= (:id binding) (ids/binding-id owner field)) (uuid? (:ref-fn-id binding)))
        (select-keys binding [:id :fn-id :slot-id :ref-fn-id])))))


(defn- allocations
  [graph router-walk]
  (when-let [{callback :ref-fn-id :as outer} (allocation graph router-walk postwalk)]
    (when (= conditional (:id (lookups/root-fn callback (:fn-map graph) graph)))
      (let [field (ids/slot-id conditional :clauses)
            binding (get-in graph [:binding-by-fn-slot [callback field]])
            [inner & others] (keep #(when-let [owner (:ref-fn-id %)] (allocation graph owner update-keys-id))
                                   (get-in graph [:items-by-binding (:id binding)]))]
        (when (and inner (empty? others)) [inner outer])))))


(defn- context-index
  [target]
  (let [index #(into {} (map (juxt :id identity)) (target %))]
    {:fns (index :fn) :fields (index :slot) :members (group-by :fn-id (:fn-slot target))
     :bindings (group-by :fn-id (:input-binding target))}))


(defn- projection-rows
  [indexed trusted {:keys [writer primary targets readers]}]
  (let [root (:fn-id writer)
        before (:analysis (compile/analyze-stored (view/collect-frozen root indexed) root trusted))
        closure (get-in before [:closures [[root []] [(:slot-id writer)]]])
        addresses (set (map :target (:external-captures closure)))
        signature #(select-keys (get-in % [:scopes [] :signature]) [:return :effects])]
    (when (and (= :checked (:status before)) (= [:value] (:parameters closure))
               (= [{:target primary :value-path [] :parameter :value}] (:call-sites closure))
               (= (count targets) (count (:external-captures closure))) (= targets addresses)
               (every? (fn [[[[owner path] _] reader]]
                         (and (= root owner) (= reader (get-in before [:scopes path :fn-id])))) readers))
      (let [additions (mapv (fn [[[owner path] target]]
                              {:id (migration/derived-id :archived-router-walk-parameter (:id writer) path target)
                               :fn-id owner :scope-path path :target-path target
                               :expression-kind "projection" :value-present false
                               :projection-scope-path (second (first primary)) :projection-path (second primary)})
                            (sort addresses))
            updated (update-in indexed [:bindings root] into additions)
            after (:analysis (compile/compile-stored (view/collect-frozen root updated) root trusted))]
        (when (and (= (signature before) (signature after)) (= (:dependencies before) (:dependencies after)))
          additions)))))


(defn- walk-allocations
  [graph source]
  (let [field (ids/slot-id postwalk :f)]
    (->> (:binding source)
         (filter #(= field (:slot-id %)))
         (sort-by :id)
         (mapcat #(allocations graph (:fn-id %)))
         distinct)))


(defn replay
  "Install the nested key conversion and outer route walk using their
   independently frozen, archived positional capture proofs."
  [source plan history trusted]
  (if-let [graph (when (:graph history) ((:graph history) (:latest history)))]
    (if-let [specs (seq (walk-allocations graph source))]
      (let [target (migration/target-snapshot source plan)
            emitted (into {} (map (juxt :id identity)) (:input-binding target))
            lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
            branch (get-in source [:branch 0 :id])
            uses (scoped/list-uses source emitted lists branch)]
        (loop [current plan, indexed (context-index target), [spec & remaining] specs]
          (if spec
            (let [proof (positional/positional-receipt source history graph branch uses spec)
                  rows (when proof
                         (try (projection-rows indexed trusted proof)
                              (catch clojure.lang.ExceptionInfo error
                                (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                                  (throw error)))))
                  updated (if (seq rows) (positional/install-projections current target rows [(:stamp proof)]) current)]
              (recur updated
                     (if (= current updated) indexed (update-in indexed [:bindings (:fn-id spec)] into rows))
                     remaining))
            current)))
      plan)
    plan))


(defn- reference-readers
  [graph owner writer]
  (let [trace (routes/reference-reader-index graph owner writer {})
        used? #(= (:id writer) (:binding-id (key %)))]
    (when (:complete? trace)
      (into #{} (comp (filter used?) (mapcat val)) (:readers-by-origin trace)))))


(defn- immutable-writer-stamps
  [source]
  {:branch (get-in source [:branch 0 :id])
   :writers (group-by :binding-id (:binding-version source))
   :functions (group-by :fn-id (:fn-version source))})


(defn- append-member
  [plan target input slot stamp version-kind]
  (let [members (filter #(= input (:fn-id %)) (:fn-slot target))
        member {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot
                :position (inc (reduce max -1 (map :position members)))}
        version (assoc (merge (select-keys stamp [:branch-id :change-id :change-revision :created-at :author-id :author-label]) member)
                       :fn-slot-id (:id member)
                       :id (migration/derived-id version-kind (:id member) (:id stamp)))]
    (if (or (some #(= (:id member) (:id %)) (:fn-slot target))
            (some #(= (:id version) (:id %)) (:fn-slot-version target)))
      plan
      (-> plan
          (update-in [:additions :fn-slot] conj member)
          (update-in [:additions :fn-slot-version] conj version)))))


(defn- default-response-claim
  [source history graph indexed emitted [preset body field]]
  (let [ns-label "web.reitit.text"
        owner (ids/fn-id ns-label preset)
        target (ids/fn-id ns-label body)
        outer (ids/fn-id "web.reitit" :ring-handler)
        default-binding (ids/binding-id router (ids/slot-id outer :default-handler))
        native (ids/fn-id "web.reitit" :ring-create-default-handler)
        slot (ids/slot-id (if (= :error-response field) router native) field)
        reader (if (= :error-response field) (ids/slot-id default-handler field) slot)
        writer (get-in graph [:binding-by-fn-slot [owner slot]])
        [stamp & other] (filter #(= (:id writer) (:binding-id %)) (:binding-version source))
        cohort (reference-readers graph error-router writer)
        member-type (get-in indexed [:fns owner :input-type-fn-id])
        members (get-in indexed [:members member-type])
        columns [:fn-id :slot-id :value-present :value :ref-fn-id :type-override-fn-id :resolver-fn-id
                 :required :terminal :list-append :list-closed]
        emitted-row (emitted (:id writer))]
    (when (and (= [router] (get-in graph [:fn-map owner :parent-ids]))
               (= (:id writer) (ids/binding-id owner slot)) (= target (:ref-fn-id writer))
               (= [owner [] [slot] "ref" target]
                  (mapv emitted-row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
               stamp (empty? other) (nil? (:deleted-at stamp)) (nil? (:org-id writer))
               (= (:branch-id stamp) (get-in source [:branch 0 :id]))
               (uuid? (:change-id stamp)) (pos-int? (:change-revision stamp))
               (migration/same-edn? (mapv writer columns) (mapv stamp columns))
               (uuid? member-type)
               (= #{[default-handler [default-binding] reader [] nil]}
                  (into #{} (map (juxt :fn-id :uses :slot-id :callbacks :item-id)) cohort))
               (revisions/same-readers? history error-router writer cohort reference-readers))
      {:stamp stamp
       :writer-id (:id writer)
       :member (when-not (some #(= slot (:slot-id %)) members)
                 {:id (ids/fn-slot-id member-type slot) :fn-id member-type :slot-id slot
                  :position (inc (reduce max -1 (map :position members)))})
       :alias (when (not= reader slot)
                {:id (migration/derived-id :archived-router-default-response (:id writer))
                 :fn-id owner :scope-path [default-binding] :target-path [reader]
                 :expression-kind "projection" :value-present false
                 :projection-scope-path [] :projection-path [slot]})})))


(defn replay-default-responses
  "Keep the three archived textual fallback values in their original frames."
  [source plan history trusted]
  (if-let [graph (when (:graph history) ((:graph history) (:latest history)))]
    (let [target (migration/target-snapshot source plan)
          indexed (context-index target)
          emitted (into {} (map (juxt :id identity)) (:input-binding target))
          claims (mapv (partial default-response-claim source history graph indexed emitted) default-responses)]
      (if (every? some? claims)
        (let [candidate (reduce (fn [plan {:keys [member stamp] input-alias :alias}]
                                  (let [version (when member
                                                  (assoc (merge (select-keys stamp [:branch-id :change-id :change-revision
                                                                                   :created-at :author-id :author-label]) member)
                                                         :fn-slot-id (:id member)
                                                         :id (migration/derived-id :router-default-member-version (:id member) (:id stamp))))]
                                    (cond-> plan
                                      member (update-in [:additions :fn-slot] conj member)
                                      version (update-in [:additions :fn-slot-version] conj version)
                                      input-alias (positional/install-projections target [input-alias] [stamp]))))
                                plan claims)
              checked (context-index (migration/target-snapshot source candidate))]
          (try
            (let [compiled (compile/compile-stored (view/collect-frozen error-router checked) error-router trusted)
                  writers (into #{} (map :writer-id) claims)
                  fields (filter #(= :input-field (:kind %)) (vals (get-in compiled [:analysis :public-input :routes])))]
              (if (= [:routes] (mapv :name fields))
                (update candidate :exceptions #(filterv (fn [{:keys [code id]}]
                                                          (not (and (= :cross-reference-input code) (writers id)))) %))
                plan))
            (catch clojure.lang.ExceptionInfo error
              (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                plan
                (throw error)))))
        plan))
    plan))


(defn- mount-writer
  [source history local-router owner router-parent]
  (when-let [graph (when (:graph history) ((:graph history) (:latest history)))]
    (let [field (ids/slot-id (ids/fn-id "web.reitit" :ring-router) :routes)
          writer (get-in graph [:binding-by-fn-slot [local-router field]])
          members (when writer (reference-readers graph local-router writer))
          [reader & others] members
          scope (:uses reader)
          leaf (:slot-id reader)
          stamp (ordinary/archived-writer-stamp (immutable-writer-stamps source) writer)]
      (when (and stamp (= owner (:ref-fn-id writer))
                 (= [router-parent] (get-in graph [:fn-map local-router :parent-ids]))
                 (not-any? some? (map writer [:org-id :type-override-fn-id :resolver-fn-id :required :terminal :list-append :list-closed]))
                 reader (empty? others) (empty? (:callbacks reader)) (nil? (:item-id reader))
                 (seq scope) (= (ids/fn-id "web.reitit" :_router-non-nil-routes) (:fn-id reader))
                 (= (ids/slot-id (:fn-id reader) :routes) leaf)
                 (revisions/same-readers? history local-router writer members reference-readers))
        {:writer writer :stamp stamp :scope scope :leaf leaf}))))


(defn- replay-one-route-mount
  [source plan history trusted [local-router root router-parent]]
  (if-let [{:keys [writer stamp scope leaf]} (mount-writer source history local-router root router-parent)]
    (let [{writer-id :id field :slot-id} writer
          target (migration/target-snapshot source plan)
          indexed (context-index target)
          rows (get-in indexed [:bindings local-router])
          existing (some #(when (= writer-id (:id %)) %) rows)
          input (get-in indexed [:fns local-router :input-type-fn-id])
          members (get-in indexed [:members input])]
      (if (and (uuid? input) (contains? (:fns indexed) input)
               (= [local-router [] [field] "ref" root]
                  (mapv existing [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
               (not-any? #(= field (:slot-id %)) members))
        (let [projection {:id (migration/derived-id :archived-route-mount-reader writer-id)
                          :fn-id local-router :scope-path scope :target-path [leaf] :expression-kind "projection"
                          :value-present false :projection-scope-path [] :projection-path [field]}
              declared (append-member plan target input field stamp :archived-route-mount-member-version)
              candidate (positional/install-projections declared target [projection] [stamp])]
          (if (or (= plan declared) (= declared candidate))
            plan
            (try
              (let [member (peek (get-in candidate [:additions :fn-slot]))
                    region (-> indexed
                               (update-in [:members input] into [member])
                               (assoc-in [:bindings local-router] (conj (filterv #(not= writer-id (:id %)) rows) projection)))
                    result (compile/compile-stored (view/collect-frozen local-router region) local-router trusted)
                    public (get-in result [:analysis :public-input :routes [:routes]])]
                (if (= [:input-field true [[local-router []] [field]]]
                       ((juxt :kind :whole-bindable? :address) public))
                  (update candidate :exceptions #(filterv (fn [{:keys [code id]}]
                                                             (not (and (= :cross-reference-input code) (= writer-id id)))) %))
                  plan))
              (catch clojure.lang.ExceptionInfo error
                (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                  plan
                  (throw error))))))
        plan))
    plan))


(defn replay-route-mount
  "Keep each published mount at its router's checked input address."
  [source plan history trusted]
  (reduce #(replay-one-route-mount source %1 history trusted %2) plan published-mounts))


(defn- header-default-claim
  [graph history stamps owner]
  (let [merge-in (ids/fn-id "core.collections" :merge-in)
        merger (ids/fn-id "core.collections" :_merge-in-fn)
        port (ids/slot-id merger :defaults)
        target (ids/fn-id "web.ring-adapter" :default-security-headers)
        writer (get-in graph [:binding-by-fn-slot [owner port]])
        stamp (ordinary/archived-writer-stamp stamps writer)
        readers (reference-readers graph owner writer)
        [reader & others] readers
        [call & other-uses] (:uses reader)
        [local-allocation & other-allocations] (:callbacks reader)
        callback-port (ids/slot-id (ids/fn-id "core.collections" :update-in) :f)]
    (when (and stamp (= [merge-in] (get-in graph [:fn-map owner :parent-ids]))
               (= target (:ref-fn-id writer))
               (not-any? some? (map writer [:org-id :type-override-fn-id :resolver-fn-id :required :terminal :list-append :list-closed]))
               reader (empty? others) call (empty? other-uses) (empty? other-allocations)
               (= [owner callback-port merger call] local-allocation)
               (= call (ids/binding-id merge-in callback-port))
               (= [merger port] ((juxt :fn-id :slot-id) reader))
               (uuid? (:item-id reader))
               (revisions/same-readers? history owner writer readers reference-readers))
      {:source writer :stamp stamp :scope [call]})))


(defn replay-header-defaults
  "Keep the security-header defaults in the original update allocation."
  [source plan history trusted]
  (if-let [graph (when (:graph history) ((:graph history) (:latest history)))]
    (let [stamps (immutable-writer-stamps source)
          owners (map (partial ids/fn-id "web.ring-adapter") [:router-ring-response :secure-headers-wrap])]
      (reduce (fn [current owner]
                (if-let [{:keys [stamp scope] {writer :id port :slot-id target :ref-fn-id} :source}
                         (header-default-claim graph history stamps owner)]
                  (let [snapshot (migration/target-snapshot source current)
                        index (context-index snapshot)
                        rows (get-in index [:bindings owner])
                        existing (some #(when (= writer (:id %)) %) rows)
                        input (get-in index [:fns owner :input-type-fn-id])
                        member? (some #(= port (:slot-id %)) (get-in index [:members input]))]
                    (if (and (uuid? input) (contains? (:fns index) input) (not member?)
                             (= [owner [] [port] "ref" target]
                                (mapv existing [:fn-id :scope-path :target-path :expression-kind :ref-fn-id])))
                      (let [declared (append-member current snapshot input port stamp :archived-header-default-member-version)
                            row {:id (migration/derived-id :archived-header-default-reader writer scope)
                                 :fn-id owner :scope-path scope :target-path [port] :expression-kind "projection"
                                 :value-present false :projection-scope-path [] :projection-path [port]}
                            candidate (positional/install-projections declared snapshot [row] [stamp])]
                        (if (and (not= current declared) (not= declared candidate))
                          (try
                            (let [region (context-index (migration/target-snapshot source candidate))
                                  analysis (:analysis (compile/analyze-stored (view/collect-frozen owner region) owner trusted))
                                  [edge & extras] (filter #(= [[owner scope] [port]] (:from %)) (:projections analysis))]
                              (if (and (= :checked (:status analysis)) edge (empty? extras)
                                       (= [[owner []] [port]] (:source edge)))
                                (update candidate :exceptions #(filterv (fn [{:keys [code id]}]
                                                                          (not (and (= :cross-reference-input code) (= writer id)))) %))
                                current))
                            (catch clojure.lang.ExceptionInfo error
                              (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                                current
                                (throw error))))
                          current))
                      current))
                  current))
              plan owners))
    plan))


(defn- request-claim
  [graph history {:keys [branch functions]} owner]
  (let [holder (ids/fn-id "web.ring-adapter" :ring-request)
        field (ids/slot-id holder :request)
        [stamp & others] (functions owner)
        reads (fn [original] (set (:readers (routes/supplied-reader-ownership original owner :request))))
        latest (when stamp (reads graph))
        birth (get-in history [:births owner])]
    (when (and stamp (empty? others) (nil? (:deleted-at stamp)) (= branch (:branch-id stamp))
               (uuid? (:change-id stamp)) (= birth (:change-revision stamp))
               (= 6 (count latest))
               (every? #(and (= [holder field] ((juxt :fn-id :slot-id) %)) (seq (:uses %))
                             (empty? (:callbacks %)) (nil? (:item-id %))) latest)
               (every? #(= latest (reads ((:graph history) %))) (subseq (:cuts history) >= birth)))
      {:field field :stamp stamp :readers latest})))


(defn- shell-reader
  [uses owner source-field reader]
  (let [[scope path] (scoped/replay-address uses [(:uses reader) [(:slot-id reader)]])]
    {:id (migration/derived-id :archived-application-shell-reader owner source-field scope path)
     :fn-id owner :scope-path scope :target-path path :expression-kind "projection"
     :value-present false :projection-scope-path [] :projection-path [source-field]}))


(defn- shell-list-uses
  [source emitted branch]
  (let [lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))]
    (scoped/list-uses source emitted lists branch)))


(defn- replay-optional-request
  [source plan history trusted graph stamps]
  (let [owner (ids/fn-id "web.ring-adapter" :router-result-or-nil)]
    (if-let [{:keys [field stamp readers]} (request-claim graph history stamps owner)]
      (let [target (migration/target-snapshot source plan)
            indexed (context-index target)
            input (get-in indexed [:fns owner :input-type-fn-id])]
        (if (contains? (:fns indexed) input)
          (let [emitted (into {} (map (juxt :id identity)) (:input-binding target))
                uses (shell-list-uses source emitted (:branch stamps))
                declared (append-member plan target input field stamp :archived-request-member-version)
                projections (mapv (partial shell-reader uses owner field) (sort-by :uses readers))
                candidate (positional/install-projections declared target projections [stamp])]
            (if (and (not= plan declared) (not= declared candidate))
              (try
                (let [region (context-index (migration/target-snapshot source candidate))
                      checked (compile/compile-stored (view/collect-frozen owner region) owner trusted)
                      port (get-in checked [:analysis :public-input :routes [:request]])]
                  (if (= [:input-field true [[owner []] [field]]]
                         ((juxt :kind :whole-bindable? :address) port))
                    candidate
                    plan))
                (catch clojure.lang.ExceptionInfo error
                  (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                    plan
                    (throw error))))
              plan))
          plan))
      plan)))


(defn- handler-claim
  [graph history stamps]
  (let [callee (ids/fn-id "web.ring-adapter" :router-result)
        field (ids/slot-id ring-response :func)
        writer (get-in graph [:binding-by-fn-slot [app-handler field]])
        stamp (ordinary/archived-writer-stamp stamps writer)
        readers (reference-readers graph app-handler writer)
        [reader & others] readers]
    (when (and stamp (= app-router (:ref-fn-id writer))
               (= [ring-response] (get-in graph [:fn-map app-handler :parent-ids]))
               reader (empty? others) (seq (:uses reader)) (empty? (:callbacks reader)) (nil? (:item-id reader))
               (= [callee (ids/slot-id callee :func)] ((juxt :fn-id :slot-id) reader))
               (revisions/same-readers? history app-handler writer readers reference-readers))
      {:field field :writer writer :stamp stamp :reader reader})))


(defn- replay-main-shell
  [source plan history trusted graph stamps]
  (let [request (request-claim graph history stamps ring-response)
        handler (handler-claim graph history stamps)]
    (if (and request handler)
      (let [target (migration/target-snapshot source plan)
            indexed (context-index target)
            input (get-in indexed [:fns ring-response :input-type-fn-id])
            input-field (:field request)
            emitted (into {} (map (juxt :id identity)) (:input-binding target))
            uses (shell-list-uses source emitted (:branch stamps))
            writer-id (get-in handler [:writer :id])
            backend-field (ids/slot-id (ids/fn-id "storage.protocol" :storage-query-call) :storage-query)
            backend (some #(when (= [app-handler [] [backend-field] "ref" (ids/fn-id "storage.pg" :pg-query)]
                                    (mapv % [:fn-id :scope-path :target-path :expression-kind :ref-fn-id])) (:id %))
                          (get-in indexed [:bindings app-handler]))
            row (partial shell-reader uses)]
        (if (and backend (uuid? input) (contains? (:fns indexed) input)
                 (not-any? #(= input-field (:slot-id %)) (get-in indexed [:members input]))
                 (= [app-handler [] [(:field handler)] "ref" app-router]
                    (mapv (emitted writer-id) [:fn-id :scope-path :target-path :expression-kind :ref-fn-id])))
          (let [declared (append-member plan target input input-field (:stamp request) :archived-request-member-version)
                connected (positional/install-projections declared target (mapv (partial row ring-response input-field)
                                                                               (sort-by :uses (:readers request)))
                                                           [(:stamp request)])
                candidate (positional/install-projections connected target [(row app-handler (:field handler) (:reader handler))]
                                                           [(:stamp handler)])]
            (if (and (not= declared plan) (not= connected declared) (not= candidate connected))
              (try
                (let [region (-> (context-index (migration/target-snapshot source candidate))
                                 (update-in [:bindings app-handler] #(filterv (fn [row] (not (#{writer-id backend} (:id row)))) %)))
                      checked (compile/compile-stored (view/collect-frozen app-handler region) app-handler trusted)
                      public (get-in checked [:analysis :public-input :routes])
                      read-port (fn [name] ((juxt :kind :whole-bindable? :address) (public [name])))]
                  (if (and (= [:input-field true [[app-handler []] [input-field]]] (read-port :request))
                           (= [:input-field true [[app-handler []] [(:field handler)]]] (read-port :func))
                           (not (contains? public [:m :func])))
                    (update candidate :exceptions #(filterv (fn [{:keys [code id]}]
                                                               (not (and (= :cross-reference-input code) (= writer-id id)))) %))
                    plan))
                (catch clojure.lang.ExceptionInfo error
                  (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                    plan
                    (throw error))))
              plan))
          plan))
      plan)))


(defn replay-application-shell
  "Keep the Ring request and mounted routers at their original call boundaries."
  [source plan history trusted]
  (if-let [graph (when (:graph history) ((:graph history) (:latest history)))]
    (let [stamps (immutable-writer-stamps source)
          main (replay-main-shell source plan history trusted graph stamps)]
      (replay-optional-request source main history trusted graph stamps))
    plan))


(defn- replay-one-application-backend
  [source plan history graph stamps [owner parent]]
  (let [holder (ids/fn-id "storage.protocol" :storage-query-call)
        field (ids/slot-id holder :storage-query)
        backend (ids/fn-id "storage.pg" :pg-query)
        writer (get-in graph [:binding-by-fn-slot [owner field]])
        stamp (ordinary/archived-writer-stamp stamps writer)
        target (migration/target-snapshot source plan)
        indexed (context-index target)
        input (get-in indexed [:fns owner :input-type-fn-id])
        stored (some #(when (= (:id writer) (:id %)) %) (get-in indexed [:bindings owner]))
        original-field (get-in graph [:slot-map field])
        readers (fn [original _ _]
                  (when (and (get-in original [:fn-map backend])
                             (= [parent] (get-in original [:fn-map owner :parent-ids]))
                             (= original-field (get-in original [:slot-map field])))
                    field))]
    (if (and stamp (= backend (:ref-fn-id writer))
             (not-any? some? (map writer [:org-id :type-override-fn-id :resolver-fn-id :required :terminal :list-append :list-closed]))
             (= [owner [] [field] "ref" backend]
                (mapv stored [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
             (uuid? input) (contains? (:fns indexed) input)
             (= "storage-query" (:name original-field) (get-in indexed [:fields field :name]))
             (= (:type-fn-id original-field) (get-in indexed [:fields field :type-fn-id]))
             (not-any? #(= "storage-query" (get-in indexed [:fields (:slot-id %) :name]))
                       (get-in indexed [:members input]))
             (revisions/same-readers? history owner writer field readers))
      (let [declared (append-member plan target input field stamp :archived-application-backend-member-version)]
        (if (= declared plan)
          plan
          (update declared :exceptions
                  #(filterv (fn [{:keys [code id]}]
                              (not (and (= :cross-reference-input code) (= (:id writer) id)))) %))))
      plan)))


(defn replay-application-backend
  "Declare the original backend field on each packaged application that binds it."
  [source plan history]
  (if-let [graph (when (:graph history) ((:graph history) (:latest history)))]
    (let [stamps (immutable-writer-stamps source)
          mcp [(ids/fn-id "app.mcp" :_mcp-ring-response) (ids/fn-id "web.ring-adapter" :router-result-or-nil)]]
      (reduce #(replay-one-application-backend source %1 history graph stamps %2) plan
              [[app-handler ring-response] mcp]))
    plan))
