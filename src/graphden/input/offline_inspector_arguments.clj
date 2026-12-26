(ns graphden.input.offline-inspector-arguments
  "Recover the inspector's argument rows and inherited free argument input."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-forwarded-defaults :as forwarded]
    [graphden.input.offline-public-aliases :as aliases]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private editor (partial ids/fn-id "app.editor"))
(def ^:private rows (editor :_insp-arg-rows))
(def ^:private entries (editor :_insp-entries))
(def ^:private request (migration/derived-id :query-request-field (ids/fn-id "app.lookups" :fn-id-param)))


(defn- writer-event
  [{:keys [histories root projected origins]} owner field callee]
  (let [id (ids/binding-id owner field)
        source (revisions/single-root-event root (get-in histories [:binding id]))
        event (revisions/single-root-event root (projected id))]
    (prove! (and source event (= id (origins [[owner []] [field]]))
                 (= [owner field callee] (mapv source [:fn-id :slot-id :ref-fn-id]))
                 (migration/same-edn? (migration/path-binding {} source true) event)))
    event))


(defn- entry-frame
  [{:keys [target memberships origins root member-events] :as ctx} input graph copied]
  (let [parent (ids/fn-id "web.crud" :free-arg-entries)
        row (one (get-in target [:bindings entries]))
        field (one (:target-path row))
        port (forwarded/optional-field-id field)
        member (one (filter #(= field (:slot-id %)) (get-in target [:members input])))
        origin (memberships (:id member))
        parent-input (get-in target [:fns parent :input-type-fn-id])
        inherited (one (filter #(= port (:slot-id %)) (get-in target [:members parent-input])))
        stamp (revisions/single-root-event root (member-events (:id inherited)))
        original (get-in graph [:binding-by-fn-slot [entries field]])
        trace (routes/reference-reader-index graph entries original {})
        [writer readers] (one (:readers-by-origin trace))
        event (writer-event ctx entries field (editor :_insp-fn-id))]
    (prove! (and (= [parent] (get-in target [:fns entries :parent-ids]))
                 (= parent (:fn-id origin)) (= (:id inherited) (migration/derived-id :membership parent (:id origin)))
                 (= {:value nil} (:input-default inherited)) (nil? (:input-default member))
                 stamp (= (:created-at stamp) (:created-at (copied entries member)))
                 (nil? (origins [[entries []] [port]]))
                 (= (:id row) (:binding-id writer) (:input-binding-id event))
                 (:complete? trace) (seq readers)
                 (every? #(and (= :fn-id (:name %)) (empty? (:callbacks %))
                               (= (:slot-id %) (get-in target [:fields field :source-slot-id])
                                  (get-in target [:fields port :source-slot-id]))) readers)))
    {:owner entries :input input :defaults {(:id member) (select-keys inherited [:slot-id :input-default])}
     :edits {(:id row) {:target-path [port]}}}))


(defn- captured
  [{:keys [list-paths stock] :as ctx} input graph label callee position]
  (let [field (paths/slot stock rows (name label))
        event (writer-event ctx rows field (editor callee))
        member (one (filter #(= field (:slot-id %)) (get-in stock [:members input])))
        row (get-in graph [:binding-by-fn-slot [rows field]])
        trace (routes/reference-reader-index graph rows row {})
        [origin sites] (one (:readers-by-origin trace))
        func (ids/slot-id (ids/fn-id "core.hof" :map) :func)
        callback [rows func (editor :_insp-arg-row) (ids/binding-id rows func)]]
    (prove! (and (:complete? trace) (= (:binding-id origin) (:input-binding-id event))
                 (= position (:position member)) (seq sites)))
    {:member member :birth event
     :routes (mapv (fn [{:keys [callbacks slot-id uses item-id] key :name}]
                     (prove! (and (= label key) (= [callback] callbacks) (nil? item-id) (= field slot-id)))
                     (paths/project rows field (scoped/replay-address @list-paths [uses [slot-id]])))
                   (sort-by :uses sites))}))


(defn- row-frame
  [ctx input graph]
  (let [captures [(captured ctx input graph :free :_insp-free-args 2)
                  (captured ctx input graph :bound :_insp-bound 3)]]
    {:owner rows :input input :members (mapv :member captures)
     :births (into {} (map (juxt (comp :slot-id :member) :birth)) captures)
     :routes (into [] (mapcat :routes) captures)}))


(defn- request-reads
  [graph owner analysis uses]
  (let [links (into {} (map (juxt :from :source)) (:projections analysis))
        sites (:readers (routes/supplied-reader-ownership graph owner :request))
        terminals (set (map (partial aliases/terminal links uses owner) sites))
        fields (filter #(= :input-field (:kind %)) (vals (get-in analysis [:public-input :routes])))]
    (prove! (and (= [:request] (mapv :ext-name (surface/public-free-entries owner graph)))
                 (= :checked (:status analysis)) (seq sites)
                 (= (count terminals) (count fields)) (= terminals (set (map :address fields)))
                 (every? #(and (= :request (:name %)) (:whole-bindable? %)) fields)))
    (mapv (fn [[[_ via] path]] (paths/project owner request [via path])) (sort terminals))))


(defn- frame
  [{:keys [target root timeline member-events projected origins list-paths] :as ctx}
   {:keys [closure copied analyze add-frame member?]} owner]
  (let [nodes (closure owner)
        input (get-in target [:fns owner :input-type-fn-id])
        event (last (sort-by (juxt :created-at :id) (revisions/closure-events ctx nodes)))
        child (if (= rows owner) (editor :_insp-free-args) (editor :_insp-fn-id))
        child-input (get-in target [:fns child :input-type-fn-id])
        source (one (filter #(= request (:slot-id %)) (get-in target [:members child-input])))
        activation (revisions/single-root-event root (member-events (:id source)))
        revision (juxt :branch-id :change-id :change-revision)]
    (prove! (and (seq nodes) (nodes child) (uuid? (:change-id event)) (revisions/single-root-event root [event])
                 (= (revision activation) (revision event)) (not (pos? (compare (:created-at activation) (:created-at event))))))
    (let [g ((:graph @timeline) (:created-at event))
          base (if (= rows owner) (row-frame ctx input g) (entry-frame ctx input g copied))
          analysis (analyze (add-frame target base) owner)
          request-rows (request-reads g owner analysis @list-paths)
          routes (into (vec (:routes base)) request-rows)
          member {:id (ids/fn-slot-id input request) :fn-id input :slot-id request
                  :position (if (= owner rows) 4 1)}
          members (conj (vec (:members base)) member)]
      (prove! (and (every? member? members) (not-any? (comp member-events :id) members)
                   (= (count routes) (count (set (map :id routes))))
                   (not-any? #(or (projected (:id %)) (origins [[owner (:scope-path %)] (:target-path %)])) routes)))
      (assoc base :members members :routes routes :events [event]
             :adapter-stamps (zipmap (map :id routes) (repeat event))))))


(defn replay
  [{:keys [target installed original] :as ctx} plan {:keys [install analyze resolve-plan] :as ops}]
  (let [issues (filterv #(or (and (= :rename-projection-required (:code %)) (= entries (:id %)))
                             (and (= :cross-reference-input (:code %)) (= rows (get-in target [:by-id (:id %) :fn-id]))))
                        (:exceptions plan))]
    (or
      (when (and (= 3 (count issues)) (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) [entries rows]))
        (try
          (let [[entry arguments :as frames] (mapv (partial frame ctx ops) [entries rows])]
            (prove! (= (set (map :id issues)) (conj (set (map :input-binding-id (vals (:births arguments)))) (:owner entry))))
            (let [result (install target plan frames issues)
                  after (:target (resolve-plan result))]
              (when (and after (every? (fn [id]
                                         (let [a (analyze after id)]
                                           (and (= :checked (:status a))
                                                (= [[:request true]] (mapv (juxt :name :required-now?) (get-in a [:public-input :root :fields]))))))
                                       [entries rows]))
                result)))
          (catch clojure.lang.ExceptionInfo error
            (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
              (throw error)))))
      plan)))
