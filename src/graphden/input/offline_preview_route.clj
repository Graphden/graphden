(ns graphden.input.offline-preview-route
  "Match HTML list operands to their checked writers before installing /preview."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-callback-maps :as callbacks]
    [graphden.input.offline-editor-queries :as queries]
    [graphden.input.offline-method-captures :as captures]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private handler (ids/fn-id "app.editor" :_pv-handler))
(def ^:private route (ids/fn-id "app.routes" :preview-page))


(def ^:private options
  (into {} (map (fn [[k n]] [(ids/fn-id "web.html" n) k]))
        [[:title :_html-title-children] [:head :_html-head-children]
         [:body :_html-body-children-head] [:scripts :_html-body-children]]))


(defn- literal-uses
  [{:keys [original-items item-history rows list-uses branch]} sites]
  (into {}
        (for [id (set (mapcat :uses sites))
              :let [item (original-items id)]
              :when (and item (not (list-uses id)))]
          (let [stamp (one (item-history id))
                fragment (:binding-id item)
                row (rows id)
                builder (:ref-fn-id (rows fragment))]
            (prove! (and (= branch (:branch-id stamp)) (nil? (:deleted-at stamp))
                         (nil? (:org-id item)) (= (dissoc item :org-id) (select-keys (assoc stamp :id (:item-id stamp)) (keys item)))
                         (= id (ids/binding-list-item-id fragment (:position item)))
                         (= [builder [] "ref" (migration/derived-id :html-literal-element (:ref-fn-id item))]
                            (mapv row [:fn-id :scope-path :expression-kind :ref-fn-id]))))
            [id {:revision (:change-revision stamp) :path [fragment id]}]))))


