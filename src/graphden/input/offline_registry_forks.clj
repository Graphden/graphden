(ns graphden.input.offline-registry-forks
  "Keep the version specified by the caller distinct from the version read from the request."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.offline-method-readers :as methods]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-inputs :as public]
    [graphden.input.offline-query :as query]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private registry (partial ids/fn-id "app.registry"))
(def fork (registry :fork-package))
(def ^:private panel (registry :_pkg-fork-result))
(def ^:private json (registry :_fork-result))
(def ^:private market (partial ids/fn-id "app.marketplace"))


(defn- active-edge
  [{:keys [root projected target]} id]
  (let [row (get-in target [:by-id id])
        events (sort-by :created-at (projected id))
        edge (juxt :fn-id :scope-path :target-path :expression-kind :ref-fn-id)]
    (prove! (and (= "ref" (:expression-kind row)) (uuid? (:ref-fn-id row))
                 (every? #(revisions/single-root-event root [%]) events)
                 (= (count events) (count (set (map :created-at events))))))
    (or (last (take-while #(= (edge row) (edge %)) (reverse events))) (prove! false))))


(defn- destination
  [{:keys [target member-events root]} owner field]
  (let [members (for [id (cons owner (get-in target [:fns owner :parent-ids]))
                      m (get-in target [:members (get-in target [:fns id :input-type-fn-id])])
                      :when (= field (:slot-id m))]
                  m)
        events (mapv #(revisions/single-root-event root (member-events (:id %))) members)]
    (prove! (and (seq events) (every? some? events)
                 (apply = (map (juxt :change-id :change-revision :created-at :author-id :author-label) events))))
    (first events)))


(defn- reader-event
  [ctx [via path]]
  (let [edges (mapv (partial active-edge ctx) via)
        member (destination ctx (:ref-fn-id (peek edges)) (one path))]
    (last (sort-by (juxt :created-at :id) (conj edges member)))))


(defn- ports
  [analysis]
  (into {} (for [[path {:keys [kind address]}] (get-in analysis [:public-input :routes])
                 :when (and (= :input-field kind) (= 1 (count (second address))))]
             [[(second (first address)) (second address)] (last path)])))


(defn- reader-paths
  "A list item reused for a different callee has no common historical path.
   Recover the current occurrence only after checking its constructor."
  [{:keys [graph list-paths target]} layout]
  (reduce
    (fn [paths [via _]]
      (reduce (fn [paths [binding item]]
                (if (or (paths item) (not (some #(= item (:id %)) (get-in graph [:items-by-binding binding]))))
                  paths
                  (let [row (get-in target [:by-id item])
                        source (one (filter #(= item (:id %)) (get-in graph [:items-by-binding binding])))]
                    (prove! (and (= (:ref-fn-id source) (:ref-fn-id row))
                                 (= (:fn-id row) (get-in target [:by-id binding :ref-fn-id]))))
                    (assoc paths item {:path [binding item]}))))
              paths (partition 2 1 via)))
    @list-paths (keys layout)))


(defn- check-parent!
  [{:keys [graph target] :as ctx} layout]
  (let [paths (reader-paths ctx layout)]
    (prove! (and (= [:pkg-name :pkg-version :spec] (:names (surface/surface-names fork graph)))
                 (= {:pkg-name 10 :pkg-version 8 :spec 7} (frequencies (vals layout)))
                 (every? (fn [[[via path] label]]
                           (and (seq via) (= (name label) (get-in target [:fields (one path) :name]))))
                         layout)))
    (doseq [k [:pkg-name :pkg-version :spec]]
      (let [expected (set (for [[address label] layout :when (= k label)] address))
            readers (:readers (routes/supplied-reader-ownership graph fork k))
            match (partial paths/reader-port paths layout k)]
        (prove! (= expected (set (map match readers))))))))


(defn- writers
  [{:keys [target origins root projected]} owner issues]
  (let [rows (get-in target [:bindings owner])
        keys* [:pkg-name :pkg-version]
        expected (zipmap keys* (cond (= panel owner) (map registry [:_pkg-fork-name :_pkg-fork-version])
                                     (= json owner) [(ids/fn-id "web.crud" :json-body-name) (registry :_body-version)]
                                     :else (map market [:_mka-name :_mka-version])))
        labels (into {} (for [{:keys [id target-path ref-fn-id]} rows
                              :let [slot (one target-path)
                                    k (keyword (get-in target [:fields slot :name]))]]
                          (do
                            (prove! (and (= id (origins [[owner []] target-path]))
                                         (uuid? ref-fn-id) (= ref-fn-id (expected k))
                                         (seq (projected id))
                                         (every? #(and (revisions/single-root-event root [%])
                                                       (= owner (:fn-id %)) (= target-path (:target-path %)))
                                                 (projected id))))
                            [k slot])))]
    (prove! (and (= [fork] (get-in target [:fns owner :parent-ids]))
                 (= 2 (count rows) (count issues))
                 (= (set (map :id rows)) (set (map :id issues)))
                 (= (set keys*) (set (keys labels)))))
    labels))


(defn- local-frame
  [{:keys [target projected member-events origins] :as ctx} owner names fields slots layout]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        existing (get-in target [:members input])
        dates (into {} (map (fn [address] [address (reader-event ctx address)])) (keys layout))
        rows (mapv (fn [[address k]] (paths/project owner (fields k) address)) (sort-by key layout))
        entries (mapv (fn [k pos]
                        (let [slot (fields k)]
                          (cond-> {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot :position pos}
                            (and (not= owner json) (= k :request)) (assoc :input-default {:value nil}))))
                      names (range 1 5))
        events (mapv #(first (sort-by :created-at (projected (:id %)))) (get-in target [:bindings owner]))
        births (into (into {} (map (juxt (comp first :target-path) identity)) events)
                     (for [k [:spec :request] :when (fields k)]
                       [(fields k) (first (sort-by (juxt :created-at :id)
                                                   (keep #(when (= k (layout %)) (dates %)) (keys layout))))]))
        stamps (into {} (for [{:keys [id scope-path target-path projection-path]} rows
                              :let [dependencies [(dates [scope-path target-path]) (births (one projection-path))]]]
                          [id (last (sort-by (juxt :created-at :id) dependencies))]))]
    (prove! (and (uuid? input) (= 1 (count existing)) (= (set names) (set (vals layout)))
                 (not-any? (comp (:fields target) :id) (vals slots))
                 (not-any? (comp member-events :id) entries)
                 (not-any? (set (vals fields)) (map :slot-id existing))
                 (every? (fn [{:keys [id scope-path target-path projection-path]}]
                           (and (not (pos? (compare (:created-at (births (one projection-path))) (:created-at (stamps id)))))
                                (not (or (projected id) (get-in target [:by-id id])
                                         (origins [[owner scope-path] target-path])))))
                         rows)))
    {:owner owner :input input :slots slots :members entries :routes rows
     :births births :adapter-stamps stamps :events events}))


(defn- child
  [{:keys [graph target input-events root] :as ctx} owner issues layout analyze add-frame]
  (let [fields (writers ctx owner issues)
        private (into {} (filter (comp fields val)) layout)
        trial (add-frame target (local-frame ctx owner [:pkg-name :pkg-version] fields {} private))
        public (ports (analyze trial owner))
        request (ids/slot-id owner :request)
        spec (ids/slot-id owner :spec)
        nullable (:type (query/request-port owner nil [] nil))
        type-id (if (= owner json) (ids/primitive-fn-id :any) (:id nullable))
        spec-types (set (for [[[_ [s]] k] public :when (= :spec k)] (get-in target [:fields s :type-fn-id])))
        slots {request {:id request :name "request" :required false :type-fn-id type-id}
               spec {:id spec :name "spec" :required false :type-fn-id (one spec-types)}}
        result (local-frame ctx owner [:pkg-name :pkg-version :spec :request]
                            (assoc fields :request request :spec spec) slots (merge private public))]
    (prove! (and (= [:spec :request] (:names (surface/surface-names owner graph)))
                 (= {:request 2 :spec 7} (frequencies (vals public)))
                 (= layout (merge private (into {} (filter (comp #{:spec} val)) public)))
                 (every? (fn [[[via path] label]]
                           (and (= (name label) (get-in target [:fields (one path) :name]))
                                (or (= label :spec) (some #{(first via)} (map :id issues)))))
                         public)))
    (when (not= owner json)
      (let [birth (revisions/single-root-event root (input-events type-id))]
        (prove! (and (= (:constraint nullable) (get-in target [:fns type-id :constraint]))
                     birth (not (pos? (compare (:created-at birth) (get-in result [:births request :created-at]))))))))
    result))


(defn installed
  "Bind version and name on the two Registry handlers and the Marketplace
   action. The parent must keep its own optional package name and version."
  [{:keys [target] :as ctx} groups analyze add-frame closure]
  (try
    (let [layout (ports (analyze target fork))]
      (prove! (and (= 3 (count groups)) (groups panel) (groups json)
                   (every? (comp seq closure) (keys groups))))
      (check-parent! ctx layout)
      (mapv #(child ctx % (groups %) layout analyze add-frame) (sort (keys groups))))
    (catch clojure.lang.ExceptionInfo error
      (when-not (= ::paths/unsupported (:type (ex-data error)))
        (throw error)))))


(def ^:private route (registry :api-packages-fork))
(def ^:private handler (registry :fork-package-handler))
(def ^:private owned (registry :_fork-owned-names))


(defn- callback-frame
  [target id fields stamp rows]
  (let [input (get-in target [:fns id :input-type-fn-id])
        start (inc (reduce max -1 (map :position (get-in target [:members input]))))]
    {:owner id :input input :events [stamp]
     :members (mapv (fn [slot pos] {:fn-id input :slot-id slot :id (ids/fn-slot-id input slot) :position pos})
                    fields (iterate inc start))
     :routes rows :adapter-stamps (zipmap (map :id rows) (repeat stamp))}))


(defn- default-link
  "Both checks for owned functions use the same fallback in the inner lookup."
  [target via suffix field]
  (let [prefix (vec (drop-last (count suffix) via))]
    (prove! (and (seq suffix) (seq prefix) (= via (into prefix suffix))
                 (= owned (get-in target [:by-id (peek prefix) :ref-fn-id]))))
    (paths/project handler field [prefix [field]])))


(defn- handler-plan
  [{:keys [target root projected origins graph list-paths timeline member-events histories] :as ctx}
   plan {:keys [analyze closure add-frame install resolve-plan]} writer issues]
  (let [nodes (closure owned)
        _ (prove! (seq nodes))
        stamp (last (sort-by (juxt :created-at :id) (revisions/closure-events ctx nodes)))
        before ((:graph @timeline) (:created-at stamp))
        entries (surface/public-free-entries handler graph)
        field (:slot-id (last entries))
        old (one (filter #(= [field] (:target-path %)) (get-in target [:bindings owned])))
        birth (revisions/single-root-event root (projected (:id old)))
        reads (fn [g]
                (set (map (partial paths/terminal {} @list-paths handler)
                          (routes/captured-readers g handler :default))))
        sites (reads graph)
        layout (ports (analyze target handler))
        port (fn [k]
               (one (for [[[via [id]] label] layout :when (= label k)]
                      (do (prove! (and (= 1 (count via)) (= json (get-in target [:by-id (first via) :ref-fn-id])))) id))))
        spec (port :spec)
        request (port :request)
        placement (methods/omit-argument ctx [before graph] writer spec stamp)]
    (prove! (and placement birth (revisions/single-root-event root [stamp])
                 (every? #(= [:default] (mapv :ext-name (surface/public-free-entries route %))) [before graph])
                 (neg? (compare (:created-at birth) (:created-at stamp)))
                 (= entries (surface/public-free-entries handler before))
                 (= [:spec :request :default] (mapv :ext-name entries))
                 (:captured? (last entries)) (:optional? (last entries))
                 (= 2 (count layout) (count sites)) (= sites (reads before))
                 (every? #(= [field] (second %)) sites)
                 (= ["value" true nil] (mapv old [:expression-kind :value-present :value]))
                 (not (get-in histories [:binding (:id old)]))))
    (let [change {:expression-kind "projection" :value-present false :projection-path [field] :projection-scope-path []}
          helper (assoc (callback-frame target owned [field] stamp [])
                        :edits {(:id old) change}
                        :transition (ordinary/projection-version stamp (merge (dissoc old :author-id :author-label) change)))
          extra (mapv (fn [[[_ via]]] (default-link target via (:scope-path old) field)) (sort sites))
          rows (into extra (map (fn [[address k]] (paths/project handler ({:spec spec :request request} k) address)))
                     (sort-by key layout))
          callback (callback-frame target handler [spec request field] stamp rows)
          proposal (reduce add-frame target [helper callback placement])
          label (one (public/labels route {field :default} (analyze proposal route)))
          mount (-> placement (assoc :labels [label]) (assoc-in [:adapter-stamps (:id label)] stamp))
          frames [helper callback mount]]
      (prove! (and (not-any? #(member-events (:id %)) (mapcat :members frames))
                   (not-any? #(or (projected (:id %)) (origins [[(:fn-id %) (:scope-path %)] (:target-path %)]))
                             (conj rows label))))
      (let [candidate (install target plan frames issues)
            after (:target (resolve-plan candidate))
            names (fn [id] (mapv :name (get-in (analyze after id) [:public-input :root :fields])))]
        (prove! (and (= [:spec :request :default] (names handler)) (= [:default] (names route))))
        candidate))))


(defn installed-handler
  "Retain the direct version selector while the route supplies only a request."
  [{:keys [target] :as ctx} plan ops]
  (let [writer (first (filter #(= handler (:ref-fn-id %)) (get-in target [:bindings route])))
        issues (filterv #(= [:cross-reference-input (:id writer)] ((juxt :code :id) %)) (:exceptions plan))]
    (or (when (and writer (= 1 (count issues)))
          (try
            (handler-plan ctx plan ops writer issues)
            (catch clojure.lang.ExceptionInfo error
              (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
                (throw error)))))
        plan)))
