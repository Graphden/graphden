(ns graphden.input.offline-marketplace
  "Restore the catalog grouping input and the package name read by the review branches."
  (:require
    [graphden.input.compile :as compile]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private market (partial ids/fn-id "app.marketplace"))
(def ^:private shadow (market :_mkg-shadowed))
(def ^:private own (market :_mkg-own-rows))
(def ^:private reviews (market :_sfi-reviews))
(def ^:private predicate (market :_mki-row-named?))
(def ^:private package-field (ids/slot-id predicate :pkg-name))


(defn- package-reads
  "The anonymous origin note has no standalone surface in the archive.
   Trace the named argument supplied by its enclosing storefront."
  [graph owner]
  (let [trace (fn [params]
                (let [result (routes/origin-cell-index graph owner params)]
                  (prove! (:complete? result))
                  (into #{} (keep (fn [{:keys [reader origin]}]
                                    (when (= :pkg-name (:name reader))
                                      (prove! (if (contains? params :pkg-name)
                                                (and (= [:supplied :pkg-name] ((juxt :kind :input-key) origin))
                                                     (identical? (:pkg-name params) (:value origin)))
                                                (= :absent (:kind origin))))
                                      reader))) (:reads result))))
        omitted (trace {})]
    (prove! (= omitted (trace {:pkg-name (Object.)}) (trace {:pkg-name nil})))
    omitted))


(defn- grouping
  [graph]
  (let [field (ids/slot-id shadow :value)
        readers (:readers (routes/supplied-reader-ownership graph shadow :value))
        local (one (remove (comp seq :uses) readers))
        nested (filter (comp seq :uses) readers)]
    (prove! (and (= [shadow field] ((juxt :fn-id :slot-id) local))
                 (= 2 (count nested))
                 (every? #(and (= own (:fn-id %)) (empty? (:callbacks %))) nested)))
    (mapv #(paths/project shadow field [(:uses %) [(:slot-id %)]]) (sort-by :uses nested))))


(defn- package-port
  [index owner rows]
  (let [input (get-in index [:fns owner :input-type-fn-id])
        members (get-in index [:members input])]
    (prove! (not-any? #(= "pkg-name" (get-in index [:fields (:slot-id %) :name])) members))
    {:member {:id (ids/fn-slot-id input package-field) :slot-id package-field :fn-id input
              :position (inc (reduce max -1 (map :position members)))}
     :rows rows}))


(defn- capture
  [index lists owner {:keys [fn-id uses callbacks slot-id]}]
  (let [[parent field target edge] (one callbacks)
        [via path] (scoped/replay-address lists [uses [slot-id]])]
    (prove! (and (= predicate fn-id target) (= package-field slot-id)
                 (= field (ids/slot-id (ids/fn-id "core.hof" :filter) :pred))
                 (= edge (peek via)) (= parent (get-in index [:by-id edge :fn-id]))))
    (paths/project owner package-field [(pop via) path])))


(defn- connected?
  [links start end]
  (loop [current start seen #{}]
    (or (= current end)
        (when-let [source (and (not (seen current)) (links current))]
          (recur source (conj seen current))))))


(defn- verify!
  [index trusted lists owner readers]
  (let [analysis (:analysis (compile/compile-stored (view/collect-frozen owner index) owner trusted))
        links (into {} (map (juxt :from :source))
                    (concat (:projections analysis) (mapcat :captures (vals (:closures analysis)))))
        root [[owner []] [package-field]]]
    (prove! (and (= :checked (:status analysis))
                 (= [:pkg-name] (mapv :name (get-in analysis [:public-input :root :fields])))
                 (= root (get-in analysis [:public-input :routes [:pkg-name] :address]))))
    (doseq [{:keys [uses slot-id]} readers]
      (let [[via path] (scoped/replay-address lists [uses [slot-id]])]
        (prove! (connected? links [[owner via] path] root))))))


(defn- restore
  [source plan {:keys [births latest graph cuts]} original trusted {:keys [fn-id id] :as writer}]
  (let [index (ordinary/index-target source plan)
        birth (one (set (map births [fn-id reviews shadow])))
        lists (scoped/list-uses source (:by-id index) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                (get-in source [:branch 0 :id]))
        observe (fn [g] (original #(vector (grouping g) (package-reads g fn-id) (package-reads g reviews))))
        [rows origin all :as evidence] (observe (graph latest))
        nested (mapv #(capture index lists fn-id %) (sort-by :uses origin))
        edits [{:rows rows} (package-port index fn-id nested)]]
    (prove! (and (contains? cuts birth) (= 3 (count origin)) (= 6 (count all))
                 (= [(market :_mki-origin-note)] (get-in index [:fns fn-id :parent-ids]))
                 (= [false nil (ids/primitive-fn-id :text)] (mapv writer [:value-present :ref-fn-id :type-override-fn-id]))))
    (let [install #(changes/install source plan index % [fn-id reviews shadow] :marketplace-port-version)
          partial-index (ordinary/index-target source (install edits))
          prepared (compile/compile-stored (view/collect-frozen reviews partial-index) reviews trusted)
          leaves (filter #(= :input-field (:kind %)) (vals (get-in prepared [:analysis :public-input :routes])))
          _ (prove! (and (= 4 (count leaves)) (every? #(= :pkg-name (:name %)) leaves)))
          projections (mapv (fn [{[[_ scope] path] :address}] (paths/project reviews package-field [scope path]))
                            (sort-by :address leaves))
          candidate (install (conj edits (package-port index reviews projections)))
          at (revisions/structured-target-at source candidate)]
      (doseq [cut (subseq cuts >= birth)]
        (let [current (ordinary/index-target (at cut) {})
              storage (assoc current :bindings (:by-id current))]
          (prove! (= evidence (observe (graph cut))))
          (doseq [binding (cons id (map :id (concat rows nested projections)))]
            (inputs/validate-row! storage (get-in current [:by-id binding])))
          (verify! current trusted lists fn-id origin)
          (verify! current trusted lists reviews all)
          (let [groups (market :index-groups-over)
                checked (:analysis (compile/compile-stored (view/collect-frozen groups current) groups trusted))]
            (prove! (and (= :checked (:status checked)) (= [:coll] (mapv :name (get-in checked [:public-input :root :fields]))))))))
      (update candidate :exceptions #(filterv (fn [e] (not= [:cross-reference-input id] ((juxt :code :id) e))) %)))))


(defn replay
  [source plan history original trusted]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        writers (filterv #(and (= package-field (:slot-id %)) (pending (:id %))) (:binding source))]
    (if (and (:graph history) (= 1 (count (:branch source))) (= 1 (count writers)))
      (try (restore source plan history original trusted (first writers))
           (catch clojure.lang.ExceptionInfo error
             (let [type (:type (ex-data error))]
               (if (or (= ::paths/unsupported type)
                       (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"} (some-> type namespace)))
                 plan
                 (throw error)))))
      plan)))
