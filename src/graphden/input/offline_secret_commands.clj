(ns graphden.input.offline-secret-commands
  "Recover the lazy lookup guards and shared arguments of installed secret commands."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-inputs :as public]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.stored-route-scopes :as scopes]
    [graphden.packages.records.ids :as ids]))


(def ^:private secret (partial ids/fn-id "app.secrets"))
(def ^:private rotate (secret :_rotate-secret-data))
(def ^:private deletion (secret :_delete-secret-data))
(def ^:private choice (ids/fn-id "core.logic" :if))
(def ^:private present (ids/fn-id "core.logic" :some?))


(defn- observed
  [graph owner writers]
  (let [entries (surface/public-free-entries owner graph)]
    {:entries (mapv #(select-keys % [:slot-id :ext-name :captured? :via :optional?]) entries)
     :arguments (into {} (for [{:keys [ext-name captured?]} entries]
                           [ext-name (set (cond (= deletion owner) (routes/deletion-readers graph owner nil ext-name)
                                                captured?
                                                (routes/captured-readers graph owner ext-name)
                                                :else (:readers (routes/supplied-reader-ownership graph owner ext-name))))]))
     :reads (into {} (map (fn [row] [(first (:target-path row)) (set (if (= deletion owner) (routes/deletion-readers graph owner row nil) (paths/original-reads graph row)))])) writers)}))


(defn- activation
  [{:keys [graph root histories timeline] :as ctx} family owner writers]
  (let [predicate (ids/fn-id "core.strings" :non-blank?)
        row (one (get-in graph [:bindings-by-fn predicate]))
        event (revisions/single-root-event root (get-in histories [:binding (:id row)]))
        nodes (family owner)
        at (:graph @timeline)]
    (prove! (and event (:change-revision event) (contains? nodes predicate)
                 (= (:ref-fn-id row) (:ref-fn-id event)) (uuid? (:ref-fn-id event))
                 (every? (:reader-isolated? @timeline) (filter (:fn-map graph) nodes))))
    (let [cuts (subseq (revisions/closure-cuts ctx nodes) >= (:created-at event))
          model (observed graph owner writers)]
      (prove! (and (= (:created-at event) (first cuts))
                   (every? #(= model (observed (at %) owner writers)) cuts)))
      (assoc model :stamp event))))


(defn- command-paths
  "The not-found arm changed from an inline result to a named function.
   Follow only its current, versioned operand at the active cut."
  [{:keys [histories projected list-paths target root]} items stamp]
  (let [item (one (filter #(= 1 (:position %)) items))
        id (:id item)
        event (last (sort-by :created-at (get-in histories [:item id])))
        version (last (sort-by :created-at (projected id)))
        edge (:binding-id item)]
    (prove! (and (revisions/single-root-event root [event])
                 (= (:id event) (:id version)) (= id (:item-id event) (:input-binding-id version))
                 (= edge (:binding-id event)) (= 1 (:position event))
                 (= (secret :_secret-err-not-found) (:ref-fn-id item) (:ref-fn-id event) (:ref-fn-id version))
                 (= (:created-at version) (:created-at event)) (neg? (compare (:created-at event) (:created-at stamp)))
                 (= [] (:scope-path version) (get-in target [:by-id id :scope-path]))
                 (= (get-in target [:by-id edge :ref-fn-id]) (:fn-id version))))
    (assoc @list-paths id {:path [edge id] :reader-event event})))


(defn- writer-routes
  [owner uses analysis reads]
  (let [links (into {} (map (juxt :from :source)) (:projections analysis))]
    (vec (distinct (for [[slot sites] (sort-by key reads)
                         site (sort-by (juxt :uses :slot-id) sites)
                         :let [[[_ via] path] (paths/terminal links uses owner site)]]
                     (paths/project owner slot [via path]))))))


(defn- guard-row
  [owner via parent key expression]
  (let [path [(ids/slot-id parent key)]]
    (merge {:id (migration/derived-id :secret-guard owner via path)
            :fn-id owner :scope-path via :target-path path :value-present false} expression)))


(defn- guard
  "A missing parsed UUID must choose the original error arm before get-entity.
   Likewise a missing vault provider cannot match a valid UUID parent."
  [owner [edge id :as base] condition source parsed-reader]
  (let [call (fn [target] {:expression-kind "ref" :ref-fn-id target})
        test-row (guard-row owner base choice :test (call present))
        test-path (conj base (:id test-row))
        projection {:expression-kind "projection" :projection-scope-path [] :projection-path [source]}
        arg (guard-row owner test-path present :value (if parsed-reader (call (:ref-fn-id parsed-reader)) projection))
        then (guard-row owner base choice :then (call condition))
        absent (guard-row owner base choice :else {:expression-kind "value" :value-present true :value true})]
    (prove! (and (uuid? edge) (uuid? id) (uuid? source)))
    {:step (:id then)
     :rows (cond-> [test-row arg then absent]
             parsed-reader (conj (paths/project owner source [(conj test-path (:id arg)) (:projection-path parsed-reader)])))}))


(defn- public-arguments
  [owner uses analysis {:keys [entries arguments]}]
  (let [{:keys [fields links]} (public/command-fields owner analysis)
        groups (group-by (comp peek :path) fields)
        branch (partial ids/fn-id "storage.branches")
        implicit #{(branch :_branch-chain-cur-chain) (branch :_branch-chain-result)}]
    (prove! (= (set (keys groups)) (set (keys arguments))))
    (vec
      (mapcat
        (fn [{k :ext-name}]
          (let [sites (arguments k)
                ports (groups k)
                exposed (set (map :address ports))
                leader (first (sort-by (juxt #(= :any (:type %)) :path) ports))
                [[_ source] path] (:address leader)
                selected (into #{}
                               (keep (fn [{:keys [slot-id] :as site}]
                                       (let [[scope field] (scoped/replay-address uses [(:uses site) [slot-id]])
                                             reader [[owner scope] field]
                                             terminal (paths/terminal links uses owner site)
                                             hidden (some (:hidden-input-addresses analysis) (take-while some? (iterate links reader)))]
                                         (cond
                                           (exposed terminal) terminal
                                           (and (= k :default) hidden) hidden
                                           :else
                                           (let [binding (get-in analysis [:scopes scope :bindings reader])]
                                             ;; Both branch-walk states contain :cur and :chain.
                                             (prove! (and (= :default k) (= terminal reader)
                                                          (implicit (:fn-id site))
                                                          (= {:kind :value :value nil} (:expression binding))))
                                             nil))))) sites)]
            (prove! (and (seq source) (seq sites) (= exposed (set (filter exposed selected)))
                         (= (count ports) (count exposed)) (every? :whole-bindable? ports)
                         (every? #(or (= :any (:type %)) (= (:type leader) (:type %))) ports)))
            (cons {:id (migration/derived-id :public-root owner source path)
                   :fn-id owner :scope-path source :target-path path :public-root true
                   :public-name (name k) :value-present false}
                  (for [[[_ via] target] (sort (disj selected (:address leader)))]
                    {:id (migration/derived-id :public-reader owner via target)
                     :fn-id owner :scope-path via :target-path target :public-root true
                     :value-present false :expression-kind "projection"
                     :projection-scope-path source :projection-path path}))))
        entries))))


(defn- parsed-lookup
  [target lookup reader key]
  (let [getter (ids/fn-id "core.collections" :get)
        entity (ids/fn-id "web.crud" :get-entity)
        read-at #(paths/local-row target reader (ids/slot-id getter %))
        row (read-at :coll)]
    (prove! (and (= [entity] (get-in target [:fns lookup :parent-ids]))
                 (= reader (:ref-fn-id (paths/local-row target lookup (ids/slot-id entity :id))))
                 (= [getter] (get-in target [:fns reader :parent-ids]))
                 (= [key nil] (mapv (comp :value read-at) [:key :default]))
                 (every? (comp :value-present read-at) [:key :default])
                 (= "projection" (:expression-kind row)) (= [] (:projection-scope-path row))
                 (= 1 (count (:projection-path row)))))
    {:ref-fn-id reader :projection-path (:projection-path row)}))


(defn- inline-frame
  [{:keys [graph target histories root projected installed original origins]}]
  (let [owner (secret :_rotate-inline-data)
        condition (secret :_rotate-inline-not-found?)
        lookup (secret :_rotate-inline-binding-row)
        parsed (paths/slot target owner "parsed")
        binding (paths/local-row target owner (paths/slot target owner "binding-row"))
        entity (ids/fn-id "web.crud" :get-entity)
        fetch (paths/local-row target lookup (ids/slot-id entity :id))
        reader (parsed-lookup target lookup (:ref-fn-id fetch) :binding-id)
        edge (:id (paths/local-row target owner (paths/slot target owner "clauses")))
        item (one (filter #(zero? (:position %)) (get-in graph [:items-by-binding edge])))
        id (:id item)
        path [edge id]
        stamp (revisions/single-root-event root (projected id))
        old (revisions/single-root-event root (get-in histories [:item id]))
        rows (get-in target [:bindings owner])
        relay (one (filter #(= path (:scope-path %)) rows))
        caller (one (filter #(= [(:id binding) (:id fetch)] (:scope-path %)) rows))
        {:keys [step rows]} (guard owner path condition parsed reader)]
    (prove! (and (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) [owner condition])
                 (= lookup (:ref-fn-id binding))
                 (= (secret :_rotate-inline-parsed) (:ref-fn-id (paths/local-row target owner parsed)))
                 (= "binding" (:value (paths/local-row target lookup (ids/slot-id entity :entity-type))))
                 (= [condition edge id] (mapv old [:ref-fn-id :binding-id :item-id]))
                 (= condition (:ref-fn-id item) (:ref-fn-id stamp))
                 (= (:id old) (:id stamp)) (= (:created-at old) (:created-at stamp))
                 (= (:created-at stamp) (:created-at (revisions/single-root-event root (projected (:id relay)))))
                 (= [(:projection-path reader) [parsed]] (mapv caller [:target-path :projection-path]))
                 (= (:target-path binding) (:target-path relay) (:projection-path relay))
                 (every? #(and (= "projection" (:expression-kind %)) (= [] (:projection-scope-path %))) [relay caller])
                 (every? #(let [e (revisions/single-root-event root (projected (:id %)))]
                            (and e (not (pos? (compare (:created-at e) (:created-at stamp))))))
                         (concat [binding caller] (get-in target [:bindings lookup])
                                 (get-in target [:bindings (:ref-fn-id fetch)])))
                 (not-any? #(or (projected (:id %)) (origins [[owner (:scope-path %)] (:target-path %)])) rows)
                 (not (origins [[owner (conj path step)] (:target-path relay)]))))
    {:owner owner :routes rows :adapter-stamps (zipmap (map :id rows) (repeat stamp))
     :edits {id {:ref-fn-id choice} (:id relay) {:scope-path (conj path step)}}}))


(defn guard-inline-binding
  "Keep the original not-found arm when URI parsing yields no binding UUID.
   Place the guard at the first condition's own event, before the mounted call."
  [ctx plan install]
  (try
    (install (:target ctx) plan [(inline-frame ctx)] [])
    (catch clojure.lang.ExceptionInfo e
      (when-not (= ::paths/unsupported (:type (ex-data e))) (throw e)))))


(defn- guarded-frame
  [target {:keys [owner input members] :as frame} writers items stamp]
  (let [writer (fn [id] (one (filter #(= (secret id) (:ref-fn-id %)) writers)))
        leaf (writer :_secret-leaf-fn-id)
        port (first (:target-path leaf))
        local (migration/derived-id :lexical-field (:id leaf))
        ;; Keep the nullable result private. The original UUID check is
        ;; still demanded at the predicate, after the presence test.
        field {:id local :name "secret-leaf-id" :required false :type-fn-id (ids/primitive-fn-id :any)}
        parsed (first (:target-path (writer (if (= owner deletion) :_delete-secret-parsed :_rotate-secret-parsed))))
        change (fn [position name source reader]
                 (let [{:keys [id binding-id ref-fn-id]} (one (filter #(= position (:position %)) items))
                       row (get-in target [:by-id id])]
                   (prove! (and (= (secret name) ref-fn-id (:ref-fn-id row))
                                (= [] (:scope-path row)) (= "ref" (:expression-kind row))
                                (= (:fn-id row) (get-in target [:by-id binding-id :ref-fn-id]))))
                   [id (guard owner [binding-id id] ref-fn-id source reader)]))
        changes (into {} [(change 0 :_delete-secret-not-found? parsed (parsed-lookup target (secret :_parsed-fn-row) (secret :_anon-275745ad569395fa) :fn-id))
                          (change 2 :_delete-secret-not-a-secret? local nil)])
        edits (assoc (zipmap (keys changes) (repeat {:ref-fn-id choice})) (:id leaf) {:target-path [local]})
        move (fn [{:keys [scope-path target-path projection-path] :as row}]
               (if-let [step (:step (changes (second scope-path)))]
                 (let [via (into (conj (subvec scope-path 0 2) step) (drop 2 scope-path))]
                   (cond-> (assoc row :scope-path via :id (migration/derived-id :inherited-reader owner via target-path))
                     (= [port] projection-path) (assoc :projection-path [local])))
                 row))
        rows (into (mapv move (:routes frame)) (mapcat :rows (vals changes)))]
    (prove! (and (not (get-in target [:fields local]))
                 (= ["secret-leaf-id" (ids/primitive-fn-id :uuid)]
                    (mapv (get-in target [:fields port]) [:name :type-fn-id]))
                 (not-any? #(= [port] (:projection-path %)) rows)))
    (assoc frame :members (mapv #(if (= port (:slot-id %))
                                   (assoc % :id (ids/fn-slot-id input local) :slot-id local) %) members)
           :routes rows :slots {local field} :events [stamp] :edits edits
           :adapter-stamps (zipmap (map :id rows) (repeat stamp)))))


(defn- transitions
  [{:keys [target projected origins]} edits stamp]
  (mapv (fn [[id edit]]
          (let [row (get-in target [:by-id id])
                prior (last (sort-by :created-at (projected id)))
                next-row (merge row edit)
                address (juxt (juxt :fn-id :scope-path) :target-path)]
            (prove! (and (= "ref" (:expression-kind row))
                         (= (:ref-fn-id row) (:ref-fn-id prior)) (= (address row) (address prior))
                         (neg? (compare (:created-at prior) (:created-at stamp)))
                         (or (= (address row) (address next-row)) (not (origins (address next-row))))))
            {:transition (ordinary/projection-version stamp (dissoc next-row :org-id :author-id :author-label))}))
        (sort-by key edits)))


(defn- deletion-analysis
  [trusted target owner]
  (let [frozen (view/collect-frozen owner target)
        parts (scopes/cleanup-partitions frozen owner)]
    (prove! (seq parts))
    (:analysis (compile/analyze-stored (assoc frozen ::scopes/partitions parts) owner trusted))))


(defn- boundary-read
  "A verified nested command already owns its internal projections.
   Stop at its input only if every original physical read still matches."
  [graph target uses arguments {:keys [address path]}]
  (let [[[_ via] [slot]] address
        id (get-in target [:by-id (peek via) :ref-fn-id])
        k (peek path)
        location #(scoped/replay-address uses [(:uses %) [(:slot-id %)]])
        selected (set (filter #(= via (vec (take (count via) (first (location %))))) (arguments k)))
        nested (if (= k :default) (routes/captured-readers graph id k) (routes/usage-readers graph id [k]))
        expected (set (for [site nested :let [[suffix field] (location site)]] [(into via suffix) field]))
        steps (vec (keep (fn [[edge item]] (when-not (= [edge item] (:path (uses item))) edge))
                         (partition 2 1 (conj via nil))))
        site {:fn-id id :slot-id slot :uses steps}]
    (prove! (and (seq nested) (= (count nested) (count selected) (count expected))
                 (= expected (set (map location selected))) (= [via [slot]] (location site))))
    (update arguments k #(conj (set (remove selected %)) site))))


(defn- cleanup-default?
  [graph sites]
  (let [branch (partial ids/fn-id "storage.branches")
        step (branch :_branch-chain-step)
        matcher (secret :_rotate-secret-binding-matches?)]
    (and (routes/branch-state-keys? graph)
         (every? #(routes/branch-state-default? graph %) sites)
         (= (set (map branch [:_branch-chain-cur-chain :_branch-chain-cur-id :_branch-chain-result]))
            (set (map :fn-id sites)))
         (every? #(and (= (ids/slot-id (ids/fn-id "core.collections" :get) :default) (:slot-id %))
                       (#{[step] [matcher step]} (mapv (fn [callback] (nth callback 2)) (:callbacks %)))) sites))))


(defn- deletion-model
  [graph target uses analysis model]
  (let [expected #{[(secret :_delete-secret-usages) :target-fn-id]
                   [(secret :_delete-secret-apply-do-storage-cleanup) :default]
                   [(secret :_delete-secret-apply-do-vault-cleanup) :default]}
        boundary (fn [{:keys [address path]}]
                   [(get-in target [:by-id (peek (second (first address))) :ref-fn-id]) (peek path)])
        fields (filter #(expected (boundary %)) (:fields (public/command-fields deletion analysis)))]
    (prove! (= (zipmap expected (repeat 1)) (frequencies (map boundary fields))))
    (let [arguments (reduce (partial boundary-read graph target uses) (:arguments model) fields)
          defaults (group-by (comp boolean seq :callbacks) (:default arguments))]
      ;; Both branch state keys exist. The fallback can only be observed
      ;; through the URI parser or the already verified cleanup boundaries.
      (prove! (cleanup-default? graph (defaults true)))
      (assoc model :arguments (assoc arguments :default (set (defaults false)))))))


(defn- usage-list
  "The count accepts a collection, but rendering each usage requires
   the actual list. Retain the list reader's existing field identity."
  [{:keys [input members routes] :as frame} target writer]
  (let [prior (one (:target-path writer))
        port (one (for [row routes
                        :when (= [prior] (:projection-path row))
                        :let [slot (one (:target-path row))]
                        :when (= (ids/primitive-fn-id :sequence) (get-in target [:fields slot :type-fn-id]))]
                    slot))]
    (prove! (and (= (secret :_delete-secret-usages) (:ref-fn-id writer))
                 (= "usages" (get-in target [:fields port :name]))
                 (false? (get-in target [:fields port :required]))
                 (not= prior port)))
    (-> frame
        (assoc-in [:edits (:id writer)] {:target-path [port]})
        (assoc :members (mapv #(if (= prior (:slot-id %))
                                 (assoc % :id (ids/fn-slot-id input port) :slot-id port) %) members)
               :routes (mapv #(if (= [prior] (:projection-path %)) (assoc % :projection-path [port]) %) routes)))))


(defn- replay
  [{:keys [graph target histories origins projected member-events] :as ctx} plan
   {:keys [family analyze add-frame install resolve-plan checked? trusted]} owner issues]
  (let [delete? (= owner deletion)
        analyze (if delete? (partial deletion-analysis trusted) analyze)
        writers (mapv #(get-in target [:by-id (:id %)]) issues)
        by-name (into {} (map #(vector (get-in target [:fields (first (:target-path %)) :name]) %)) writers)
        input (get-in target [:fns owner :input-type-fn-id])
        clause (one (remove (set writers) (get-in target [:bindings owner])))
        items (get-in graph [:items-by-binding (:id clause)])
        model (activation ctx family owner writers)
        stamp (:stamp model)
        uses (command-paths ctx items stamp)
        members (mapv (fn [position name]
                        (let [slot (first (:target-path (by-name name)))]
                          {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot :position position}))
                      (range 1 5) (if delete? ["fn-row" "parsed" "secret-leaf-id" "usages"] ["fn-row" "secret-path" "parsed" "secret-leaf-id"]))
        frame {:owner owner :input input :members members}]
    (prove! (and (= 1 (count (get-in target [:members input])))
                 (every? #(and (:slot-id %) (not (member-events (:id %)))) members)
                 (= (if delete? [:request :default :limit :target-fn-id :storage-query] [:request :default :limit :storage-query]) (mapv :ext-name (:entries model)))
                 (= (if delete? [nil nil nil nil true] [nil nil nil true]) (mapv :captured? (:entries model)))
                 (every? #(and (seq (get-in histories [:binding (:id %)]))
                               (= [] (:scope-path %)) (= "ref" (:expression-kind %))
                               (= (:id %) (origins [[owner []] (:target-path %)]))) writers)))
    (let [initial (analyze (add-frame target frame) owner)
          _ (prove! (= :checked (:status initial)))
          rows (writer-routes owner uses initial (:reads model))
          linked-frame (cond-> (assoc frame :routes rows)
                         delete? (usage-list target (by-name "usages")))
          linked (analyze (add-frame target linked-frame) owner)
          _ (prove! (= :checked (:status linked)))
          labels (public-arguments owner uses linked (if delete? (deletion-model graph target uses linked model) model))
          guarded (guarded-frame target (assoc frame :routes (into rows labels)) writers items stamp)
          final (if delete? (usage-list guarded target (by-name "usages")) guarded)
          versions (transitions ctx (:edits final) stamp)]
      (prove! (and (not-any? #(or (projected (:id %)) (origins [[owner (:scope-path %)] (:target-path %)]))
                             (:routes final))
                   (not-any? #(member-events (:id %)) (:members final))))
      (let [result (install target plan (cons final versions) issues)
            after (resolve-plan result)]
        (when (and after (if delete?
                           (let [a (analyze (:target after) owner)
                                 fields (get-in a [:public-input :root :fields])]
                             (and (= :checked (:status a)) (= 5 (count fields))
                                  (= (set (map :ext-name (:entries model))) (set (map :name fields)))
                                  (= #{:storage-query :target-fn-id} (set (map :name (filter :required fields))))))
                           (checked? after owner))) result)))))


(defn- equivalent-command?
  [{:keys [installed original target stock]} owner]
  (let [normalize (fn [model fields]
                    (let [rows (get model 3)
                          named (mapv (fn [{:keys [slot-id id] :as row}]
                                        (let [label (get-in fields [slot-id :name])]
                                          (when (and (string? label) (= id (ids/binding-id owner slot-id)))
                                            (assoc (dissoc row :id) :slot-id label)))) rows)]
                      (when (and (seq rows) (every? some? named) (= (count named) (count (set (map :slot-id named)))))
                        (assoc model 3 (sort-by :slot-id named)))))
        prior (normalize (original owner) (:fields stock))
        current (normalize (installed owner) (:fields target))]
    (and prior current (migration/same-edn? prior current))))


(defn- installed-command
  [{:keys [target] :as ctx} plan ops owner]
  (let [issues (filterv #(= [:cross-reference-input owner]
                            [(:code %) (get-in target [:by-id (:id %) :fn-id])]) (:exceptions plan))]
    (or (when (and (= 4 (count issues)) (equivalent-command? ctx owner))
          (try
            (replay ctx plan ops owner issues)
            (catch clojure.lang.ExceptionInfo e
              (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data e))) (throw e)))))
        plan)))


(def ^:private storage (secret :_delete-secret-apply-do-storage-cleanup))
(def ^:private vault (secret :_delete-secret-apply-do-vault-cleanup))


(defn- cleanup-model
  "The binding filter acquired the parsed-id comparison after both
   callers were created. Only the new operand can date those routes."
  [{:keys [graph root histories timeline] :as ctx} family owner]
  (let [filter-id (secret :_rotate-secret-binding-matches?)
        binding (one (get-in graph [:bindings-by-fn filter-id]))
        item (one (filter #(zero? (:position %)) (get-in graph [:items-by-binding (:id binding)])))
        stamp (last (sort-by :created-at (get-in histories [:item (:id item)])))
        nodes (family owner)
        model (observed graph owner [])
        at (:graph @timeline)]
    (prove! (and (nodes filter-id) (revisions/single-root-event root [stamp])
                 (= (:id binding) (:binding-id stamp))
                 (= (:id item) (:item-id stamp))
                 (= 0 (:position stamp))
                 (= (secret :_item-fn-id-eq-parsed?) (:ref-fn-id item) (:ref-fn-id stamp))
                 (every? (:reader-isolated? @timeline) (filter (:fn-map graph) nodes))))
    (let [cuts (subseq (revisions/closure-cuts ctx nodes) >= (:created-at stamp))]
      (prove! (and (= (:created-at stamp) (first cuts))
                   (every? #(= model (observed (at %) owner [])) cuts))))
    (assoc model :stamp stamp)))


(defn- cleanup-owner?
  [{:keys [installed original target] :as ctx} owner writer]
  (if (= storage owner)
    (let [slot (one (:target-path writer))]
      (and (= "parsed" (get-in target [:fields slot :name]))
           (= [(hash-map :id (ids/binding-id owner slot) :fn-id owner :slot-id slot :value-present false)]
              (get-in installed [owner 3]))
           (migration/same-edn? (assoc (installed owner) 3 []) (original owner))))
    (and (= vault owner) (= (secret :_delete-secret-path) (:ref-fn-id writer))
         (equivalent-command? ctx owner))))


(defn- cleanup-frame
  [{:keys [target root histories member-events origins projected list-paths] :as ctx}
   {:keys [family analyze add-frame]} owner issue]
  (let [writer (get-in target [:by-id (:id issue)])
        slot (one (:target-path writer))
        input (get-in target [:fns owner :input-type-fn-id])
        start (count (get-in target [:members input]))
        event (revisions/single-root-event root (get-in histories [:binding (:id writer)]))
        _ (prove! (and event (cleanup-owner? ctx owner writer)
                       (= [] (:scope-path writer)) (= (:id writer) (origins [[owner []] [slot]]))))
        {:keys [entries arguments stamp]} (cleanup-model ctx family owner)
        names (mapv :ext-name entries)
        ports (cond-> (into {} (map (juxt :ext-name :slot-id)) entries)
                (= storage owner) (assoc :parsed slot))
        member (fn [position id] {:id (ids/fn-slot-id input id) :fn-id input :slot-id id :position position})
        members (mapv member (iterate inc start) (distinct (cons slot (map ports names))))
        frame {:owner owner :input input :members members :events [stamp]}
        initial (assoc frame :members [(member start slot) (member (inc start) (:default ports))])
        analysis (analyze (add-frame target initial) owner)]
    (prove! (and (= :checked (:status analysis))
                 (neg? (compare (:created-at event) (:created-at stamp)))
                 (= (if (= storage owner) [:parsed :storage-query :default] [:fn-row :default :parsed :storage-query]) names)
                 (= [:default] (mapv :ext-name (filter :optional? entries)))
                 (cleanup-default? (:graph ctx) (:default arguments))
                 (not-any? #(member-events (:id %)) members)))
    (let [{:keys [fields links]} (public/command-fields owner analysis)
          grouped (group-by (comp peek :path) fields)
          rows (vec (for [k names :when (not= :default k)
                          :let [addresses (set (map #(paths/terminal links @list-paths owner %) (arguments k)))
                                exposed (set (map :address (grouped k)))
                                _ (prove! (= exposed addresses))]
                          [[_ via] path] (sort addresses) :when (seq via)]
                      (paths/project owner (ports k) [via path])))]
      (prove! (and (= (set names) (set (keys grouped))) (= 3 (count rows))
                   (not-any? #(or (projected (:id %)) (origins [[owner (:scope-path %)] (:target-path %)])) rows)))
      (assoc frame :routes rows :adapter-stamps (zipmap (map :id rows) (repeat stamp))))))


(defn- installed-cleanups
  [{:keys [target] :as ctx} plan {:keys [install analyze resolve-plan] :as ops}]
  (let [issues (group-by #(get-in target [:by-id (:id %) :fn-id])
                         (filter #(= :cross-reference-input (:code %)) (:exceptions plan)))
        owners [storage vault]]
    (or (when (every? #(= 1 (count (issues %))) owners)
          (try
            (let [frames (mapv #(cleanup-frame ctx ops % (one (issues %))) owners)
                  result (install target plan frames (mapcat issues owners))
                  after (:target (resolve-plan result))]
              (when (and after (every? #(= :checked (:status (analyze after %))) owners)) result))
            (catch clojure.lang.ExceptionInfo e
              (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data e))) (throw e)))))
        plan)))


(defn installed
  [ctx plan ops]
  (let [rotate-plan (installed-command ctx plan ops rotate)
        current (if (identical? plan rotate-plan) ctx ((:resolve-plan ops) rotate-plan))
        cleanups (installed-cleanups current rotate-plan ops)
        after (if (identical? cleanups rotate-plan) current ((:resolve-plan ops) cleanups))]
    (installed-command after cleanups ops deletion)))
