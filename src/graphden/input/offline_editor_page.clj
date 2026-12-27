(ns graphden.input.offline-editor-page
  "Share the page's optional lookup fallback across rewritten asset lists."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-inputs :as public]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private page (ids/fn-id "app.editor" :page))
(def ^:private fallback (ids/slot-id (ids/fn-id "core.collections" :get) :default))


(defn- asset-site
  "CSS list expansion coalesces two aliases. HTMX now routes through
   the tag and attribute references before reaching the same URL."
  [sites [via target :as address]]
  (if (sites address)
    address
    (one (for [[path slot :as site] sites
               :when (and (= target slot) (= (take 2 via) (take 2 path))
                          (or (and (= (count path) (count via)) (= (drop 3 via) (drop 3 path)))
                              (and (= (count path) (+ 2 (count via))) (= (drop 2 via) (drop 4 path)))))]
           site))))


(defn- proposal
  [idx graph uses original trusted]
  (let [input (get-in idx [:fns page :input-type-fn-id])
        readers (original #(:readers (routes/supplied-reader-ownership graph page :default)))
        archived (set (map #(paths/alias-source idx (scoped/replay-address uses [(:uses %) [(:slot-id %)]])) readers))
        result (compile/compile-stored (view/collect-frozen page idx) page trusted)
        fields (filter #(= :input-field (:kind %)) (vals (get-in result [:analysis :public-input :routes])))
        sites (set (for [{[[id via] target] :address :as field} fields]
                     (do (prove! (= [page [fallback] :default :any false] [id target (:name field) (:type field) (:required field)]))
                         [via target])))]
    (prove! (and (= 14 (count archived)) (= 12 (count fields) (count sites))
                 (= 10 (count (filter sites archived)))
                 (= sites (set (map (partial asset-site sites) archived)))))
    [{:changes [{:member {:id (ids/fn-slot-id input fallback) :fn-id input :slot-id fallback
                          :position (inc (apply max (map :position (get-in idx [:members input]))))}
                 :rows (mapv #(paths/project page fallback %) (sort sites))}]}]))


(defn replay
  [source plan history original trusted]
  (mounted/replay source plan history original trusted
                  {:operations {page true} :observe-at proposal :labels [:default] :version-kind :editor-page}))


(def ^:private html (ids/fn-id "web.html" :html-page))
(def ^:private htmx (ids/fn-id "app.editor" :_head-htmx))
(def ^:private initial (ids/fn-id "app.editor" :head-elements-0))


(defn- head-paths
  "Follow the inherited CSS head projection to the writer on the HTMX tag."
  [{:keys [target list-paths]}]
  (let [head (one (filter #(= initial (:ref-fn-id %)) (get-in target [:bindings htmx])))
        parent (one (get-in target [:fns htmx :parent-ids]))
        link (one (filter #(= (:target-path head) (:projection-path %)) (get-in target [:bindings parent])))]
    (prove! (and (= [] (:scope-path head) (:scope-path link) (:projection-scope-path link))
                 (= "projection" (:expression-kind link)) (not (@list-paths (:id link)))))
    (assoc @list-paths (:id link) {:path [(:id head)]})))


(defn- previous-path
  "The version URL inserted a hash builder between the list operand
   and the frontend lookup. Preserve both older reads at their old scopes."
  [via edge prior]
  (let [index (.indexOf ^java.util.List via edge)]
    (when (<= 0 index)
      (let [prefix (subvec via 0 (inc index))]
        (some (fn [path]
                (let [suffix (subvec path (count prefix))]
                  (when (and (seq suffix) (= prefix (subvec path 0 (count prefix)))
                             (< (count path) (count via)) (= suffix (take-last (count suffix) via)))
                    path)))
              (filter #(> (count %) (count prefix)) prior))))))


(defn- historical-value
  "Before non-blank? acquired its implementation, all five asset lookups
   exposed the same required argument of not. Retire it with that writer."
  [{:keys [target root timeline projected origins]} uses before after changed]
  (let [field (ids/slot-id (ids/fn-id "core.logic" :not) :value)
        parent (ids/fn-id "core.strings" :non-blank?)
        writer (one (filter #(= [field] (:target-path %)) (get-in target [:bindings parent])))
        end (revisions/single-root-event root (projected (:id writer)))
        physical (update target :bindings #(update-vals % (fn [xs] (remove :public-root xs))))
        {:keys [graph cuts]} @timeline
        read-at (fn [cut]
                  (let [sites (:readers (routes/supplied-reader-ownership (graph cut) page :value))]
                    (set (for [site sites]
                           (let [address (scoped/replay-address uses [(:uses site) [(:slot-id site)]])
                                 [via path] (paths/alias-source physical address)]
                             (prove! (= [field] path))
                             via)))))
        prior (read-at (last (subseq cuts < (:created-at after))))
        active (read-at (:created-at after))
        [lead & others] (sort active)
        port [field]
        label {:id (migration/derived-id :public-root page lead port) :fn-id page :scope-path lead :target-path port
               :public-name "value" :public-root true :value-present false}
        rows (into [label] (for [via others]
                             (assoc (paths/project page field [via port])
                                    :id (migration/derived-id :public-reader page via port)
                                    :public-root true :projection-scope-path lead)))
        moved (one (remove #(prior (:scope-path %)) rows))
        old (one (remove active prior))
        version (fn [stamp row] (ordinary/projection-version stamp row))]
    (prove! (and end (= "ref" (:expression-kind writer)) (= [] (:scope-path writer))
                 (neg? (compare (:created-at after) (:created-at end)))
                 (= 5 (count active) (count prior)) (prior lead)
                 (= active (read-at (last (subseq cuts < (:created-at end)))))
                 (empty? (read-at (:created-at end)))
                 (= old (previous-path (:scope-path moved) changed [old]))
                 (not-any? #(or (projected (:id %)) (origins [[page (:scope-path %)] port])) rows)
                 (every? (fn [id] (some #(not (pos? (compare (:created-at %) (:created-at before)))) (projected id)))
                         (mapcat identity prior))))
    {:labels rows
     :adapter-stamps (assoc (zipmap (map :id rows) (repeat before)) (:id moved) after)
     :prior-readers (into [(version before (assoc moved :scope-path old))]
                          (map #(assoc (version end %) :deleted-at (:created-at end))) rows)}))


(defn- asset-history
  [{:keys [timeline projected root member-events target] :as ctx} uses rows]
  (let [steps (distinct (mapcat :scope-path rows))
        changed (one (filter #(next (projected %)) steps))
        [before after :as versions] (sort-by :created-at (projected changed))
        prior-cut (last (subseq (:cuts @timeline) < (:created-at after)))
        physical (update target :bindings #(update-vals % (fn [xs] (remove :public-root xs))))
        read-at (fn [cut]
                  (let [graph ((:graph @timeline) cut)
                        sites (:readers (routes/supplied-reader-ownership graph page :default))]
                    (set (for [site sites]
                           (let [address (scoped/replay-address uses [(:uses site) [(:slot-id site)]])
                                 [path field] (paths/alias-source physical address)]
                             (prove! (= [fallback] field))
                             path)))))
        prior (read-at prior-cut)
        current (set (map :scope-path rows))
        older (remove current prior)
        changed-rows (filter #(some #{changed} (:scope-path %)) rows)
        prior-rows (keep (fn [row]
                           (when-let [path (previous-path (:scope-path row) changed older)]
                             (assoc row :scope-path path))) changed-rows)
        stamp (fn [{:keys [scope-path]}]
                (let [receiver (get-in target [:by-id (peek scope-path) :ref-fn-id])
                      input (get-in target [:fns receiver :input-type-fn-id])
                      port (one (filter #(= fallback (:slot-id %)) (get-in target [:members input])))
                      birth (revisions/single-root-event root (member-events (:id port)))
                      steps (map #(if (= % changed) after (revisions/single-root-event root (projected %))) scope-path)]
                  (prove! (and birth (every? some? steps)))
                  (last (sort-by (juxt :created-at :id) (cons birth steps)))))]
    (prove! (and (= 2 (count versions) (count older) (count prior-rows))
                 (every? #(revisions/single-root-event root [%]) versions)
                 (= 7 (count prior)) (= 9 (count current)) (= 4 (count changed-rows))
                 (= current (read-at (:created-at after)))
                 (= (set older) (set (map :scope-path prior-rows)))
                 (every? #(= (:created-at after) (:created-at (stamp %))) changed-rows)
                 (every? #(every? (fn [id]
                                    (some (fn [e] (not (pos? (compare (:created-at e) (:created-at before)))))
                                          (projected id))) (:scope-path %)) prior-rows)))
    (-> (historical-value ctx uses before after changed)
        (update :adapter-stamps into (map (juxt :id stamp)) rows)
        (update :prior-readers into (map (partial ordinary/projection-version before)) prior-rows))))


(defn- installed-frame
  [{:keys [target stock graph root member-events origins projected] :as ctx} writer {:keys [analyze add-frame]}]
  (let [input (get-in target [:fns page :input-type-fn-id])
        missing (remove #(member-events (:id %)) (get-in stock [:members input]))
        body (one (remove #(= fallback (:slot-id %)) missing))
        default (one (filter #(= fallback (:slot-id %)) missing))
        parent (get-in target [:fns html :input-type-fn-id])
        inherited (one (filter #(= (:slot-id body) (:slot-id %)) (get-in target [:members parent])))
        birth (revisions/single-root-event root (member-events (:id inherited)))
        uses (head-paths ctx)
        base {:owner page :input input :members [body]}
        analysis (analyze (add-frame target base) page)
        {:keys [found visible]} (public/supplied-addresses page graph uses analysis :default)
        rows (mapv (fn [[[_ via] path]] (paths/project page fallback [via path])) (sort visible))]
    (prove! (and birth (= [html] (get-in target [:fns page :parent-ids]))
                 (= [(:slot-id body)] (get-in target [:by-id writer :target-path]))
                 (= {:value nil} (:input-default body) (:input-default inherited))
                 (= 3 (:position body) (:position inherited)) (= 4 (:position default))
                 (= :checked (:status analysis)) (= found visible) (= 9 (count rows))
                 (every? #(= [fallback] (:target-path %)) rows)
                 (not-any? #(or (projected (:id %)) (origins [[page (:scope-path %)] (:target-path %)])) rows)))
    (let [history (asset-history ctx uses rows)
          start (first (sort-by (juxt :created-at :id) (vals (:adapter-stamps history))))]
      (merge base history {:members [body default] :routes rows :events [birth start]
                           :births {(:slot-id body) birth fallback start}}))))


(defn installed
  [{declarations :installed :keys [target graph original] :as ctx} plan {:keys [install analyze resolve-plan closure] :as ops}]
  (let [writers (filter #(and (= :cross-reference-input (:code %))
                              (= page (get-in target [:by-id (:id %) :fn-id]))) (:exceptions plan))
        rename {:code :rename-projection-required :entity :fn :id page}]
    (or
      (when (and (= 1 (count writers)) (some #{rename} (:exceptions plan))
                 (every? #(and (declarations %) (migration/same-edn? (declarations %) (original %))) [html page htmx initial])
                 (closure page)
                 (= [[:default true]] (mapv (juxt :ext-name :optional?) (surface/public-free-entries page graph))))
        (try
          (let [frame (installed-frame ctx (:id (first writers)) ops)
                result (install target plan [frame] (conj writers rename))
                analysis (analyze (:target (resolve-plan result)) page)]
            (when (and (= :checked (:status analysis))
                       (= [[:default false]] (mapv (juxt :name :required-now?) (get-in analysis [:public-input :root :fields]))))
              result))
          (catch clojure.lang.ExceptionInfo error
            (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
              (throw error)))))
      plan)))
