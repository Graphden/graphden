(ns graphden.input.offline-registry-panels
  "Install the shared package table and the request inputs of its five handlers."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.ambient-method :as method]
    [graphden.input.migration :as migration]
    [graphden.input.offline-method-readers :as methods]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private registry (partial ids/fn-id "app.registry"))
(def ^:private attrs (ids/slot-id (ids/fn-id "web.html" :hiccup) :attrs))
(def ^:private display (registry :_partial-packages-panel-handler))
(def ^:private install-handler (registry :_pkg-install-panel-handler))
(def ^:private fork-handler (registry :_pkg-fork-panel-handler))
(def ^:private update-handler (registry :_pkg-update-panel-handler))
(def ^:private publish-handler (registry :_pkg-publish-panel-handler))
(def ^:private owned (registry :_fork-owned-names))


(def ^:private panels
  [[(registry :partial-packages-panel) display [:attrs]]
   [(registry :api-packages-panel-update) update-handler [:spec :request :attrs]]
   [(registry :api-packages-panel-publish) publish-handler [:request :attrs]]
   [(registry :api-packages-panel-install) install-handler [:request :default :attrs]]
   [(registry :api-packages-panel-fork) fork-handler [:spec :request :default :attrs]]])


(defn- address
  [{:keys [fn-id scope-path target-path]}]
  [[fn-id scope-path] target-path])


