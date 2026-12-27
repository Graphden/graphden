(ns graphden.input.offline-secret-commands
  "Recover the lazy lookup guards and shared arguments of installed secret commands."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-inputs :as public]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private secret (partial ids/fn-id "app.secrets"))
(def ^:private rotate (secret :_rotate-secret-data))
(def ^:private choice (ids/fn-id "core.logic" :if))
(def ^:private present (ids/fn-id "core.logic" :some?))


(defn- observed
  [graph owner writers]
  (let [entries (surface/public-free-entries owner graph)]
    {:entries (mapv #(select-keys % [:slot-id :ext-name :captured? :via :optional?]) entries)
     :arguments (into {} (for [{:keys [ext-name captured?]} entries]
                           [ext-name (set (if captured?
                                            (routes/captured-readers graph owner ext-name)
                                            (:readers (routes/supplied-reader-ownership graph owner ext-name))))]))
     :reads (into {} (map (fn [row] [(first (:target-path row)) (set (paths/original-reads graph row))])) writers)}))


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


(defn- parsed-id
  [target]
  (let [reader (secret :_anon-275745ad569395fa)
        getter (ids/fn-id "core.collections" :get)
        lookup (secret :_parsed-fn-row)
        entity (ids/fn-id "web.crud" :get-entity)
        read-at #(paths/local-row target reader (ids/slot-id getter %))
        row (read-at :coll)]
    (prove! (and (= [entity] (get-in target [:fns lookup :parent-ids]))
                 (= reader (:ref-fn-id (paths/local-row target lookup (ids/slot-id entity :id))))
                 (= [getter] (get-in target [:fns reader :parent-ids]))
                 (= [:fn-id nil] (mapv (comp :value read-at) [:key :default]))
                 (every? (comp :value-present read-at) [:key :default])
                 (= "projection" (:expression-kind row)) (= [] (:projection-scope-path row))
                 (= 1 (count (:projection-path row)))))
    {:ref-fn-id reader :projection-path (:projection-path row)}))


(defn- guarded-frame
  [target {:keys [owner input members] :as frame} writers items stamp]
  (let [writer (fn [id] (one (filter #(= (secret id) (:ref-fn-id %)) writers)))
        leaf (writer :_secret-leaf-fn-id)
        port (first (:target-path leaf))
        local (migration/derived-id :lexical-field (:id leaf))
        ;; Keep the nullable result private. The original UUID check is
        ;; still demanded at the predicate, after the presence test.
        field {:id local :name "secret-leaf-id" :required false :type-fn-id (ids/primitive-fn-id :any)}
        parsed (first (:target-path (writer :_rotate-secret-parsed)))
        change (fn [position name source reader]
                 (let [{:keys [id binding-id ref-fn-id]} (one (filter #(= position (:position %)) items))
                       row (get-in target [:by-id id])]
                   (prove! (and (= (secret name) ref-fn-id (:ref-fn-id row))
                                (= [] (:scope-path row)) (= "ref" (:expression-kind row))
                                (= (:fn-id row) (get-in target [:by-id binding-id :ref-fn-id]))))
                   [id (guard owner [binding-id id] ref-fn-id source reader)]))
        changes (into {} [(change 0 :_delete-secret-not-found? parsed (parsed-id target))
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


(defn- replay
  [{:keys [graph target histories origins projected member-events] :as ctx} plan
   {:keys [family analyze add-frame install resolve-plan checked?]} issues]
  (let [writers (mapv #(get-in target [:by-id (:id %)]) issues)
        by-name (into {} (map #(vector (get-in target [:fields (first (:target-path %)) :name]) %)) writers)
        input (get-in target [:fns rotate :input-type-fn-id])
        clause (one (remove (set writers) (get-in target [:bindings rotate])))
        items (get-in graph [:items-by-binding (:id clause)])
        model (activation ctx family rotate writers)
        stamp (:stamp model)
        uses (command-paths ctx items stamp)
        members (mapv (fn [position name]
                        (let [slot (first (:target-path (by-name name)))]
                          {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot :position position}))
                      (range 1 5) ["fn-row" "secret-path" "parsed" "secret-leaf-id"])
        frame {:owner rotate :input input :members members}]
    (prove! (and (= 1 (count (get-in target [:members input])))
                 (every? #(and (:slot-id %) (not (member-events (:id %)))) members)
                 (= [:request :default :limit :storage-query] (mapv :ext-name (:entries model)))
                 (= [nil nil nil true] (mapv :captured? (:entries model)))
                 (every? #(and (seq (get-in histories [:binding (:id %)]))
                               (= [] (:scope-path %)) (= "ref" (:expression-kind %))
                               (= (:id %) (origins [[rotate []] (:target-path %)]))) writers)))
    (let [initial (analyze (add-frame target frame) rotate)
          _ (prove! (= :checked (:status initial)))
          rows (writer-routes rotate uses initial (:reads model))
          linked (analyze (add-frame target (assoc frame :routes rows)) rotate)
          _ (prove! (= :checked (:status linked)))
          labels (public-arguments rotate uses linked model)
          final (guarded-frame target (assoc frame :routes (into rows labels)) writers items stamp)
          versions (transitions ctx (:edits final) stamp)]
      (prove! (and (not-any? #(or (projected (:id %)) (origins [[rotate (:scope-path %)] (:target-path %)]))
                             (:routes final))
                   (not-any? #(member-events (:id %)) (:members final))))
      (let [result (install target plan (cons final versions) issues)
            after (resolve-plan result)]
        (when (and after (checked? after rotate)) result)))))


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


(defn- installed-rotation
  [{:keys [target] :as ctx} plan ops]
  (let [issues (filterv #(= [:cross-reference-input rotate]
                            [(:code %) (get-in target [:by-id (:id %) :fn-id])]) (:exceptions plan))]
    (or (when (and (= 4 (count issues)) (equivalent-command? ctx rotate))
          (try
            (replay ctx plan ops issues)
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


(defn- cleanup-default?
  [sites]
  (let [branch (partial ids/fn-id "storage.branches")
        step (branch :_branch-chain-step)
        matcher (secret :_rotate-secret-binding-matches?)]
    (and (= (set (map branch [:_branch-chain-cur-chain :_branch-chain-cur-id :_branch-chain-result]))
            (set (map :fn-id sites)))
         (every? #(and (= (ids/slot-id (ids/fn-id "core.collections" :get) :default) (:slot-id %))
                       (#{[step] [matcher step]} (mapv (fn [callback] (nth callback 2)) (:callbacks %)))) sites))))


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
                 (cleanup-default? (:default arguments))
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
  (let [result (installed-rotation ctx plan ops)]
    (installed-cleanups (if (identical? plan result) ctx (merge ctx ((:resolve-plan ops) result))) result ops)))
