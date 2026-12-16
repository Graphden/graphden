(ns graphden.input.offline-registry-versions
  "Share version lookup arguments without collapsing the two presence-sensitive names."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private registry (partial ids/fn-id "app.registry"))
(def ^:private resolved (registry :_pkgv-resolved))
(def ^:private labels
  {(registry :_inst-i-missing) [:input]
   (registry :_pkgv-missing) [:pkg-name :pkg-version :spec]
   (registry :_upd-materialized?) [:pkg-version :spec :pkg-name]})


(defn- check-readers!
  [idx graph uses a id leaves]
  (let [links (into {} (map (juxt :from :source)) (:projections a))
        reads (fn [k] (into #{} (map (partial paths/terminal links uses id))
                            (:readers (routes/supplied-reader-ownership graph id k))))
        exposed (fn [k] (set (map :address (leaves k))))]
    (prove! (and (= {:names (labels id) :accepted (set (labels id))} (surface/surface-names id graph))
                 (= (set (labels id)) (set (keys leaves)))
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
        _ (original #(check-readers! idx graph uses a id leaves))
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
  (mounted/replay source plan history original trusted
                  {:operations labels :labels labels :version-kind :registry-lookup-version
                   :observe-at (fn [idx graph uses archived roots]
                                 (mapv (partial proposal idx graph uses archived roots) (keys labels)))}))