(defn- retire
  "Only retire generated adapters, never a writer from the original history."
  [{:keys [histories root projected origins]} plan stamp rows]
  (let [tombstone (fn [row]
                    (let [id (:id row)
                          birth (revisions/single-root-event root (projected id))]
                      (prove! (and birth (not (get-in histories [:binding id])) (= id (origins (address row)))
                                   (neg? (compare (:created-at birth) (:created-at stamp)))))
                      (assoc (ordinary/projection-version stamp (dissoc row :author-id :author-label))
                             :deleted-at (:created-at stamp))))]
    (-> plan
        (update-in [:additions :input-binding-version] into (map tombstone rows))
        (update-in [:mapping :binding-origins] #(reduce dissoc % (map address rows))))))


(defn- placeholders
  [target]
  (let [owners (map registry [:_pkg-panel-table :_pkg-avail-table :_pkg-avail-details :_pkg-publish-details])
        rows (filterv #(and (= [attrs] (:target-path %)) (= 2 (count (:scope-path %)))
                            (= ["value" true nil] (mapv % [:expression-kind :value-present :value])))
                      (mapcat (:bindings target) owners))]
    (prove! (= (zipmap owners [2 1 1 1]) (frequencies (map :fn-id rows))))
    rows))


(defn- panel-body
  [{:keys [target stock member-events]} handler input]
  (if (#{update-handler install-handler} handler)
    (let [member (one (remove #(member-events (:id %)) (get-in stock [:members input])))
          rows (filterv #(and (:projection-path %)
                              (#{"panel-body" "outcome"} (get-in target [:fields (one (:projection-path %)) :name])))
                        (get-in stock [:bindings handler]))]
      (prove! (and (= "panel-body" (get-in target [:fields (:slot-id member) :name]))
                   (= [2 6] (sort (map (comp count :scope-path) rows)))))
      {:owner handler :input input :members [member] :routes rows})
    {:owner handler :input input :members [] :routes []}))


(defn- supplied-attributes
  [graph handler uses]
  (let [marker {:class "panel"}
        trace (routes/forwarding-origin-index graph handler {:attrs marker})]
    (prove! (:complete? trace))
    (into #{} (keep (fn [{:keys [reader origin]}]
                      (when (and (= attrs (:slot-id reader)) (= :supplied (:kind origin))
                                 (= marker (:value origin)))
                        (paths/terminal {} uses handler reader))))
          (:reads trace))))


(defn- owned-reader
  [target via slot]
  (let [step (get-in target [:by-id (nth via (- (count via) 3))])
        helper (:ref-fn-id step)
        reader (one (filter #(and (= [slot] (:target-path %)) (= (vec (take-last 2 via)) (:scope-path %)))
                            (get-in target [:bindings helper])))]
    (prove! (and (= owned helper) (= [slot] (:projection-path reader)) (= [] (:projection-scope-path reader))))
    (vec (drop-last 2 via))))


(defn- handler-frame
  [{:keys [target graph list-paths] :as ctx} {:keys [analyze add-frame]} before stamp handler names]
  (let [input (get-in target [:fns handler :input-type-fn-id])
        base (panel-body ctx handler input)
        analysis (analyze (add-frame target base) handler)
        entries (surface/public-free-entries handler graph)
        fields (for [[path route] (get-in analysis [:public-input :routes])
                     :when (and (= :input-field (:kind route)) (= 1 (count (second (:address route)))))]
                 [(peek path) (:address route)])
        slots (into {} (map (fn [{:keys [ext-name slot-id captured?]}]
                              [ext-name (if (or captured? (= install-handler handler))
                                          slot-id
                                          (one (set (for [[k [_ [id]]] fields
                                                          :when (and (= k ext-name)
                                                                     (or (not= handler publish-handler) (= id slot-id)))]
                                                      id))))]) entries))
        sites (supplied-attributes graph handler @list-paths)
        fallbacks (when (= handler fork-handler)
                    (into #{} (comp (map (partial paths/terminal {} @list-paths handler))
                                    (filter #(get-in analysis [:scopes (second (first %))])))
                          (routes/captured-readers graph handler :default)))
        start (+ (count (:members base)) (inc (reduce max -1 (map :position (get-in target [:members input])))))
        members (mapv (fn [k n] (let [slot (slots k)] {:fn-id input :slot-id slot :id (ids/fn-slot-id input slot) :position n}))
                      names (iterate inc start))
        readers (concat fields (map #(vector :attrs %) sites) (map #(vector :default %) fallbacks))
        rows (into (:routes base)
                   (map (fn [[k [[_ via] path]]]
                          (paths/project handler (slots k)
                                         [(if (and (= handler fork-handler) (= :default k))
                                            (owned-reader target via (slots k)) via) path])))
                   (sort readers))]
    (prove! (and (= :checked (:status analysis)) (= names (mapv :ext-name entries))
                 (= entries (surface/public-free-entries handler before))
                 (= attrs (:attrs slots)) (= sites (supplied-attributes before handler @list-paths))
                 (= (if (#{update-handler display} handler) 16 17) (count sites))
                 (every? #(get-in analysis [:scopes (second (first %))]) sites)
                 (= (count rows) (count (set (map :id rows))))
                 (= (condp = handler
                      display {} publish-handler {:request 45} update-handler {:spec 1 :request 1}
                      install-handler {:request 11 :default 1} fork-handler {:spec 4 :request 4})
                    (frequencies (map first fields)))
                 (or (not= fork-handler handler) (= 8 (count fallbacks)))))
    (assoc base :members (into (:members base) members) :routes rows :events [stamp]
           :adapter-stamps (zipmap (map :id rows) (repeat stamp)) :ports slots)))


(defn- route-frame
  [{:keys [target root graph stock list-paths projected member-events]} before stamp route handler ports]
  (let [input (get-in target [:fns route :input-type-fn-id])
        rows (get-in target [:bindings route])
        writer (one (filter #(= handler (:ref-fn-id %)) rows))
        id (:id writer)
        site #(methods/method-scope % @list-paths route id handler)
        scope (site graph)
        field (one (:target-path writer))
        lexical? (not= field method/method-port)
        link (when lexical? (one (filter :projection-path rows)))
        member (when lexical? (one (filter #(= field (:slot-id %)) (get-in target [:members input]))))
        edit {:scope-path scope :target-path [method/method-port]}
        via (conj scope id)
        args (surface/public-free-entries route graph)
        labels (mapv (fn [{:keys [ext-name slot-id]}]
                       (prove! (= slot-id (ports ext-name)))
                       {:id (migration/derived-id :public-root route via [slot-id])
                        :fn-id route :scope-path via :target-path [slot-id]
                        :public-root true :public-name (name ext-name) :value-present false}) args)
        spec (:spec ports)
        omitted (when spec [{:id (migration/derived-id :omitted-callback-input route id spec)
                             :fn-id route :scope-path via :target-path [spec]
                             :required false :terminal true :value-present false}])]
    (prove! (and (seq scope) (= scope (site before)) (= [] (:scope-path writer))
                 (revisions/single-root-event root (projected id))
                 (= args (surface/public-free-entries route before))
                 (= (if (:default ports) [:default :attrs] [:attrs]) (mapv :ext-name args))
                 (every? #(and (:captured? %) (:optional? %)) args)
                 (= (if (= handler display) [] ["request"]) (get-in stock [:fns handler :lambda-params]))
                 (or (not lexical?)
                     (and (= (migration/derived-id :lexical-field id) field)
                          (revisions/single-root-event root (member-events (:id member)))
                          (= [scope [method/method-port] [] [field]]
                             (mapv link [:scope-path :target-path :projection-scope-path :projection-path]))))))
    (cond-> {:owner route :input input :edits {id edit} :events [stamp]
             :transition (ordinary/projection-version stamp (merge (dissoc writer :author-id :author-label) edit))
             :routes omitted :labels labels :adapter-stamps (zipmap (map :id (concat omitted labels)) (repeat stamp))}
      lexical? (assoc :retirement {:member member :stamp stamp} :retired link))))


(defn- panel-plan
  [{:keys [target timeline root projected origins member-events] :as ctx} plan
   {:keys [closure resolve-plan install analyze] :as ops} issues]
  (let [families (mapv (comp closure first) panels)
        nodes (into #{} cat families)
        stamp (last (sort-by (juxt :created-at :id) (revisions/closure-events ctx nodes)))
        _ (prove! (and (every? seq families) (revisions/single-root-event root [stamp])))
        before ((:graph @timeline) (:created-at stamp))
        prepared (revisions/activate-function plan stamp display :lambda-params [])
        _ (prove! prepared)
        reduced-plan (retire ctx prepared stamp (placeholders target))
        indexed (resolve-plan reduced-plan)
        frames (mapv (fn [[route handler names]]
                       (let [callback (handler-frame indexed ops before stamp handler names)]
                         [callback (route-frame indexed before stamp route handler (:ports callback))]))
                     panels)
        all (into [] cat frames)
        removed (keep :retired all)
        rows (mapcat #(concat (:routes %) (:labels %)) all)]
    (prove! (and (not-any? #(member-events (:id %)) (mapcat :members all))
                 (not-any? #(or (projected (:id %)) (origins (address %))) rows)))
    (let [candidate (install target (retire ctx reduced-plan stamp removed) all issues)
          after (:target (resolve-plan candidate))]
      (doseq [[route _ names] panels]
        (let [a (analyze after route)]
          (prove! (and (= :checked (:status a))
                       (= (filterv #{:attrs :default} names)
                          (mapv :name (get-in a [:public-input :root :fields])))))))
      candidate)))


(defn installed
  [{:keys [target] :as ctx} plan ops]
  (let [owners (set (concat (map first panels) [install-handler update-handler]))
        issues (filterv #(and (= :cross-reference-input (:code %))
                              (owners (get-in target [:by-id (:id %) :fn-id]))) (:exceptions plan))]
    (or (when (and (= 5 (count issues))
                   (= (conj (set (map first (take 3 panels))) install-handler update-handler)
                      (set (map #(get-in target [:by-id (:id %) :fn-id]) issues))))
          (try
            (panel-plan ctx plan ops issues)
            (catch clojure.lang.ExceptionInfo error
              (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
                (throw error)))))
        plan)))
