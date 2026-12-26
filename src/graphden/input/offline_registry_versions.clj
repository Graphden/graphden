(ns graphden.input.offline-registry-versions
  "Share version lookup arguments without collapsing the two presence-sensitive names."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.archived-alias-reads :as alias-reads]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-registry-import :as registry-import]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private registry (partial ids/fn-id "app.registry"))
(def ^:private resolved (registry :_pkgv-resolved))
(def ^:private pin (registry :_upd-pin))


(def ^:private labels
  {pin [:pkg-name :pkg-version :spec]
   (registry :_inst-i-missing) [:input]
   (registry :_pkgv-missing) [:pkg-name :pkg-version :spec]
   (registry :_upd-materialized?) [:pkg-version :spec :pkg-name]})


;; Membership positions above describe the stored record. The editor
;; places the version alias after the specification that supplies it.
(def ^:private public-labels
  (assoc labels pin [:pkg-name :spec :pkg-version]
         (registry :_pkgv-missing) [:pkg-name :spec :pkg-version]
         (registry :_upd-materialized?) [:pkg-name :spec :pkg-version]))


(defn- check-readers!
  [idx graph uses a id leaves expected]
  (let [links (into {} (map (juxt :from :source)) (:projections a))
        reads (fn [k]
                (into #{} (map (partial paths/terminal links uses id))
                      (:readers (routes/supplied-reader-ownership graph id k))))
        exposed (fn [k] (set (map :address (leaves k))))]
    (prove! (and (= {:names expected :accepted (set expected)} (surface/surface-names id graph))
                 (= (set expected) (set (keys leaves)))
                 (empty? (get-in graph [:children-by-fn id]))))
    (if (:input leaves)
      (prove! (= (reads :input) (exposed :input)))
      (let [versions (set (map first (exposed :pkg-version)))
            preferences (set (for [scope versions k ["$prefer-form-alias" "$prefer-form-value"]]
                               [scope [(paths/slot idx resolved k)]]))
            names (reads :pkg-name)]
        (prove! (and (seq versions) (= versions (set (map first (exposed :spec))))
                     (every? #(= resolved (get-in a [:scopes (second %) :fn-id])) versions)
                     (= preferences (reads :pkg-version) (reads :spec))
                     (= (count names) (count (:pkg-name leaves)))
                     (every? (fn [[[_ via] path]]
                               (or (names [[id via] path])
                                   (and (versions [id via])
                                        (= 1 (count (filter (fn [[[_ child] p]]
                                                              (and (<= (count via) (count child))
                                                                   (= via (subvec child 0 (count via)))
                                                                   (= "pkg-name" (get-in idx [:fields (one p) :name]))))
                                                            names))))))
                             (exposed :pkg-name))))))))


(defn- argument
  [idx id input leaves k position]
  (let [targets (sort (map :address (leaves k)))
        originals (set (map (comp one second) targets))
        original (first (sort originals))
        field (if (= k :spec) (ids/slot-id id k) original)
        slot (get-in idx [:fields original])]
    (prove! (and (seq originals) (every? #(= (name k) (get-in idx [:fields % :name])) originals)
                 (= 1 (count (set (map #(get-in idx [:fields % :type-fn-id]) originals))))
                 (or (not= k :spec) (nil? (get-in idx [:fields field])))))
    (cond-> {:member {:fn-id input :slot-id field :id (ids/fn-slot-id input field) :position position}
             :rows (mapv (fn [[[_ via] path]] (paths/project id field [via path])) targets)}
      ;; The inherited field is required in isolation. Here it can be
      ;; absent so that the resolver can fall back to :pkg-version.
      (= k :spec) (assoc :slot (assoc slot :id field :required false :source-slot-id nil)))))


(defn- delivery
  [idx fields [[_ via k] copies]]
  (let [[row & others] (sort-by :id copies)
        source (one (:projection-path row))
        field (fields k)]
    (prove! (and (uuid? field) (= "projection" (:expression-kind row))
                 (= (case k :pkg-name "pkg-name" :spec "pkg-version") (get-in idx [:fields source :name]))
                 (apply = (map #(dissoc % :scope-path :target-path :id) copies))))
    {:move [row (assoc row :scope-path via :target-path [field])] :drop others}))


(defn- proposal
  [idx graph uses original trusted id]
  (let [a (:analysis (compile/compile-stored (view/collect-frozen id idx) id trusted))
        leaves (group-by :name (filter #(and (= :input-field (:kind %)) (= 1 (count (second (:address %)))))
                                       (vals (get-in a [:public-input :routes]))))
        input (get-in idx [:fns id :input-type-fn-id])
        start (inc (apply max (map :position (get-in idx [:members input]))))
        _ (original #(check-readers! idx graph uses a id leaves (labels id)))
        changes (mapv (partial argument idx id input leaves) (labels id) (iterate inc start))
        fields (zipmap (labels id) (map #(get-in % [:member :slot-id]) changes))
        destinations (into {} (for [[k rs] leaves r rs] [(:address r) k]))
        writes (for [r (vals (:by-id idx))
                     [n edge] (map-indexed vector (:scope-path r))
                     :when (= id (get-in idx [:by-id edge :ref-fn-id]))
                     :let [via (:scope-path r)
                           k (destinations [[id (subvec via (inc n))] (:target-path r)])]]
                 (do (prove! (#{:pkg-name :spec} k))
                     [[(:fn-id r) (subvec via 0 (inc n)) k] (dissoc r :author-id :author-label)]))
        groups (reduce (fn [m [k v]] (update m k (fnil conj []) v)) {} writes)]
    {:changes changes :callers (set (map first (keys groups)))
     :moves (mapv (partial delivery idx fields) (sort-by key groups))}))


(defn replay
  [source plan history original trusted]
  (let [group (dissoc labels pin)]
    (mounted/replay source plan history original trusted
                    {:operations group :labels public-labels :version-kind :registry-lookup-version
                     :observe-at (fn [idx graph uses archived roots]
                                   (mapv (partial proposal idx graph uses archived roots) (keys group)))})))


(defn- pin-changes
  [idx leaves installed?]
  (let [input (get-in idx [:fns pin :input-type-fn-id])
        name-field (paths/slot idx pin "pkg-name")
        version (paths/slot idx pin "pkg-version")
        requested (ids/slot-id pin :requested-version)
        resolver (:id (paths/local-row idx pin version))
        read-at (fn [k]
                  (one (filter #(seq (get-in % [0 1])) (map :address (leaves k)))))
        project (fn [k source]
                  (let [[[_ via] path] (read-at k)]
                    (prove! (= [resolver] via))
                    (paths/project pin source [via path])))
        spec (argument idx pin input leaves :spec 3)
        spec-id (get-in spec [:member :slot-id])
        public-version (get-in (read-at :pkg-version) [1 0])
        label (fn [id value]
                {:id (migration/derived-id :pin-label pin id) :fn-id pin :scope-path []
                 :target-path [id] :value-present false :public-name value})
        pairs (for [r (vals (:by-id idx))
                    [n edge] (map-indexed vector (:scope-path r))
                    :when (= pin (get-in idx [:by-id edge :ref-fn-id]))]
                [[(:fn-id r) (subvec (:scope-path r) 0 (inc n))] (dissoc r :author-id :author-label)])
        groups (reduce (fn [m [k v]] (update m k (fnil conj []) v)) {} pairs)
        redundant (for [[[_ via] rows] groups :when (= 2 (count rows))]
                    (let [outer (one (filter #(= via (:scope-path %)) rows))
                          inner (one (remove #{outer} rows))]
                      (prove! (and (= [name-field] (:target-path outer))
                                   (= (conj via resolver) (:scope-path inner))
                                   (= (:target-path inner) (second (read-at :pkg-name)))
                                   (= "projection" (:expression-kind inner))
                                   (= (dissoc outer :id :scope-path :target-path) (dissoc inner :id :scope-path :target-path))))
                      inner))
        moves (for [[[_ via] rows] groups :when (= 1 (count rows))
                    :let [row (first rows)]]
                (do (prove! (and (= (conj via resolver) (:scope-path row))
                                 (= (:target-path row) (second (read-at :spec)))
                                 (= "projection" (:expression-kind row)) (= [public-version] (:projection-path row))))
                    {:move [row (assoc row :scope-path via :target-path [spec-id])]}))
        ;; Both names are supplied from the same enclosing version argument.
        forwards (mapv (fn [{[_ row] :move}]
                         (assoc row :id (migration/derived-id :pin-request (:id row)) :target-path [requested])) moves)]
    (prove! (and (= resolved (get-in idx [:by-id resolver :ref-fn-id]))
                 (if installed?
                   (empty? pairs)
                   (and (= 6 (count pairs)) (= 2 (count redundant) (count moves))))
                 (nil? (get-in idx [:fields requested]))))
    {:moves moves :drop redundant :callers (set (map first (keys groups)))
     :labels [(label version "resolved-version") (label requested "pkg-version")]
     :changes [{:slot (assoc (get-in idx [:fields public-version]) :id requested :name "requested-version" :source-slot-id nil)
                :member {:fn-id input :slot-id requested :id (ids/fn-slot-id input requested) :position 2}
                :rows [(project :pkg-version requested) (project :pkg-name name-field)]}
               spec {:rows forwards}]}))


(defn- pin-proposal
  [idx graph uses original trusted]
  (let [a (:analysis (compile/compile-stored (view/collect-frozen pin idx) pin trusted))
        leaves (group-by :name (filter #(= :input-field (:kind %)) (vals (get-in a [:public-input :routes]))))]
    (original #(check-readers! idx graph uses a pin leaves (labels pin)))
    (pin-changes idx leaves false)))


(defn replay-pin
  [source plan history original trusted]
  (mounted/replay source plan history original trusted
                  {:operations (select-keys labels [pin]) :labels public-labels :version-kind :pin-request-version
                   :observe-at (fn [idx graph uses archived roots]
                                 [(pin-proposal idx graph uses archived roots)])}))


(def ^:private lookup-row (registry :_pkgv-row))
(def ^:private arguments [:pkg-name :pkg-version :spec])


(defn- same-readers?
  [graph {:keys [fn-id ref-fn-id id]}]
  (let [readers (fn [owner k] (:readers (routes/supplied-reader-ownership graph owner k)))]
    (and (= {:names arguments :accepted (set arguments)} (surface/surface-names fn-id graph))
         (empty? (get-in graph [:children-by-fn fn-id]))
         (every? (fn [k]
                   (let [sites (readers ref-fn-id k)]
                     (and (seq sites)
                          (= (frequencies (readers fn-id k))
                             (frequencies (map #(update % :uses (partial into [id])) sites))))))
                 arguments))))


(defn- local-argument
  "These are separate declarations. Copy the domain, never the nested
   selector's rename edge, which would reorder the two optional names."
  [target input leaves position k]
  (let [{:keys [member rows slot]} (argument target lookup-row input leaves k position)
        field (ids/slot-id lookup-row k)
        domain (or slot (get-in target [:fields (:slot-id member)]))]
    (prove! (and domain (nil? (get-in target [:fields field])) (nil? (:org-id domain))))
    {:slot (assoc domain :id field :source-slot-id nil)
     :member (assoc member :id (ids/fn-slot-id input field) :slot-id field)
     :rows (mapv #(assoc % :projection-path [field]) rows)}))


(defn- installed-arguments
  [{:keys [graph list-paths]} target analyze event]
  (let [analysis (analyze target lookup-row)
        leaves (group-by :name (filter #(= :input-field (:kind %)) (vals (get-in analysis [:public-input :routes]))))
        input (get-in target [:fns lookup-row :input-type-fn-id])
        start (inc (apply max (map :position (get-in target [:members input]))))
        _ (check-readers! target graph @list-paths analysis lookup-row leaves arguments)
        args (mapv (partial local-argument target input leaves) (iterate inc start) arguments)]
    {:owner lookup-row :input input :events [event] :steps (constantly event)
     :members (mapv :member args) :routes (vec (mapcat :rows args))
     :slots (into {} (map (juxt :id identity)) (map :slot args))}))


(defn- relay
  [target {:keys [events members steps]} {:keys [fn-id id]}]
  (let [input (get-in target [:fns fn-id :input-type-fn-id])
        start (inc (apply max (map :position (get-in target [:members input]))))
        fields (mapv :slot-id members)]
    {:owner fn-id :input input :events events :steps steps
     :members (mapv (fn [field position]
                      {:id (ids/fn-slot-id input field) :slot-id field :fn-id input :position position})
                    fields (iterate inc start))
     :routes (mapv #(paths/project fn-id % [[id] [%]]) fields)}))


(defn- installed-family
  [target]
  (let [calls (group-by :ref-fn-id (filter #(and (= "ref" (:expression-kind %)) (= [] (:scope-path %)))
                                           (vals (:by-id target))))
        direct (calls lookup-row)
        chain (map registry [:_pkgv-deps :_pkgv-missing :_pkgv-missing-empty? :_pkgv-missing-any?])]
    (prove! (and (seq direct) (some #(= (first chain) (:fn-id %)) direct)))
    (into (vec (sort-by :id direct))
          (map (fn [[callee caller]] (one (filter #(= caller (:fn-id %)) (calls callee)))))
          (partition 2 1 chain))))


(defn- installed-frames
  [{:keys [graph target installed original root projected] :as ctx} plan
   {:keys [candidate analyze add-frame closure]}]
  (let [base (candidate lookup-row)
        _ (prove! base)
        writer (one (get-in target [:bindings lookup-row]))
        parent (one (get-in target [:fns lookup-row :parent-ids]))
        readers (:readers (routes/supplied-reader-ownership graph parent :resolved))
        event (one (filter #(= resolved (:fn-id %)) (get-in plan [:additions :fn-version])))
        callers (installed-family target)
        owners (into [lookup-row] (map :fn-id) callers)
        output (one (:target-path writer))]
    (prove! (and (= resolved (:ref-fn-id writer)) (= "ref" (:expression-kind writer))
                 (= [output] (mapv :slot-id (:members base)))
                 (= 2 (count readers) (count (:routes base)))
                 (= (set (map (juxt :uses :slot-id) readers))
                    (set (map (juxt :scope-path (comp one :target-path)) (:routes base))))
                 (every? #(= [output] (:projection-path %)) (:routes base))
                 (= root (:branch-id event)) (pos-int? (:change-revision event))
                 (alias-reads/precedence? (:constraint event))
                 (= (:constraint event) (get-in target [:fns resolved :constraint]))
                 (= (count owners) (count (set owners)))
                 (every? (fn [id]
                           (and (installed id) (migration/same-edn? (installed id) (original id))
                                (when-let [family (closure id)]
                                  (= (:created-at event) (last (revisions/closure-cuts ctx (set family)))))))
                         owners)
                 (every? (fn [{:keys [id ref-fn-id] :as call}]
                           (let [events (projected id)]
                             (and (seq events)
                                  (every? #(and (= root (:branch-id %)) (nil? (:deleted-at %))
                                                (= ref-fn-id (:ref-fn-id %))
                                                (not (pos? (compare (:created-at %) (:created-at event))))) events)
                                  (same-readers? graph call)))) callers)))
    (let [frame (installed-arguments ctx (add-frame target base) analyze event)]
      (into [base frame] (map (partial relay target frame)) callers))))


(defn replay-installed
  "Install inherited lookup projections at their writer events. Expose the
   independent arguments only when both selector priorities have been stored."
  [{:keys [target] :as ctx} plan {:keys [install analyze resolve-plan] :as ops}]
  (let [issue? (fn [{:keys [id code]}]
                 (or (and (= :cross-reference-input code) (= lookup-row (get-in target [:by-id id :fn-id])))
                     (and (= :rename-projection-required code) (= id (registry :_pkgv-missing)))))
        issues (filterv issue? (:exceptions plan))]
    (if-not (= 2 (count issues) (count (set (map :code issues))))
      plan
      (try
        (let [frames (installed-frames ctx plan ops)
              candidate (install target plan frames issues)
              after (:target (resolve-plan candidate))]
          (prove! after)
          (doseq [{:keys [owner]} (rest frames)]
            (let [a (analyze after owner)]
              (prove! (and (= :checked (:status a))
                           (= arguments (mapv :name (get-in a [:public-input :root :fields])))))))
          candidate)
        (catch clojure.lang.ExceptionInfo e
          (if (= ::paths/unsupported (:type (ex-data e))) plan (throw e)))))))


(defn- fork-frames
  [{:keys [target graph projected root installed original] :as ctx} plan {:keys [candidate closure]}]
  (let [source (registry :_pkgv-fns)
        report (registry :_fork-owned-names)
        count-owner (registry :_fork-do-count)
        guard (registry :_fork-owned-any?)
        caller #(one (get-in target [:bindings %]))
        negation (caller guard)
        calls [(caller report) (caller count-owner) (caller (:ref-fn-id negation)) negation]
        input (get-in target [:fns source :input-type-fn-id])
        members (mapv (fn [k]
                        (let [field (paths/slot target source (name k))]
                          (one (filter #(= field (:slot-id %)) (get-in target [:members input])))))
                      arguments)
        event (one (filter #(= resolved (:fn-id %)) (get-in plan [:additions :fn-version])))
        frames (mapv candidate [report count-owner])
        relay-frame {:events [event] :steps (constantly event) :members members}]
    (prove! (and (every? some? frames) (alias-reads/precedence? (:constraint event))
                 (= [source source report] (mapv :ref-fn-id (take 3 calls)))
                 (every? (fn [{:keys [id fn-id ref-fn-id] :as call}]
                           (let [stamp (revisions/historical-event root (projected id))]
                             (and stamp (= ref-fn-id (:ref-fn-id stamp))
                                  (installed fn-id) (migration/same-edn? (installed fn-id) (original fn-id))
                                  (when-let [family (closure fn-id)]
                                    (= (:created-at event) (last (revisions/closure-cuts ctx (set family)))))
                                  (same-readers? graph call)))) calls)))
    (into frames (map (partial relay target relay-frame)) calls)))


(defn replay-fork
  "Verify the package guard and the fork's typed definition list together."
  [{:keys [target] :as ctx} plan {:keys [trusted install analyze resolve-plan] :as ops}]
  (let [reports #{(registry :_fork-owned-names) (registry :_imp-owned-names)}
        owner #(get-in target [:by-id (:id %) :fn-id])
        issues (filterv #(and (= :cross-reference-input (:code %)) (reports (owner %))) (:exceptions plan))]
    (if-not (and (= 2 (count issues)) (= reports (set (map owner issues))))
      plan
      (try
        (let [frames (fork-frames ctx plan ops)
              base (install target plan frames issues)
              result (registry-import/installed-reports ctx base trusted resolve-plan)]
          (prove! result)
          (let [after (:target (resolve-plan result))]
            (doseq [{:keys [owner]} (drop 2 frames)]
              (let [a (analyze after owner)]
                (prove! (and (= :checked (:status a))
                             (= arguments (mapv :name (get-in a [:public-input :root :fields])))))))
            result))
        (catch clojure.lang.ExceptionInfo e
          (if (= ::paths/unsupported (:type (ex-data e))) plan (throw e)))))))


(defn- forwarded-version-readers?
  [graph owner calls]
  (let [readers (fn [id k] (:readers (routes/supplied-reader-ownership graph id k)))]
    (and (seq calls) (empty? (get-in graph [:children-by-fn owner]))
         (= (set arguments) (:accepted (surface/surface-names owner graph)))
         (every? (fn [k]
                   (let [via (fn [{:keys [id ref-fn-id]}]
                               (map #(update % :uses (partial into [id])) (readers ref-fn-id k)))
                         sites (readers owner k)]
                     (and (seq sites) (= (frequencies sites) (frequencies (mapcat via calls))))))
                 arguments))))


(defn- materialization-frame
  [{:keys [graph stock installed original root timeline projected origins member-events] :as ctx}
   {:keys [analyze closure precision]} target id]
  (let [nodes (closure id)
        stamp (last (sort-by (juxt :created-at :id) (revisions/closure-events ctx nodes)))
        owner (get-in target [:fns id])
        input (:input-type-fn-id owner)
        constraint (precision ctx owner (get-in target [:fns input]) (get-in stock [:fns input]))
        base (cond-> target constraint (assoc-in [:fns input :constraint] constraint))
        calls (filterv :ref-fn-id (get-in target [:bindings id]))
        names (:names (surface/surface-names id graph))]
    (prove! (and (seq nodes) (revisions/single-root-event root [stamp])
                 (installed id) (migration/same-edn? (installed id) (original id))
                 (every? #(and (= [] (:scope-path %)) (= "ref" (:expression-kind %))) calls)
                 (= (count arguments) (count names))
                 (or (not constraint)
                     (every? #(migration/same-edn? (dissoc % :author-id :author-label)
                                                   (dissoc (get-in stock [:by-id (:id %)]) :author-id :author-label)) calls))))
    (doseq [g [graph ((:graph @timeline) (:created-at stamp))]]
      (prove! (and (= names (:names (surface/surface-names id g))) (forwarded-version-readers? g id calls))))
    (let [a (analyze base id)
          leaves (group-by :name (filter #(= :input-field (:kind %)) (vals (get-in a [:public-input :routes]))))
          start (inc (apply max (map :position (get-in target [:members input]))))]
      (prove! (and (= :checked (:status a)) (= (set arguments) (set (keys leaves)))
                   (every? (fn [[_ routes]]
                             (and (= (count routes) (count calls))
                                  (= (set (map (comp vector :id) calls)) (set (map (comp second first :address) routes)))))
                           leaves)))
      (let [args (mapv (partial argument target id input leaves) names (iterate inc start))
            members (mapv :member args)
            rows (vec (mapcat :rows args))]
        (prove! (and (not-any? (comp member-events :id) members)
                     (not-any? #(or (projected (:id %)) (origins [[id (:scope-path %)] (:target-path %)])) rows)))
        {:owner id :input input :constraint constraint :members members :routes rows :events [stamp]
         :slots (into {} (map (juxt :id identity)) (keep :slot args))
         :adapter-stamps (zipmap (map :id rows) (repeat stamp))}))))


(defn replay-materialization
  [{:keys [target] :as ctx} plan {:keys [install analyze resolve-plan add-frame] :as ops}]
  (let [ids (mapv registry [:_upd-materialized? :_mat-receipt :_mat-vq-ns :_upd-mat-maybe :_mat-count])
        issues (filterv #(and (= :rename-projection-required (:code %)) (= (first ids) (:id %))) (:exceptions plan))]
    (if (= 1 (count issues))
      (try
        (let [frames (reduce (fn [frames id]
                               (conj frames (materialization-frame ctx ops (reduce add-frame target frames) id))) [] ids)
              result (install target plan frames issues)
              after (:target (resolve-plan result))]
          (prove! after)
          (doseq [id ids]
            (let [a (analyze after id)]
              (prove! (and (= :checked (:status a))
                           (= [[:pkg-name true] [:spec false] [:pkg-version false]]
                              (mapv (juxt :name :required-now?) (get-in a [:public-input :root :fields])))))))
          result)
        (catch clojure.lang.ExceptionInfo e
          (if (= ::paths/unsupported (:type (ex-data e))) plan (throw e))))
      plan)))


(defn- pin-readers?
  [graph call]
  (let [parent (registry :package-pin-receipt)
        readers (fn [id k] (:readers (routes/supplied-reader-ownership graph id k)))]
    (and (= [parent] (get-in graph [:fn-map pin :parent-ids]))
         (empty? (get-in graph [:children-by-fn pin]))
         (= {:names arguments :accepted (set arguments)} (surface/surface-names pin graph))
         (every? (fn [k]
                   (let [sites (readers resolved k)
                         local (when (= k :pkg-name) (readers parent k))]
                     (and (seq sites) (or (not= k :pkg-name) (= 1 (count local)))
                          (= (frequencies (readers pin k))
                             (frequencies (concat local (map #(update % :uses (partial into [call])) sites)))))))
                 arguments))))


(defn replay-installed-pin
  [{:keys [graph stock target root installed original projected origins timeline member-events] :as ctx}
   plan {:keys [analyze closure contract install resolve-plan]}]
  (let [issues (filterv #(and (= pin (:id %)) (= :rename-projection-required (:code %))) (:exceptions plan))]
    (if (= 1 (count issues))
      (try
        (let [nodes (closure pin)
              stamp (last (sort-by (juxt :created-at :id) (revisions/closure-events ctx nodes)))
              a (analyze target pin)
              leaves (group-by :name (filter #(= :input-field (:kind %)) (vals (get-in a [:public-input :routes]))))
              call (:id (one (filter #(= resolved (:ref-fn-id %)) (get-in target [:bindings pin]))))]
          (prove! (and (seq nodes) (revisions/single-root-event root [stamp])
                       (installed pin) (migration/same-edn? (installed pin) (original pin))
                       (= :checked (:status a)) (= (set arguments) (set (keys leaves)))
                       (every? #(pin-readers? % call) [graph ((:graph @timeline) (:created-at stamp))])))
          (let [{:keys [changes] names :labels} (pin-changes target leaves true)
                rows (into names (mapcat :rows changes))
                members (into [] (keep :member) changes)
                frame {:owner pin :input (get-in target [:fns pin :input-type-fn-id])
                       :members members :slots (into {} (map (juxt :id identity)) (keep :slot changes))
                       :routes (vec (remove :public-name rows)) :labels names
                       :events [stamp] :adapter-stamps (zipmap (map :id rows) (repeat stamp))}]
            (prove! (and (= 2 (count members)) (= 5 (count rows))
                         (not-any? (comp member-events :id) members)
                         (not-any? #(or (projected (:id %))
                                        (and (not (:public-name %)) (origins [[pin (:scope-path %)] (:target-path %)]))) rows)))
            (let [result (install target plan [frame] issues)
                  after (:target (resolve-plan result))
                  checked (when after (analyze after pin))]
              (prove! (and (= :checked (:status checked)) (migration/same-edn? (contract stock pin) (contract after pin))
                           (= [[:pkg-name true] [:spec false] [:pkg-version false]]
                              (mapv (juxt :name :required-now?) (get-in checked [:public-input :root :fields])))))
              result)))
        (catch clojure.lang.ExceptionInfo e
          (if (= ::paths/unsupported (:type (ex-data e))) plan (throw e))))
      plan)))
