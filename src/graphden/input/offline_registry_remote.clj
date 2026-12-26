(ns graphden.input.offline-registry-remote
  "Share the remote version selector's package, source and version constraint."
  (:refer-clojure :exclude [selector])
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.callback-map :as callback]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-action-frames :as actions]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-registry-update-inputs :as updates]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private registry (partial ids/fn-id "app.registry"))
(def ^:private remote (registry :resolve-remote-version))
(def ^:private install (registry :_inst-remote-version))
(def ^:private pick (registry :_anon-3ca3d6de1abba2be))
(def ^:private selector (registry :semver-pick))


(defn- selection
  [idx graph uses original trusted]
  (let [a (:analysis (compile/compile-stored (view/collect-frozen remote idx) remote trusted))
        links (into {} (map (juxt :from :source)) (:projections a))
        sites (fn [k]
                (set (for [r (original #(:readers (routes/supplied-reader-ownership graph remote k)))
                           :let [[[id via] target] (paths/terminal links uses remote r)]]
                       (do (prove! (= remote id)) [via target]))))
        spec (paths/slot idx remote "spec")
        arg (paths/slot idx pick "spec")
        reads (disj (sites :spec) [[] [spec]])
        [via target :as nested] (one (filter #(= pick (get-in idx [:by-id (second (first %)) :ref-fn-id])) reads))
        inherited (one (filter #(= [arg] (:projection-path %)) (get-in idx [:bindings selector])))
        adapter (get-in idx [:by-id (peek (:scope-path inherited))])
        versions (paths/local-row idx pick (paths/slot idx pick "versions"))]
    (prove! (and (= :checked (:status a)) (= [selector] (get-in idx [:fns pick :parent-ids]))
                 (= (registry :_rrv-remote-versions) (:ref-fn-id versions))
                 (= (ids/fn-id "core.collections" :get) (:ref-fn-id adapter))
                 (= "default" (get-in idx [:fields (one (:target-path inherited)) :name]))
                 (= target (:target-path adapter))
                 (= 4 (count reads)) (= 4 (count via))
                 (= (subvec via 2) (:scope-path adapter))))
    {:spec spec :reads (conj (disj reads nested) [(subvec via 0 2) [arg]]) :sources (sites :source)}))


(defn- copies
  [idx spec reads]
  (let [rows (for [row (vals (:by-id idx))
                   :when (= [spec] (:projection-path row))
                   [n edge] (map-indexed vector (:scope-path row))
                   :when (= install (get-in idx [:by-id edge :ref-fn-id]))
                   :let [via (subvec (:scope-path row) 0 (inc n))]]
               (do (prove! (callback/exact-projection-fallback? via [spec] row))
                   [[(:fn-id row) via] [(subvec (:scope-path row) (inc n)) (:target-path row)]
                    (dissoc row :author-id :author-label)]))
        groups (group-by first rows)]
    (prove! (and (= 4 (count groups)) (= 16 (count rows))
                 (every? #(= reads (set (map second %))) (vals groups))))
    (mapv last rows)))


(defn- proposal
  [idx graph uses original trusted]
  (let [{:keys [spec reads sources]} (selection idx graph uses original trusted)
        outer (copies idx spec reads)
        source (paths/slot idx install "source")
        package (paths/slot idx install "pkg-name")
        local (filter #(#{[source] [package]} (:projection-path %)) (get-in idx [:bindings install]))
        address (juxt :scope-path :target-path)
        name-read (one (filter #(= [package] (:projection-path %)) local))
        input (get-in idx [:fns remote :input-type-fn-id])
        member (fn [id position]
                 {:fn-id input :slot-id id :position position :id (ids/fn-slot-id input id)})]
    (prove! (and (= #{install} (get-in graph [:children-by-fn remote]))
                 (= 6 (count local)) (= 5 (count sources))
                 (= sources (set (map address (remove #{name-read} local))))
                 (= [package] (:target-path name-read))
                 (every? #(callback/exact-projection-fallback? [] (:projection-path %) %) local)))
    [{:drop (sort-by :id (concat outer (map #(dissoc % :author-id :author-label) local)))
      :callers (conj (set (map :fn-id outer)) install)
      :changes [{:member (member source 3) :rows (mapv #(paths/project remote source %) (sort sources))}
                {:member (member package 4) :rows [(paths/project remote package (address name-read))]}
                {:rows (mapv #(paths/project remote spec %) (sort reads))}]}]))


(defn replay
  [source plan history original trusted]
  (mounted/replay source plan history original trusted
                  {:operations {pick true} :companions {remote true}
                   :labels {pick [:versions :spec] remote [:spec :source :pkg-name]}
                   :observe-at proposal :version-kind :remote-version-input}))


(def ^:private interfaces
  {pick [[:spec false] [:pkg-name true] [:source true]]
   remote [[:spec false] [:source true] [:pkg-name true]]
   install [[:input false] [:source true] [:default false]]})


(defn- reader-addresses
  [idx graph uses a owner {:keys [ext-name captured?]}]
  (let [readers (if captured?
                  (routes/captured-readers graph owner ext-name)
                  (:readers (routes/supplied-reader-ownership graph owner ext-name)))
        links (into {} (map (juxt :from :source)) (:projections a))
        terminal (partial paths/terminal links uses owner)
        ;; The concrete-version branch projects :spec. Its original
        ;; nested reads are the same reads as the local :spec writer.
        normalize (fn [{:keys [uses] :as r}]
                    (if (and (= install owner) (#{:input :default} ext-name)
                             (= (first uses) (:id (paths/local-row idx remote (paths/slot idx remote "then")))))
                      (let [spec (paths/slot idx remote "spec")
                            row (paths/local-row idx install spec)]
                        (prove! (= [spec] (:projection-path (get-in idx [:by-id (first uses)]))))
                        (assoc-in r [:uses 0] (:id row)))
                      r))]
    (prove! (seq readers))
    (set (map (comp terminal normalize) readers))))


(defn- remote-frame
  [{:keys [list-paths] :as ctx} {:keys [closure analyze add-frame trusted]} idx owner]
  (let [[stamp graphs] (updates/activation ctx closure owner)
        a (analyze idx owner)
        _ (prove! (= :checked (:status a)))
        entries (mapv #(surface/public-free-entries owner %) graphs)
        _ (prove! (= (first entries) (last entries)))
        args (first entries)
        _ (prove! (= (mapv first (interfaces owner)) (mapv :ext-name args)))
        _ (prove! (= (cond (= remote owner) #{:spec} (= install owner) #{:default} :else #{})
                     (into #{} (map :ext-name) (filter :optional? args))))
        fields (into {} (map (juxt :ext-name :slot-id)) args)
        spec (paths/slot idx remote "spec")
        added (cond
                (= pick owner) [:pkg-name :source]
                (= remote owner) [:source :pkg-name]
                :else [:input :default])
        routes-for
        (fn [graph]
          (let [sites (partial reader-addresses idx graph @list-paths a owner)
                nested (fn [k]
                         (let [slot (fields k)]
                           (for [[[_ via] path] (sort (sites (one (filter #(= k (:ext-name %)) args))))
                                 :when (seq via)]
                             (paths/project owner slot [via path]))))
                shared (if (= remote owner)
                         (let [reads (:reads (selection idx graph @list-paths (fn [f] (f)) trusted))
                               port (paths/slot idx pick "source")]
                           (prove! (= (fields :source) port))
                           (mapv #(paths/project remote spec %) (sort reads)))
                         [])]
            (into shared (mapcat nested added))))
        rows (routes-for (first graphs))
        _ (prove! (= rows (routes-for (last graphs))))
        frame (updates/checked-frame ctx idx owner stamp (mapv fields added) rows)
        trial (add-frame idx frame)
        checked (analyze trial owner)]
    (prove! (= :checked (:status checked)))
    (doseq [g graphs e args :let [k (:ext-name e)] :when (not= :spec k)]
      (prove! (= #{[[owner []] [(fields k)]]} (reader-addresses trial g @list-paths checked owner e))))
    (assoc frame :expected (interfaces owner))))


(defn- optional-spec
  [{:keys [member-events target]} stamp plan owner]
  (let [slot (paths/slot target remote "spec")
        input (get-in target [:fns owner :input-type-fn-id])
        member (one (filter #(= slot (:slot-id %)) (get-in target [:members input])))
        prior (member-events (:id member))
        updated (assoc member :input-default {:value nil})
        version (merge updated (select-keys stamp [:branch-id :change-id :change-revision :created-at :author-id :author-label])
                       {:id (migration/derived-id :remote-spec-version (:id member) (:id stamp)) :fn-slot-id (:id member)})]
    (prove! (and (seq prior) (nil? (:input-default member)) (false? (get-in target [:fields slot :required]))
                 (every? #(and (= slot (:slot-id %)) (nil? (:input-default %)) (nil? (:deleted-at %))
                               (neg? (compare (:created-at %) (:created-at stamp)))) prior)))
    (-> plan
        (update-in [:additions :fn-slot] changes/revise :id (:id member) (constantly updated))
        (update-in [:additions :fn-slot-version] conj version))))


(defn installed
  [{:keys [target] :as ctx} plan {:keys [add-frame] :as ops}]
  (let [issues (filterv #(or (and (= :rename-projection-required (:code %)) (= pick (:id %)))
                             (and (= :cross-reference-input (:code %)) (= install (get-in target [:by-id (:id %) :fn-id]))))
                        (:exceptions plan))]
    (or (when (and (= 3 (count issues))
                   (= [pick] (mapv :id (filter #(= :rename-projection-required (:code %)) issues)))
                   (= #{"pkg-name" "source"}
                      (set (for [{:keys [code id]} issues :when (= :cross-reference-input code)]
                             (get-in target [:fields (first (get-in target [:by-id id :target-path])) :name])))))
          (try
            (let [[_ frames] (reduce (fn [[idx fs] owner]
                                       (let [frame (remote-frame ctx ops idx owner)]
                                         [(add-frame idx frame) (conj fs frame)]))
                                     [target []] [pick remote install])
                  stamp (one (set (mapcat :events frames)))
                  base (reduce (partial optional-spec ctx stamp) plan [remote install])]
              (actions/checked-plan target base ops frames issues))
            (catch clojure.lang.ExceptionInfo error
              (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
                (throw error)))))
        plan)))