(defn- chain
  [links start]
  (loop [at start seen #{} path []]
    (prove! (and (not (seen at)) (< (count path) 64)))
    (if-let [source (links at)]
      (recur source (conj seen at) (conj path at))
      (conj path at))))


(defn- html
  [analysis {:keys [rows list-uses] :as context} writer reads]
  (let [option? #(options (get-in % [:reader :fn-id]))
        selected (filter option? reads)
        uses (literal-uses context (map :reader selected))
        links (into {} (map (juxt :from :source)) (:projections analysis))
        binding (fn [[[_ scope] _ :as address]] (get-in analysis [:scopes scope :bindings address :binding-id]))]
    (prove! (= (zipmap (vals options) (repeat 3)) (frequencies (map option? selected))))
    {:uses uses :remaining (remove option? reads)
     :titles
     (into []
           (keep (fn [{:keys [reader fallback] field-keys :keys :as site}]
                   (let [{:keys [name item-id slot-id fn-id]} reader
                         item (rows item-id)
                         [via] (scoped/replay-address (merge list-uses uses) [(subvec (:uses reader) 1) []])
                         scope (into via (:scope-path item))
                         concat? (contains? #{:scripts :head} name)
                         start (if concat?
                                 [[handler (conj scope item-id)] [(ids/slot-id (:ref-fn-id item) :value)]]
                                 [[handler scope] (:target-path item)])
                         path (chain links start)
                         [[_ parent] field :as source] (last path)]
                     (prove! (and (= name (option? site)) (= writer (first (:uses reader)))
                                  (= fn-id (:fn-id item) (get-in analysis [:scopes via :fn-id]))
                                  (= item-id (binding [[handler scope] (:target-path item)]))
                                  (= :writer (:kind fallback)) (= (:binding-id fallback) (binding source))))
                     (if (= :title name)
                       (let [[[_ prefix] target :as selection] (last (butlast path))]
                         (prove! (and (= [slot-id] field-keys) (= prefix parent) (= [(:slot-id fallback)] field)))
                         {:address [prefix target] :projection (binding selection) :keys field-keys
                          :fallback {:expression-kind "projection" :value-present false
                                     :projection-scope-path parent :projection-path field}})
                       (do (prove! (nil? field-keys)) nil)))))
           selected)}))


(defn- restore
  [source plan {:keys [births cuts]} original trusted selection]
  (let [idx (ordinary/index-target source plan)
        frozen (view/collect-frozen handler idx)
        analysis (:analysis (compile/compile-stored frozen handler trusted))
        birth (births handler)
        _ (prove! (and (= :checked (:status analysis)) (= birth (births route)) (contains? cuts birth)))
        installed (original #(callbacks/replay-preview source plan selection (partial html analysis)))
        _ (prove! installed)
        candidate (callbacks/compact-selectors source installed)
        at (revisions/structured-target-at source candidate)
        check (memoize (fn [ctx]
                         (let [a (:analysis (compile/compile-stored ctx route trusted))]
                           (prove! (and (= :checked (:status a)) (empty? (get-in a [:public-input :root :fields])))))))]
    (doseq [cut (subseq cuts >= birth)]
      (let [current (ordinary/index-target (at cut) {})
            storage (assoc current :bindings (:by-id current))]
        (doseq [id [route handler] row (get-in current [:bindings id])]
          (inputs/validate-row! storage row))
        (check (view/collect-frozen route current))))
    candidate))


(defn replay
  [source plan history original trusted selection]
  (let [pending (set (keep #(when (= :cross-reference-input (:code %)) (:id %)) (:exceptions plan)))]
    (if (and (:graph history) (some #(and (= route (:fn-id %)) (pending (:id %))) (:binding source)))
      (try (restore source plan history original trusted selection)
           (catch clojure.lang.ExceptionInfo error
             (if (contains? #{"graphden.input.offline-reader-paths" "graphden.input.source-env-routes" "input" "types" "compile"}
                            (some-> error ex-data :type namespace))
               plan
               (throw error))))
      plan)))


(defn- capture-default
  [field proposal]
  (let [selected (into #{} (keep #(when (= ["keyword" "default"] (nth % 2)) (first %)))
                       (get-in proposal [:constraint 2]))]
    (when (= 19 (count selected))
      (when-let [constraint (captures/capture-selectors proposal selected field :default field)]
        (assoc proposal :constraint constraint)))))


(defn- mounted-arguments
  [{:keys [target member-events origins projected]} writer entries {:keys [scope activation]}]
  (let [input (get-in target [:fns handler :input-type-fn-id])
        via (conj scope (:id writer))
        members (mapv (fn [{:keys [slot-id ext-name]} pos]
                        (cond-> {:id (ids/fn-slot-id input slot-id) :fn-id input :slot-id slot-id :position pos}
                          (= :default ext-name) (assoc :input-default {:value nil})))
                      entries (range 1 4))
        labels (mapv (fn [{:keys [slot-id ext-name]}]
                       {:id (migration/derived-id :public-root route via [slot-id])
                        :fn-id route :scope-path via :target-path [slot-id] :value-present false
                        :public-name (name ext-name) :public-root true}) entries)]
    (prove! (and (= [0] (mapv :position (get-in target [:members input])))
                 (not-any? #(member-events (:id %)) members)
                 (not-any? #(or (origins [[route via] (:target-path %)]) (projected (:id %))) labels)))
    [{:owner handler :input input :members members :events [activation]}
     {:owner route :routes labels :adapter-stamps (zipmap (map :id labels) (repeat activation))}]))


(defn- installed-plan
  [{:keys [target graph] :as ctx} plan {:keys [analyze trusted install resolve-plan]} writer]
  (let [entries (surface/public-free-entries handler graph)
        ports (surface/public-free-entries route graph)
        analysis (analyze target handler)
        shared (queries/panel-labels handler (remove #(#{:title :body} (:ext-name %)) entries) analysis nil)
        names (juxt :slot-id :ext-name)]
    (prove! (and (= [:request :title :default :body :storage-query] (mapv :ext-name entries))
                 (= [:title :default :body] (mapv :ext-name ports))
                 (every? #(and (:optional? %) (:captured? %)) ports)
                 (= [handler (ids/fn-id "app.lookups" :_nsp-step) handler] (mapv :via ports))
                 (= (mapv names ports) (mapv names (filter :optional? entries)))
                 (= 46 (count shared))))
    (let [[trial proposal] (callbacks/install-preview ctx plan trusted writer shared (partial html analysis)
                                                      (partial capture-default (:slot-id (second ports))))]
      (prove! proposal)
      (let [frames (mounted-arguments ctx writer ports proposal)
            result (install target trial frames [])
            after (:target (resolve-plan result))]
        (doseq [[id original] [[route ports] [handler entries]]]
          (let [checked (analyze after id)
                fields (get-in checked [:public-input :root :fields])]
            (prove! (and (= :checked (:status checked))
                         (= (frequencies (map (juxt :ext-name (comp not :optional?)) original))
                            (frequencies (map (juxt :name :required-now?) fields)))))))
        result))))


(defn installed
  [{:keys [graph original] installed-row :installed :as ctx} plan ops]
  (let [[writer & extra] (filter #(= handler (:ref-fn-id %)) (get-in graph [:bindings-by-fn route]))]
    (if (and writer (empty? extra)
             (some #(= [:cross-reference-input (:id writer)] ((juxt :code :id) %)) (:exceptions plan))
             (every? #(and (installed-row %) (migration/same-edn? (installed-row %) (original %))) [handler route]))
      (try (installed-plan ctx plan ops writer)
           (catch clojure.lang.ExceptionInfo error
             (if (contains? #{"graphden.input.offline-reader-paths" "graphden.input.source-env-routes" "input" "types" "compile"}
                            (some-> error ex-data :type namespace))
               plan
               (throw error))))
      plan)))
