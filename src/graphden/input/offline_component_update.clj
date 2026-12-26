(ns graphden.input.offline-component-update
  "Connect a component's update record to the arguments of its inherited reducer."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-action-frames :as actions]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private menu (partial ids/fn-id "app.ui-account-menu"))
(def ^:private parent (menu :account-menu-update))
(def ^:private owner (menu :root-update))


(defn- activation
  [{:keys [installed original root] :as ctx} closure id]
  (let [nodes (closure id)
        event (last (sort-by (juxt :created-at :id) (revisions/closure-events ctx nodes)))]
    (prove! (and (seq nodes) (installed id) (migration/same-edn? (installed id) (original id))
                 (revisions/single-root-event root [event])))
    event))


(defn- approved-members
  [{:keys [target stock member-events]} input fields]
  (let [members (get-in stock [:members input])]
    (mapv (fn [position field]
            (let [m (one (filter #(= field (:slot-id %)) members))]
              (prove! (and (= [input position] ((juxt :fn-id :position) m))
                           (nil? (:input-default m)) (not (member-events (:id m)))
                           (not-any? #(= field (:slot-id %)) (get-in target [:members input]))))
              m)) (range 3 (+ 3 (count fields))) fields)))


(defn- shared-reads
  [{:keys [graph stock timeline list-paths projected origins]} id a stamp ports]
  (let [before ((:graph @timeline) (:created-at stamp))
        entries (surface/public-free-entries id graph)
        paths (fn [g] (mapcat (comp second (partial actions/public-reads g id a @list-paths ports)) entries))
        rows (vec (paths graph))
        approved (filterv #(and (= "projection" (:expression-kind %)) (seq (:scope-path %))) (get-in stock [:bindings id]))
        shape #(set (map (fn [row] (dissoc row :id)) %))]
    (prove! (and (= :checked (:status a)) (= entries (surface/public-free-entries id before))
                 (= rows (paths before)) (= (count rows) (count approved) (count (shape rows)))
                 (migration/same-edn? (shape rows) (shape approved))
                 (not-any? #(or (projected (:id %)) (origins [[id (:scope-path %)] (:target-path %)])) approved)))
    approved))


(defn- reducer-frame
  [{:keys [target graph] :as ctx} {:keys [analyze closure]} trial]
  (let [stamp (activation ctx closure parent)
        input (get-in target [:fns parent :input-type-fn-id])
        entries (surface/public-free-entries parent graph)
        [event state context] (mapv :slot-id entries)
        field (ids/slot-id parent :context)
        type (get-in target [:fields context :type-fn-id])
        rows (shared-reads ctx parent (analyze trial parent) stamp {:context field})]
    (prove! (and (= [:event :state :context] (mapv :ext-name entries))
                 (not-any? :optional? entries) (uuid? type) (not (get-in target [:fields field]))
                 (= #{owner} (set (get-in graph [:children-by-fn parent])))
                 (empty? (get-in graph [:children-by-fn owner]))))
    {:owner parent :input input :events [stamp] :routes rows
     :slots {field {:id field :name "context" :type-fn-id type :required true :org-id nil}}
     :members (approved-members ctx input [event state field])
     :adapter-stamps (zipmap (map :id rows) (repeat stamp))}))


(defn- checked-writer
  [{:keys [histories root projected origins graph]} stamp row]
  (let [{:keys [id target-path]} row
        field (one target-path)
        source (revisions/single-root-event root (get-in histories [:binding id]))
        event (revisions/single-root-event root (projected id))
        writer (get-in graph [:binding-by-fn-slot [owner field]])
        label (keyword (get-in graph [:slot-map field :name]))
        trace (routes/reference-reader-index graph owner writer {})
        [origin sites] (one (:readers-by-origin trace))]
    (prove! (and source event (= (:created-at stamp) (:created-at event))
                 (= id (:binding-id source) (:binding-id origin) (:id writer) (origins [[owner []] target-path]))
                 (migration/same-edn? (migration/path-binding {} source true) event)
                 (migration/same-edn? (migration/path-binding {} writer false) row)
                 (:complete? trace) (seq sites) (= (set sites) (set (:readers (routes/supplied-reader-ownership graph parent label))))))
    [label row]))


(defn- root-frame
  [{:keys [graph target projected origins stock] :as ctx} {:keys [closure analyze add-frame]} trial]
  (let [stamp (activation ctx closure owner)
        input (get-in target [:fns owner :input-type-fn-id])
        entries (surface/public-free-entries owner graph)
        writers (into {} (map (partial checked-writer ctx stamp)) (get-in target [:bindings owner]))
        {id :id [source] :target-path} (:context writers)
        field (ids/slot-id parent :context)
        lexical (migration/derived-id :lexical-field id)
        link (one (filter #(= [field] (:target-path %)) (get-in stock [:bindings owner])))
        type (get-in target [:fields source :type-fn-id])
        [arg fallback] (mapv :slot-id entries)
        base {:owner owner :input input :events [stamp] :routes [link]
              :edits {id {:target-path [lexical]}}
              :slots {lexical {:id lexical :name (str "$lexical-" id) :type-fn-id type :required false}}
              :members (approved-members ctx input [lexical arg fallback (one (:target-path (:event writers))) (one (:target-path (:state writers)))])}]
    (prove! (and (= [parent] (get-in target [:fns owner :parent-ids]))
                 (= [[:input false] [:default true]] (mapv (juxt :ext-name :optional?) entries))
                 (= 3 (count writers) (count (get-in target [:bindings owner])))
                 (not (get-in target [:fields lexical])) (= type (get-in trial [:fields field :type-fn-id]))
                 (not (origins [[owner []] [field]])) (not (projected (:id link)))
                 (= [owner [] "projection" [] [lexical]] (mapv link [:fn-id :scope-path :expression-kind :projection-scope-path :projection-path]))))
    (let [a (analyze (add-frame trial (update base :members #(remove (comp #{arg fallback} :slot-id) %))) owner)
          rows (into [link] (shared-reads ctx owner a stamp {}))]
      (assoc base :routes rows :adapter-stamps (zipmap (map :id rows) (repeat stamp))))))


(defn- restore
  [{:keys [graph stock target] :as ctx} plan {:keys [candidate add-frame install resolve-plan analyze contract] :as ops} issues]
  (let [helpers (mapv (comp candidate menu) [:_account-menu-empty :_account-menu-item-count :_account-menu-last-index])]
    (prove! (every? some? helpers))
    (let [trial (reduce add-frame target helpers)
          reducer (reducer-frame ctx ops trial)
          root (root-frame ctx ops (add-frame trial reducer))
          frames (conj helpers reducer root)
          result (install target plan frames issues)
          after (:target (resolve-plan result))]
      (prove! after)
      (doseq [{id :owner} frames]
        (let [a (analyze after id)]
          (prove! (and (migration/same-edn? (contract stock id) (contract after id))
                       (= :checked (:status a))
                       (= (mapv (juxt :ext-name (comp not :optional?)) (surface/public-free-entries id graph))
                          (mapv (juxt :name :required-now?) (get-in a [:public-input :root :fields])))))))
      result)))


(defn replay
  [{:keys [target] :as ctx} plan ops]
  (let [issues (filterv #(and (= :cross-reference-input (:code %))
                              (= owner (get-in target [:by-id (:id %) :fn-id]))) (:exceptions plan))]
    (or (when (= 3 (count issues))
          (try
            (restore ctx plan ops issues)
            (catch clojure.lang.ExceptionInfo error
              (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
                (throw error)))))
        plan)))


(defn- component-default
  [{:keys [graph timeline target projected origins] :as ctx} {:keys [analyze closure]} id]
  (let [stamp (activation ctx closure id)
        entry (one (surface/public-free-entries id graph))
        slot (ids/slot-id (ids/fn-id "core.collections" :get) :default)
        a (analyze target id)
        leaves (for [[_ route] (get-in a [:public-input :routes]) :when (= :input-field (:kind route))] route)
        readers (mapcat :external-captures (vals (:closures a)))
        destinations (set (map :target readers))
        paths (mapv (comp second first :address) leaves)
        destination #(get-in target [:by-id (peek %) :ref-fn-id])
        source (one (filter #(= owner (destination %)) paths))
        route (fn [via]
                (let [leader? (= source via)]
                  (merge {:id (migration/derived-id (if leader? :public-root :public-reader) id via [slot])
                          :fn-id id :scope-path via :target-path [slot] :public-root true :value-present false}
                         (if leader?
                           {:public-name "default"}
                           {:expression-kind "projection" :projection-scope-path source :projection-path [slot]}))))
        rows (mapv route (sort paths))]
    (prove! (and (= :checked (:status a))
                 (= {:ext-name :default :slot-id slot :optional? true :captured? true :via owner} entry)
                 (= [entry] (surface/public-free-entries id ((:graph @timeline) (:created-at stamp))))
                 (= (if (= id (menu :_root-update-field)) #{owner} #{owner (menu :_root-base-view)})
                    (set (map destination paths)))
                 (= (count readers) (count destinations) (count leaves) (count (set (map destination paths))))
                 (= destinations (set (map :address leaves)))
                 (every? #(= (if (= source (second (first (:target %)))) [] [:default]) (:value-path %)) readers)
                 (every? (fn [{:keys [address required-now? whole-bindable? completion-type name]}]
                           (and (= id (ffirst address)) (= [slot] (second address))
                                (false? required-now?) whole-bindable? (= :any completion-type) (= :default name))) leaves)
                 (not-any? #(or (projected (:id %)) (origins [[id (:scope-path %)] [slot]])) rows)))
    {:owner id :input (get-in target [:fns id :input-type-fn-id]) :routes rows :events [stamp]
     :adapter-stamps (zipmap (map :id rows) (repeat stamp))}))


(defn component-defaults
  [{:keys [target] :as ctx} plan {:keys [install analyze resolve-plan] :as ops}]
  (let [ids (mapv menu [:_root-update-field :_root-view-field :account-menu-component])]
    (if (every? #(and (get-in target [:fns %]) (not-any? :public-root (get-in target [:bindings %]))) ids)
      (try
        (let [frames (mapv (partial component-default ctx ops) ids)
              result (install target plan frames [])
              after (:target (resolve-plan result))]
          (doseq [id ids]
            (let [a (analyze after id)]
              (prove! (and (= :checked (:status a))
                           (= [[:default false]] (mapv (juxt :name :required-now?) (get-in a [:public-input :root :fields])))))))
          result)
        (catch clojure.lang.ExceptionInfo error
          (if (= ::paths/unsupported (:type (ex-data error))) plan (throw error))))
      plan)))
