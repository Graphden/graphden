(ns graphden.input.offline-declared-aliases
  "Recover declared aliases installed before their numbered readers."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as env]))


(defn- declaration
  "An unnumbered change proves an existing declaration, never the date of
   a new projection. The original and copy must retain the same provenance."
  [{:keys [root histories memberships member-events]} owner {:keys [id fn-id slot-id position]}]
  (let [origin (memberships id)
        [source & earlier] (get-in histories [:fn-slot (:id origin)])
        [copy & more] (member-events id)
        stamp #(select-keys % [:change-id :change-revision :created-at :branch-id :author-id :author-label])]
    (when (and source copy (empty? earlier) (empty? more)
               (= owner (:fn-id origin) (:fn-id source)) (= (:id origin) (:fn-slot-id source))
               (= id (:fn-slot-id copy)) (= fn-id (:fn-id copy))
               (= position (:position source) (:position copy)) (= slot-id (:slot-id source) (:slot-id copy))
               (= (stamp source) (stamp copy)) (= root (:branch-id source)) (inst? (:created-at source))
               (uuid? (:change-id source)) (nil? (:change-revision source))
               (every? #(not-any? % [:deleted-at :merge-edge-id :merge-source-version-id :merge-selected-version-id
                                     :input-default]) [source copy]))
      copy)))


(defn- sites
  [graph owner uses {:keys [ext-name slot-id]}]
  (let [readers (:readers (env/supplied-reader-ownership graph owner ext-name))]
    (when (and (seq readers) (every? #(and (= slot-id (:slot-id %)) (empty? (:callbacks %))
                                           (nil? (:item-id %)) (seq (:uses %))) readers))
      (mapv #(scoped/replay-address uses [(:uses %) [slot-id]]) readers))))


(defn- matches?
  [graph owner entries uses active]
  (let [groups (mapv (partial sites graph owner uses) entries)
        expected (mapcat identity groups)]
    (and (every? seq groups) (= (count expected) (count active))
         (= (set expected) (set (map (juxt :scope-path :target-path) active))))))


(defn- port
  [{:keys [target stock] :as ctx} owner members expected {:keys [ext-name optional? slot-id captured?]}]
  (let [[member & more] (filter #(= slot-id (get-in target [:fields (:slot-id %) :source-slot-id])) members)
        field (get-in target [:fields (:slot-id member)])
        original (get-in target [:fields slot-id])
        desired (expected (:id member))
        edit (when optional? {:input-default {:value nil}})]
    (when (and member (empty? more) (not captured?)
               (= (name ext-name) (:name field) (:name original))
               (= (:type-fn-id original) (:type-fn-id field)) (= (:required field) (not optional?))
               (= (select-keys (merge member edit) [:slot-id :position :fn-id :input-default])
                  (select-keys desired [:slot-id :position :fn-id :input-default]))
               (migration/same-edn? (get-in stock [:fields (:id field) :type-fn-id]) (:type-fn-id field)))
      (when-let [event (declaration ctx owner member)]
        {:event event :field (:id field) :source slot-id :default edit}))))


(defn frame
  [{:keys [target stock timeline list-paths origins projected] :as ctx} owner routes steps cuts]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        members (get-in target [:members input])
        expected (into {} (map (juxt :id identity)) (get-in stock [:members input]))
        entries (surface/public-free-entries owner (:graph ctx))
        ports (mapv (partial port ctx owner members expected) entries)
        links (into {} (map (juxt :field :source)) ports)
        dates (into {} (for [r routes]
                         [(:id r) (last (sort (map (comp :created-at steps) (:scope-path r))))]))
        start (first (sort (vals dates)))]
    (when (and start (seq entries) (every? some? ports)
               (= (count entries) (count links)) (= (set (keys links)) (set (mapcat :projection-path routes)))
               (every? #(neg? (compare (get-in % [:event :created-at]) start)) ports)
               (every? (fn [{:keys [id fn-id scope-path target-path projection-path]}]
                         (and (= owner fn-id) (= 1 (count projection-path))
                              (= target-path [(links (first projection-path))])
                              (not (projected id)) (not (origins [[owner scope-path] target-path])))) routes)
               (every? cuts (vals dates))
               (every? (fn [cut]
                         (matches? ((:graph @timeline) cut) owner entries @list-paths
                                   (filter #(not (pos? (compare (dates (:id %)) cut))) routes)))
                       (subseq cuts >= start)))
      {:owner owner :input input :steps steps :routes routes :events (mapv :event ports)
       :defaults (into {} (keep (fn [{:keys [default event]}] (when default [(:fn-slot-id event) default]))) ports)})))
