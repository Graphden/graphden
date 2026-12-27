(ns graphden.input.offline-component-inputs
  "Recover the input record shared by the getters in stock component views."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.list-builder :as lists]
    [graphden.input.list-constructor-receipt :as receipt]
    [graphden.input.migration :as migration]
    [graphden.input.offline-forwarded-inputs :as forwarded]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as read-view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.ui.migration-targets :as targets]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private views
  {targets/recents-root #{"state" "inputs"}
   (targets/catalog :root-view) #{"inputs"}
   (targets/account :_root-base-view) #{"state" "theme"}})


(defn- catalog-edit
  "Each chapter receives one run from partition-by. The inner map must
   consume that run instead of the collection of all runs."
  [graph]
  (let [owner (targets/catalog :_section-rows)
        slot (ids/slot-id owner :run)
        coll (ids/slot-id (ids/fn-id "core.hof" :map) :coll)
        id (ids/binding-id owner coll)
        field (get-in graph [:slot-map slot])
        reader (one (:readers (routes/supplied-reader-ownership graph owner :run)))
        edit (fn [row]
               (prove! (= [owner [] [coll] nil false (:type-fn-id field)]
                          (mapv row [:fn-id :scope-path :target-path :expression-kind :value-present :type-override-fn-id])))
               (assoc row :expression-kind "projection" :projection-scope-path [] :projection-path [slot]))]
    (prove! (and (= coll (:source-slot-id field)) (= (targets/catalog :_catalog-lessons) (:type-fn-id field))
                 (= [owner slot [] []] (mapv reader [:fn-id :slot-id :uses :callbacks]))))
    [id edit]))


(defn- catalog-run
  [plan graph]
  (let [[id edit] (catalog-edit graph)]
    (-> plan
        (update-in [:additions :input-binding] changes/revise :id id edit)
        (update-in [:additions :input-binding-version] changes/revise :input-binding-id id edit))))


(defn- menu-builder
  [index]
  (let [owner (targets/account :_account-menu-common-rows)
        field (ids/slot-id (ids/fn-id "core.collections" :list) :items)
        row (one (get-in index [:bindings owner]))
        origin (lists/origin owner field (:id row))
        builder (:builder-id origin)
        items (get-in index [:bindings builder])
        fragment (assoc origin :tail :append-only :resolved-identity? true :items items)
        signature #(receipt/receipt fragment (ids/primitive-fn-id :any) (ids/primitive-fn-id :sequence) %)]
    (prove! (and (= [owner [] [field] "ref" builder] (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
                 (= 2 (count items))
                 (= (set (map targets/account [:settings-row :organization-row])) (set (map :ref-fn-id items)))))
    [builder (signature [:list :any]) (signature '[:list a])]))


(defn- common-rows
  "Keep the inferred element type of both menu buttons through the generated list."
  [plan index]
  (let [[builder prior inferred] (menu-builder index)
        refine (fn [f]
                 (prove! (= prior (:constraint f)))
                 (assoc f :constraint inferred))]
    (-> plan
        (update-in [:additions :fn] changes/revise :id builder refine)
        (update-in [:additions :fn-version] changes/revise :fn-id builder refine))))


(defn- getter-fields
  [index owner writers]
  (let [input (get-in index [:fns owner :input-type-fn-id])
        start (inc (reduce max -1 (map :position (get-in index [:members input]))))]
    (mapv (fn [label position]
            (let [slots (mapv #(paths/slot index (:ref-fn-id %) label) writers)
                  field (first (sort slots))
                  shape #(select-keys (get-in index [:fields %]) [:type-fn-id :required :org-id :name])]
              (prove! (and (uuid? field) (apply = (map shape slots))))
              {:member {:fn-id input :slot-id field :id (ids/fn-slot-id input field) :position position}
               :rows (mapv (fn [writer slot] (paths/project owner field [[(:id writer)] [slot]])) writers slots)}))
          ["input" "default"] [start (inc start)])))


(defn- projected-reads
  [idx owner slot]
  (filter #(and (= [slot] (:projection-path %)) (seq (:scope-path %)))
          (get-in idx [:bindings owner])))


(defn- without-captures
  "Reconstruct the original proof even if an earlier stage already installed
   a subset. Remove only its memberships and scoped reads from the proof index."
  [index writers]
  (reduce (fn [idx {:keys [fn-id slot-id]}]
            (let [input (get-in idx [:fns fn-id :input-type-fn-id])
                  reads (projected-reads idx fn-id slot-id)]
              (-> idx
                  (update-in [:members input] #(filterv (fn [m] (not= slot-id (:slot-id m))) %))
                  (update :by-id #(apply dissoc % (map :id reads))))))
          index writers))


(defn- restore
  [source plan {:keys [births latest graph cuts] :as history} original trusted writers pending]
  (let [index (ordinary/index-target source plan)
        grouped (group-by :fn-id writers)
        birth (one (set (map births (keys views))))
        before (graph latest)
        trace (partial ordinary/stable-value-readers (fn [_ reader] (seq (:uses reader))))
        prior (remove (comp pending :id) writers)
        proof-index (without-captures index prior)
        claims (original #(ordinary/inherited-capture-claims source proof-index history trace writers))]
    (prove! (and (contains? cuts birth) (= (set (keys views)) (set (keys grouped)))
                 (every? #(and (= #{:input :default} (:inputs %)) (empty? (:heirs %))) claims)
                 (= views (update-vals (group-by :owner claims) #(set (map :name %))))))
    (let [captured (ordinary/install-group source plan (filterv (comp pending :writer) claims) (constantly true))
          _ (prove! captured)
          captured-index (ordinary/index-target source captured)
          edits (vec (mapcat #(getter-fields captured-index % (grouped %)) (sort (keys grouped))))
          prepared (-> (original #(catalog-run captured before)) (common-rows index))
          candidate (changes/install source prepared index edits (keys views) :component-member-version)
          at (revisions/structured-target-at source candidate)]
      (doseq [cut (subseq cuts >= birth)]
        (let [current (ordinary/index-target (at cut) {})
              storage (assoc current :bindings (:by-id current))
              g (graph cut)]
          (prove! (= (get-in before [:slot-map (ids/slot-id (targets/catalog :_section-rows) :run)])
                     (get-in g [:slot-map (ids/slot-id (targets/catalog :_section-rows) :run)])))
          (doseq [{:keys [owner member reads]} claims]
            (prove! (= (:slot-id member) (paths/slot current owner (get-in current [:fields (:slot-id member) :name]))))
            (prove! (= (set (map :id reads)) (set (map :id (projected-reads current owner (:slot-id member))))))
            (doseq [r reads]
              (prove! (= r (select-keys (get-in current [:by-id (:id r)]) (keys r))))))
          (doseq [id (concat (map :writer claims) (map :id (mapcat :reads claims)) (map :id (mapcat :rows edits)))]
            (inputs/validate-row! storage (get-in current [:by-id id])))
          (doseq [owner (keys views)]
            (prove! (forwarded/checked? g current owner :public {} original trusted)))))
      candidate)))


(defn replay
  "Validate all three component view interfaces at every shipped revision."
  [source plan history original trusted]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        writers (filterv #(views (:fn-id %)) (:binding source))]
    (if (and (:graph history) (= 5 (count writers)) (some (comp pending :id) writers) (= 1 (count (:branch source))))
      (try
        (restore source plan history original trusted writers pending)
        (catch clojure.lang.ExceptionInfo error
          (let [type (:type (ex-data error))]
            (if (or (= ::paths/unsupported type)
                    (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"} (some-> type namespace)))
              plan
              (throw error)))))
      plan)))


(defn- installed-menu
  [{:keys [stock target graph] :as ctx} plan
   {:keys [candidate install resolve-plan contract isolated ordered?]}]
  (let [owner (targets/account :_root-base-view)
        issues (filterv #(and (= :cross-reference-input (:code %))
                              (= owner (get-in target [:by-id (:id %) :fn-id]))) (:exceptions plan))]
    (if (seq issues)
      (let [parent (one (get-in target [:fns owner :parent-ids]))
            [builder prior inferred] (menu-builder target)
            fields (set (for [issue issues
                              :let [row (get-in target [:by-id (:id issue)])]]
                          (get-in target [:fields (one (:target-path row)) :name])))
            owners [parent owner]
            frames (mapv candidate owners)
            comparable (assoc-in target [:fns builder :constraint] inferred)]
        ;; An installed builder can have several historical arities. Compare
        ;; its current signature to the package without rewriting any version.
        (prove! (and (= 2 (count issues)) (= fields (views owner)) (every? some? frames)
                     (= #{owner} (set (get-in graph [:children-by-fn parent])))
                     (empty? (get-in graph [:children-by-fn owner]))
                     (= prior (get-in target [:fns builder :constraint]))
                     (= inferred (get-in stock [:fns builder :constraint]))
                     (= (contract stock builder) (contract comparable builder))
                     (isolated (assoc ctx :target comparable) owner)
                     (not-any? (comp seq :edits) frames)))
        (let [result (install target plan frames issues)
              after (:target (resolve-plan result))]
          (prove! (and after (every? #(and (= (contract stock %) (contract after %))
                                           (ordered? after %)) owners)))
          result))
      plan)))


(defn replay-installed-menu
  "Restore both installed account view interfaces with the local list history."
  [ctx plan ops]
  (try
    (installed-menu ctx plan ops)
    (catch clojure.lang.ExceptionInfo error
      (if (= ::paths/unsupported (:type (ex-data error))) plan (throw error)))))


(defn- envelope-labels
  [stock owner writer]
  (let [rows (remove #(= (:id writer) (:id %)) (get-in stock [:bindings owner]))]
    (prove! (= ["default" "input"] (sort (map :public-name rows))))
    (mapv (fn [row]
            (let [slot (paths/slot stock (:ref-fn-id writer) (:public-name row))]
              (prove! (= [owner [(:id writer)] [slot] true false nil]
                         (mapv row [:fn-id :scope-path :target-path :public-root :value-present :expression-kind])))
              (select-keys row [:id :fn-id :scope-path :target-path :public-root :public-name :value-present])))
          rows)))


(defn- lexical-labels
  "The package can name a lexical copy of the input record. Recover the
   original direct writer only if the copy exists solely to forward it."
  [stock owner writer stock-field]
  (let [row (get-in stock [:by-id (:id writer)])
        [copy] (:target-path row)
        relay (paths/local-row stock owner stock-field)
        ports (remove #{relay row} (get-in stock [:bindings owner]))
        shape #(select-keys (get-in stock [:fields %]) [:type-fn-id :required])]
    (prove! (and (= [copy] (:target-path row)) (uuid? copy) (not= copy stock-field) (= (shape copy) (shape stock-field))
                 (= ["projection" [] [copy]] (mapv relay [:expression-kind :projection-scope-path :projection-path]))
                 (= 2 (count ports))))
    (mapv (fn [k]
            (let [field (paths/slot stock (:ref-fn-id writer) k)
                  port (one (filter #(= [field] (:target-path %)) ports))]
              (prove! (= ["projection" [(:id writer)] [] [field]]
                         (mapv port [:expression-kind :scope-path :projection-scope-path :projection-path])))
              {:fn-id owner :id (migration/derived-id :envelope-label owner (:id writer) field) :scope-path [(:id writer)] :target-path [field]
               :public-name k :public-root true :value-present false}))
          ["input" "default"])))


(defn- envelope-captures
  [{:keys [graph target list-paths member-events]} parent family fallback position]
  (let [callbacks (filter #(= ["candidate"] (get-in graph [:fn-map % :lambda-params])) family)
        owner (if fallback parent (when (seq callbacks) (one callbacks)))]
    (when owner
      (let [k (if fallback :default :candidate)
            input (get-in target [:fns owner :input-type-fn-id])
            field (or fallback (paths/slot target owner "candidate"))
            sites (or (seq (:readers (routes/supplied-reader-ownership graph owner k)))
                      (routes/captured-readers graph owner k))
            ports (for [{:keys [slot-id uses]} sites :when (seq uses)]
                    (scoped/replay-address @list-paths [uses [slot-id]]))
            member {:id (ids/fn-slot-id input field) :fn-id input :slot-id field :position position}]
        (prove! (and (seq ports)
                     (if fallback
                       (and (not (member-events (:id member))) (every? #(= field (:slot-id %)) sites))
                       (and (empty? (get-in graph [:children-by-fn owner]))
                            (= [field] (map :slot-id (remove #(seq (:uses %)) sites)))))))
        (cond-> {:owner owner :input input :routes (mapv #(paths/project owner field %) (distinct ports))}
          fallback (assoc :members [member]))))))


(defn- envelope-stamp
  "The package may have installed list descriptors after their consumers.
   Wait for both the last reader edit and the first version of every type."
  [{:keys [source root target] :as ctx} owner family]
  (let [dependencies (set (keys (:fns (read-view/collect-frozen owner target))))
        versions (filter #(and (= root (:branch-id %)) (dependencies (:fn-id %))) (:fn-version source))
        order (juxt :created-at :id)
        births (map #(first (sort-by order %)) (vals (group-by :fn-id versions)))]
    (last (sort-by order (concat births (revisions/closure-events ctx family))))))


(defn- section-frame
  [{:keys [target stock graph list-paths]} stamp]
  (let [owner (targets/catalog :_section-rows)
        input (get-in target [:fns owner :input-type-fn-id])
        coll (ids/slot-id (ids/fn-id "core.hof" :map) :coll)
        writer (paths/local-row target owner coll)
        run (paths/slot target owner "run")
        slot (paths/slot stock owner "inputs")
        member {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot
                :position (inc (reduce max -1 (map :position (get-in target [:members input]))))}
        {:keys [uses slot-id]} (one (routes/captured-readers graph owner :inputs))
        port (scoped/replay-address @list-paths [uses [slot-id]])
        route (paths/project owner slot port)
        edit {:expression-kind "projection" :projection-scope-path [] :projection-path [run]}
        proof (one (projected-reads stock owner slot))]
    (prove! (and (= slot slot-id) (= port ((juxt :scope-path :target-path) proof))
                 (= run (ids/slot-id owner :run))
                 (= (:id writer) (ids/binding-id owner coll))
                 (empty? (get-in graph [:children-by-fn owner]))
                 (= [slot] (:projection-path proof))
                 (= edit (select-keys (get-in stock [:by-id (:id writer)]) (keys edit)))))
    (let [[id change] (catalog-edit graph)]
      (prove! (= id (:id writer)))
      (change writer))
    {:owner owner :input input :members [member] :routes [route] :events [stamp]
     :adapter-stamps {(:id route) stamp} :edits {(:id writer) edit}
     :transition (ordinary/projection-version stamp (merge (dissoc writer :author-id :author-label) edit))}))


(defn- section-port
  [target section [via port :as address]]
  (let [route (first (:routes section))
        n (- (count via) (count (:scope-path route)))]
    (if (and (pos? n) (= (:owner section) (get-in target [:by-id (nth via (dec n)) :ref-fn-id]))
             (= port (:target-path route)) (= (subvec via n) (:scope-path route)))
      [(subvec via 0 n) (:projection-path route)]
      address)))


(defn- envelope-frames
  [{:keys [graph stock target root projected member-events list-paths origins] :as ctx}
   {:keys [closure analyze add-frame]} {owner :fn-id [field] :target-path :as writer}]
  (let [parent (one (get-in target [:fns owner :parent-ids]))
        input (get-in target [:fns parent :input-type-fn-id])
        member {:id (ids/fn-slot-id input field) :fn-id input :slot-id field
                :position (inc (reduce max -1 (map :position (get-in target [:members input]))))}
        family (closure owner)
        _ (prove! (seq family))
        stamp (envelope-stamp ctx owner family)
        sites (paths/original-reads graph writer)
        ports (mapv (fn [{:keys [uses slot-id]}] (scoped/replay-address @list-paths [uses [slot-id]])) sites)
        section (when (= owner (targets/catalog :root-view)) (section-frame ctx stamp))
        getter (when section (getter-fields target owner [writer]))
        reads (mapv #(paths/project parent field (if section (section-port target section %) %)) (distinct ports))
        stock-field (paths/slot stock parent "inputs")
        lexical? (not= field stock-field)
        labels (cond
                 section (mapcat :rows getter)
                 lexical? (lexical-labels stock owner writer stock-field)
                 :else (do (prove! (= [field] (get-in stock [:by-id (:id writer) :target-path])))
                           (envelope-labels stock owner writer)))
        entries (surface/public-free-entries parent graph)
        names (mapv :ext-name entries)
        extra (when lexical? (envelope-captures ctx parent family (:slot-id (second entries)) (inc (:position member))))
        rows (concat reads labels (:routes extra) (:routes section))
        shape (juxt :scope-path :target-path :projection-path :projection-scope-path)
        expected (projected-reads stock parent stock-field)]
    (prove! (and (= #{owner} (get-in graph [:children-by-fn parent]))
                 (= [:input :default] (mapv :ext-name (surface/public-free-entries owner graph)))
                 (contains? #{[:inputs] [:inputs :default]} names)
                 (empty? (get-in graph [:children-by-fn owner]))
                 (= writer (one (get-in target [:bindings owner])))
                 (= field (:slot-id (first entries)))
                 (= (select-keys (get-in stock [:fields stock-field]) [:type-fn-id :required])
                    (select-keys (get-in target [:fields field]) [:type-fn-id :required]))
                 (not-any? #(member-events (:id %)) (concat [member] (map :member getter) (:members section)))
                 (every? (fn [id]
                           (when-let [event (revisions/single-root-event root (projected id))]
                             (neg? (compare (:created-at event) (:created-at stamp)))))
                         (keys (:edits section)))
                 (not-any? #(= field (:slot-id %)) (get-in target [:members input]))
                 (seq sites) (= (frequencies (map #(shape (assoc % :projection-path [stock-field])) reads)) (frequencies (map shape expected)))
                 (revisions/single-root-event root [stamp])
                 (every? (fn [id]
                           (when-let [event (revisions/single-root-event root (projected id))]
                             (not (pos? (compare (:created-at event) (:created-at stamp))))))
                         (set (mapcat :scope-path rows)))
                 (not-any? #(or (projected (:id %)) (origins [[(:fn-id %) (:scope-path %)] (:target-path %)])) rows)))
    (let [base {:owner parent :input input :members [member] :routes reads :events [stamp]
                :adapter-stamps (zipmap (map :id reads) (repeat stamp))}
          child {:owner owner :input (get-in target [:fns owner :input-type-fn-id])
                 :members (mapv :member getter) :routes labels :events [stamp] :adapter-stamps (zipmap (map :id labels) (repeat stamp))}
          frames (cond-> [base child]
                   section (conj section)
                   extra (conj (assoc extra :events [stamp]
                                      :adapter-stamps (zipmap (map :id (:routes extra)) (repeat stamp)))))
          candidate (reduce add-frame target frames)
          a (analyze candidate parent)
          b (analyze candidate owner)
          public #(mapv :name (get-in % [:public-input :root :fields]))
          links (into {} (map (juxt :from :source)) (:projections a))]
      (prove! (and (= :checked (:status a) (:status b))
                   (= names (public a)) (= [:input :default] (public b))
                   (every? #(= [[parent []] [field]] (paths/terminal links @list-paths parent %)) sites)))
      (when section
        (prove! (= [:run :inputs] (public (analyze candidate (:owner section))))))
      frames)))


(defn installed-envelope
  [{:keys [target stock] :as ctx} plan {:keys [install] :as ops}]
  (reduce (fn [result {:keys [id code] :as issue}]
            (let [{[field] :target-path :as row} (get-in target [:by-id id])
                  shape (juxt :fn-id :scope-path :expression-kind :ref-fn-id)]
              (if (and (= :cross-reference-input code) (= "inputs" (get-in target [:fields field :name]))
                       (= "ref" (:expression-kind row)) (= [] (:scope-path row))
                       (= (shape row) (shape (get-in stock [:by-id id]))))
                (try
                  (let [frames (envelope-frames ctx ops row)
                        lifted (if (= (targets/catalog :root-view) (:fn-id row))
                                 [issue (one (filter #(and (= :rename-projection-required (:code %))
                                                           (= (targets/catalog :_section-rows) (:id %)))
                                                     (:exceptions result)))]
                                 [issue])]
                    (install target result frames lifted))
                  (catch clojure.lang.ExceptionInfo e
                    (if (= ::paths/unsupported (:type (ex-data e))) result (throw e))))
                result)))
          plan (:exceptions plan)))
