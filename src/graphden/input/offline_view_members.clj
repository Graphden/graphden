(ns graphden.input.offline-view-members
  "Route each membership filter once and keep keyword conversion local to its item."
  (:require
    [graphden.input.migration :as migration]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private app (partial ids/fn-id "app.views"))
(def ^:private members (app :view-members))
(def ^:private parsed (app :_vm-members))
(def ^:private convert (app :_view-filter-keyword-item))
(def ^:private axes [:exclude :namespaces :problems :name :unused :uses :effects :views :kinds])


(defn- defaults
  [idx plan owner names]
  (let [input (get-in idx [:fns owner :input-type-fn-id])
        fields (get-in idx [:members input])]
    (reduce (fn [p k]
              (let [field (paths/slot idx owner (name k))
                    member (one (filter #(= field (:slot-id %)) fields))
                    value (case k :name nil :unused false [])
                    attach (fn [row]
                             (prove! (and (= [input field] ((juxt :fn-id :slot-id) row)) (nil? (:input-default row))))
                             (assoc row :input-default {:value value}))]
                (prove! (false? (get-in idx [:fields field :required])))
                (-> p
                    (update-in [:additions :fn-slot] changes/revise :id (:id member) attach)
                    (update-in [:additions :fn-slot-version] changes/revise :fn-slot-id (:id member) attach))))
            plan names)))


(defn- axis
  [idx graph uses original k]
  (let [field (paths/slot idx members (name k))
        port (one (filter #(= (name k) (get-in idx [:fields (first (:target-path %)) :name])) (get-in idx [:bindings parsed])))
        writer (paths/local-row idx parsed (one (:projection-path port)))
        old (one (filter #(= (:id writer) (:id %)) (get-in graph [:bindings-by-fn parsed])))
        prior (dissoc port :author-id :author-label)
        readers (original #(:readers (routes/supplied-reader-ownership graph members k)))
        sites (set (map #(paths/alias-source idx (scoped/replay-address uses [(:uses %) [(:slot-id %)]])) readers))]
    (prove! (and (= field (paths/slot idx parsed (name k)))
                 (= (name k) (get-in graph [:slot-map (:slot-id old) :name]))
                 (= (:ref-fn-id old) (:ref-fn-id writer)) (= "ref" (:expression-kind writer))
                 (= "projection" (:expression-kind port)) (= [] (:projection-scope-path port))
                 (contains? sites [(:scope-path port) (:target-path port)])))
    {:moves [{:move [prior (assoc prior :scope-path [] :target-path [field])]}]
     :changes [{:rows [(paths/project members field [(:scope-path port) (:target-path port)])]}]}))


(defn- proposal
  [idx graph uses original _]
  (let [readers (original #(:readers (routes/supplied-reader-ownership graph convert :item)))
        item (paths/slot idx convert "item")
        rows (for [r readers :when (seq (:uses r))]
               (paths/project convert item (scoped/replay-address uses [(:uses r) [(:slot-id r)]])))]
    (prove! (and (= [members] (get-in idx [:fns parsed :parent-ids]))
                 (= ["item"] (get-in idx [:fns convert :lambda-params])) (= 12 (count rows))))
    (conj (mapv #(axis idx graph uses original %) axes)
          {:changes [{:rows (vec (sort-by :id rows))}] :callers [(app :api-view-members)]})))


(defn replay
  [source plan history original trusted]
  (let [pending (set (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan)))]
    (if (and (:graph history) (= 1 (count (:branch source))) (pending members) (pending parsed))
      (try
        (let [idx (ordinary/index-target source plan)
              base (reduce #(defaults idx %1 %2 axes) plan [members parsed (app :_explorer-members)])
              candidate (mounted/replay source base history original trusted
                                        {:operations {members true parsed true} :companions {convert true}
                                         :labels {members [:name :views :uses :effects :kinds :problems :namespaces :exclude :unused]
                                                  parsed [:request] convert [:item]}
                                         :observe-at proposal :version-kind :view-filter})]
          (if (identical? candidate base) plan candidate))
        (catch clojure.lang.ExceptionInfo error
          (if (= "graphden.input.offline-reader-paths" (some-> error ex-data :type namespace)) plan (throw error))))
      plan)))


(def ^:private explorer (app :explorer-view))
(def ^:private evaluation (app :_explorer-members))
(def ^:private identities [:uses :uses-all :also :also-all])
(def ^:private filters (remove #{:uses :views} axes))
(def ^:private use-field (ids/slot-id evaluation :use))


(defn- evaluation-slot
  [idx k]
  (if (= k :uses) use-field (paths/slot idx explorer (name k))))


(defn- identity-ports
  [idx graph uses original position k]
  (let [input (get-in idx [:fns evaluation :input-type-fn-id])
        field (evaluation-slot idx k)
        readers (original #(:readers (routes/supplied-reader-ownership graph evaluation k)))
        sites (set (map #(paths/alias-source idx (scoped/replay-address uses [(:uses %) [(:slot-id %)]])) readers))
        member {:fn-id input :slot-id field :id (ids/fn-slot-id input field) :position position}]
    (prove! (= 2 (count readers) (count sites)))
    (cond-> {:rows (mapv #(paths/project evaluation field %) (sort sites))
             :member (cond-> member (#{:uses-all :also-all} k) (assoc :input-default {:value []}))}
      (= k :uses) (assoc :slot (assoc (get-in idx [:fields (paths/slot idx explorer "uses")])
                                      :id field :name "use")))))


(defn- explorer-proposal
  [idx graph uses original _]
  (let [edge (paths/local-row idx explorer (paths/slot idx explorer "value"))
        label (fn [id public]
                {:id (migration/derived-id :explorer-use evaluation id)
                 :fn-id evaluation :scope-path [] :target-path [id] :public-name public :value-present false})
        forward (fn [k]
                  (let [field (paths/slot idx explorer (name k))
                        target (if (some #{k} identities) (evaluation-slot idx k) (paths/slot idx evaluation (name k)))]
                    (paths/project explorer field [[(:id edge)] [target]])))]
    (prove! (and (= evaluation (:ref-fn-id edge)) (= [members] (get-in idx [:fns evaluation :parent-ids]))
                 (= (ids/primitive-fn-id :fn-ref) (get-in idx [:fields (paths/slot idx explorer "uses") :type-fn-id]))))
    [{:labels [(label use-field "uses") (label (paths/slot idx evaluation "uses") "resolved-uses")]
      :changes (conj (mapv (partial identity-ports idx graph uses original) (range 9 13) identities)
                     {:rows (mapv forward (concat filters identities))})}]))


(defn replay-explorer
  [source plan history original trusted]
  (let [pending (set (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan)))]
    (if (and (:graph history) (= 1 (count (:branch source))) (pending explorer) (pending evaluation) (not (pending members)))
      (try
        (let [base (defaults (ordinary/index-target source plan) plan explorer (concat filters [:uses-all :also-all]))
              candidate (mounted/replay source base history original trusted
                                        {:operations {explorer true evaluation true}
                                         :labels [:name :effects :kinds :problems :namespaces :exclude :unused
                                                  :uses :uses-all :also :also-all]
                                         :observe-at explorer-proposal :version-kind :explorer-identity})]
          (if (identical? candidate base) plan candidate))
        (catch clojure.lang.ExceptionInfo error
          (if (= "graphden.input.offline-reader-paths" (some-> error ex-data :type namespace)) plan (throw error))))
      plan)))


(defn- filter-defaults
  [{:keys [target member-events]} owner names stamp]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        ports (group-by :slot-id (get-in target [:members input]))]
    (mapv (fn [key]
            (let [slot (paths/slot target owner (name key))
                  member (one (ports slot))
                  versions (member-events (:id member))
                  value (case key :name nil :unused false [])]
              (prove! (and (false? (get-in target [:fields slot :required]))
                           (not (:input-default member)) (seq versions)
                           (every? #(and (= (:branch-id stamp) (:branch-id %))
                                         (neg? (compare (:created-at %) (:created-at stamp)))) versions)))
              (assoc member :input-default {:value value})))
          names)))


(defn- explorer-frames
  [{:keys [root graph target projected member-events origins list-paths timeline] :as ctx}]
  (let [physical (update target :bindings #(update-vals % (fn [bindings] (remove :public-root bindings))))
        build-proposal #(one (explorer-proposal physical % @list-paths (fn [f] (f)) nil))
        {:keys [labels changes] :as evidence} (build-proposal graph)
        rows (mapcat :rows changes)
        generated (concat rows labels)
        sources (distinct (mapcat :scope-path rows))
        events (mapv #(revisions/single-root-event root (projected %)) sources)
        stamp (first (sort-by :id events))
        new-ports (vec (keep :member changes))
        slots (into {} (map (juxt :id identity)) (keep :slot changes))
        reads (group-by :fn-id rows)
        frame (fn [owner names]
                {:owner owner :input (get-in target [:fns owner :input-type-fn-id])
                 :routes (reads owner) :events [stamp]
                 :installed-defaults (filter-defaults ctx owner names stamp)
                 :adapter-stamps (zipmap (map :id generated) (repeat stamp))})]
    (prove! (and (= 11 (count (reads explorer))) (= 8 (count (reads evaluation)))
                 (= 4 (count new-ports)) (= #{use-field} (set (keys slots)))
                 (every? some? events) (:change-id stamp)
                 (apply = (map (juxt :change-id :change-revision :created-at :author-id :author-label) events))
                 (= evidence (build-proposal ((:graph @timeline) (:created-at stamp))))
                 (not (get-in target [:fields use-field]))
                 (not-any? #(member-events (:id %)) new-ports)
                 (not-any? #(or (projected (:id %)) (get-in target [:by-id (:id %)])
                                (let [writer (origins [[(:fn-id %) (:scope-path %)] (:target-path %)])]
                                  (if (= "resolved-uses" (:public-name %))
                                    (not= (app :_explorer-uses) (get-in target [:by-id writer :ref-fn-id]))
                                    writer))) generated)))
    [(frame explorer (concat filters [:uses-all :also-all]))
     (assoc (frame evaluation axes) :members new-ports :slots slots :labels labels)]))


(defn installed-explorer
  "Restore the shared filter readers when their writers first appear together.
   Preserve older membership versions, including previous axis positions."
  [{:keys [target installed original timeline] :as ctx} plan
   {:keys [install install-defaults resolve-plan analyze]}]
  (let [owners #{explorer evaluation}
        pending (filterv #(and (= :rename-projection-required (:code %)) (owners (:id %))) (:exceptions plan))]
    (or
      (when (and (= owners (set (map :id pending)))
                 (every? #(and (installed %) (migration/same-edn? (installed %) (original %))
                               ((:reader-isolated? @timeline) %)) owners))
        (try
          (let [frames (explorer-frames ctx)
                result (install target (reduce install-defaults plan frames) frames pending)
                current (:target (resolve-plan result))
                expected (set (concat filters identities))]
            (when (every? (fn [owner]
                            (let [analysis (analyze current owner)
                                  ports (get-in analysis [:public-input :root :fields])]
                              (and (= :checked (:status analysis))
                                   (= (count expected) (count ports)) (= expected (set (map :name ports)))
                                   (not-any? :required-now? ports)))) owners)
              result))
          (catch clojure.lang.ExceptionInfo error
            (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
              (throw error)))))
      plan)))
