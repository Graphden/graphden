(ns graphden.input.offline-registry-update-inputs
  "Route package updates through the original name and version arguments."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-action-frames :as actions]
    [graphden.input.offline-method-readers :as methods]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private registry (partial ids/fn-id "app.registry"))
(def ^:private rewrite (registry :_upd-rewrite))
(def ^:private success (registry :_upd-ok))
(def ^:private operation (registry :update-package-version))
(def ^:private requests (mapv registry [:_pkg-update-do :_update-result]))
(def ^:private arguments [:pkg-name :spec :pkg-version])


(defn activation
  "Find the installed closure cutoff and its original reader graph."
  [{:keys [installed original root timeline graph] :as ctx} closure owner]
  (let [nodes (closure owner)
        stamp (last (sort-by (juxt :created-at :id) (revisions/closure-events ctx nodes)))]
    (prove! (and (seq nodes) (revisions/single-root-event root [stamp])
                 (installed owner) (migration/same-edn? (installed owner) (original owner))))
    [stamp [graph ((:graph @timeline) (:created-at stamp))]]))


(defn checked-frame
  "Append only new field memberships and unused physical reader addresses."
  [{:keys [member-events projected origins]} target owner stamp fields rows]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        existing (get-in target [:members input])
        start (inc (reduce max -1 (map :position existing)))
        members (mapv (fn [id position]
                        {:id (ids/fn-slot-id input id) :fn-id input :slot-id id :position position})
                      fields (iterate inc start))]
    (prove! (and (seq existing) (= (count fields) (count (set fields))) (every? uuid? fields)
                 (not-any? (set (map :slot-id existing)) fields)
                 (not-any? (comp member-events :id) members)
                 (= (count rows) (count (set (map :id rows))))
                 (not-any? #(or (projected (:id %)) (origins [[owner (:scope-path %)] (:target-path %)])) rows)))
    {:owner owner :input input :events [stamp] :members members :routes rows
     :adapter-stamps (zipmap (map :id rows) (repeat stamp))}))


(defn- check-outputs!
  [target uses graphs rows]
  (prove! (= 3 (count rows)))
  (doseq [{:keys [projection-path scope-path target-path]} rows
          :let [writer (paths/local-row target success (one projection-path))]
          graph graphs]
    (let [reads (paths/original-reads graph writer)
          targets (map #(scoped/replay-address uses [(:uses %) [(:slot-id %)]]) reads)]
      (prove! (and (= 2 (count targets)) (= 1 (count (filter #{[scope-path target-path]} targets))))))))


(defn- check-layout!
  [graph owner uses layout]
  (prove! (= (set arguments) (:accepted (surface/surface-names owner graph)) (set (vals layout))))
  (doseq [k arguments]
    (let [sites (:readers (routes/supplied-reader-ownership graph owner k))
          expected (into #{} (keep (fn [[address label]] (when (= label k) address))) layout)]
      (prove! (= expected (set (map (partial paths/reader-port uses layout k) sites)))))))


(defn- update-frame
  [{:keys [list-paths] :as ctx} {:keys [analyze closure]} target ports id]
  (let [[stamp graphs] (activation ctx closure id)
        a (analyze target id)
        leaves (for [[p route] (get-in a [:public-input :routes]) :when (= :input-field (:kind route))]
                 (let [[[owner via] path] (:address route)]
                   (prove! (and (= id owner) (seq via) (:whole-bindable? route) (= 1 (count path))))
                   [[via path] (peek p)]))
        layout (into {} leaves)
        spec (ids/slot-id id :spec)
        version (get-in target [:fields (:pkg-version ports)])
        fields (assoc ports :spec spec)]
    (prove! (and (= :checked (:status a)) (= (count leaves) (count layout))
                 (not (get-in target [:fields spec])) (= "pkg-version" (:name version))
                 (false? (:required version)) (nil? (:org-id version))))
    (doseq [g graphs] (check-layout! g id @list-paths layout))
    (let [rows (mapv (fn [[at label]] (paths/project id (fields label) at)) (sort-by key layout))]
      (assoc (checked-frame ctx target id stamp (mapv fields arguments) rows)
             :slots {spec (assoc version :id spec :name "spec" :source-slot-id nil)}
             :expected [[:pkg-name true] [:spec false] [:pkg-version false]]))))


(defn- bindings
  [target id]
  (let [rows (get-in target [:bindings id])
        fields (into {} (map (fn [r] [(keyword (get-in target [:fields (one (:target-path r)) :name])) r])) rows)]
    (prove! (and (= [operation] (get-in target [:fns id :parent-ids]))
                 (= 2 (count rows)) (= #{:pkg-name :pkg-version} (set (keys fields)))
                 (every? #(and (= [] (:scope-path %)) (= "ref" (:expression-kind %))) rows)))
    fields))


(defn- supplied-site
  "The reference trace also records the exact list item that declared an alias."
  [graph {:keys [fn-id item-id item-owner item-position list-slot-id name] :as reader}]
  (if item-id
    (let [binding (get-in graph [:binding-by-fn-slot [item-owner list-slot-id] :id])
          item (get-in graph [:items-by-binding binding item-position])]
      (prove! (and (= fn-id item-owner) (uuid? binding) (= binding (:binding-id item))
                   (= item-id (:id item)) (= item-position (:position item))
                   (not (:literal item)) (not (:ref-fn-id item)) (= {:as name} (:value item))))
      (dissoc reader :item-id :item-owner :item-position :list-slot-id))
    reader))


(defn- request-frame
  [{:keys [list-paths] :as ctx} {:keys [closure add-frame analyze]} target ports id]
  (let [[stamp graphs] (activation ctx closure id)
        writers (bindings target id)
        fields (assoc ports :spec (paths/slot target operation "spec"))
        base (checked-frame ctx target id stamp (mapv fields arguments) [])
        a (analyze (add-frame target base) id)
        reads (fn [graph]
                (let [entries (surface/public-free-entries id graph)]
                  (prove! (= [:spec :request] (mapv :ext-name entries)))
                  (doseq [[k r] writers]
                    (let [sites (:readers (routes/supplied-reader-ownership graph operation k))]
                      (prove! (and (= [(ports k)] (:target-path r)) (seq sites)
                                   (= (frequencies sites)
                                      (frequencies (map (partial supplied-site graph) (paths/original-reads graph r))))))))
                  (actions/public-reads graph id a @list-paths {} (last entries))))
        [slot rows :as checked] (reads (first graphs))]
    (prove! (and (= :checked (:status a)) (= checked (reads (last graphs)))))
    (assoc (checked-frame ctx target id stamp (conj (mapv fields arguments) slot) rows)
           :expected [[:spec false] [:request false]])))


(defn- restore
  [{:keys [target list-paths] :as ctx} plan {:keys [candidate add-frame closure] :as ops} issues]
  (let [support (mapv candidate [rewrite success])
        _ (prove! (and (every? some? support)
                       (every? #(not-any? seq (map % [:edits :members :slots :defaults])) support)
                       (empty? (:routes (first support)))))
        _ (check-outputs! target @list-paths (second (activation ctx closure success)) (:routes (second support)))
        ports (update-vals (bindings target (first requests)) (comp one :target-path))
        initial (reduce add-frame target support)
        [current frames] (reduce (fn [[t frames] id]
                                   (let [frame (update-frame ctx ops t ports id)]
                                     [(add-frame t frame) (conj frames frame)]))
                                 [initial []] [rewrite success operation])
        all (into frames (map (partial request-frame ctx ops current ports)) requests)]
    (actions/checked-plan target plan (assoc ops :install (fn [t p fs lifted] ((:install ops) t p (into support fs) lifted)))
                          all issues)))


(defn replay
  [{:keys [target] :as ctx} plan ops]
  (let [issues (filterv #(and (= :cross-reference-input (:code %))
                              ((set requests) (get-in target [:by-id (:id %) :fn-id]))) (:exceptions plan))]
    (or (when (and (= 4 (count issues))
                   (= (set (map :id issues)) (into #{} (mapcat #(map :id (get-in target [:bindings %]))) requests)))
          (try
            (restore ctx plan ops issues)
            (catch clojure.lang.ExceptionInfo error
              (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
                (throw error)))))
        plan)))


(defn- handler-frame
  [{:keys [target] :as ctx} {:keys [closure]} handler request]
  (let [[stamp graphs] (activation ctx closure handler)
        call (one (filter #(= request (:ref-fn-id %)) (get-in target [:bindings handler])))
        keys* [:spec :request]
        fields (mapv #(paths/slot target request (name %)) keys*)
        rows (mapv #(paths/project handler % [[(:id call)] [%]]) fields)]
    (doseq [graph graphs
            k keys*]
      (let [readers (fn [id] (:readers (routes/supplied-reader-ownership graph id k)))
            sites (readers request)]
        (prove! (and (seq sites) (= keys* (:names (surface/surface-names handler graph)))
                     (= (frequencies (readers handler))
                        (frequencies (map #(update % :uses (partial into [(:id call)])) sites)))))))
    (assoc (checked-frame ctx target handler stamp fields rows) :expected [[:spec false] [:request false]])))


(defn replay-json-handler
  [{:keys [target] :as ctx} plan {:keys [closure] :as ops}]
  (let [owner (registry :api-packages-update)
        handler (registry :update-package-handler)
        issues (filterv #(and (= :cross-reference-input (:code %))
                              (= owner (get-in target [:by-id (:id %) :fn-id]))) (:exceptions plan))]
    (or (when (= 1 (count issues))
          (try
            (let [request (last requests)
                  row (get-in target [:by-id (:id (first issues))])
                  _ (prove! (= handler (:ref-fn-id row)))
                  frame (handler-frame ctx ops handler request)
                  [stamp graphs] (activation ctx closure owner)
                  mount (methods/omit-argument ctx graphs row (paths/slot target request "spec") stamp)]
              (when mount (actions/checked-plan target plan ops [frame mount] issues)))
            (catch clojure.lang.ExceptionInfo error
              (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
                (throw error)))))
        plan)))


(def ^:private expand (registry :_inst-expand-recurse))


(defn- worklist-ports
  [target a]
  (let [leaves (group-by :name (filter #(and (= :input-field (:kind %)) (seq (second (first (:address %)))))
                                       (vals (get-in a [:public-input :routes]))))]
    (prove! (= #{:input :default} (set (keys leaves))))
    (mapv (fn [k]
            (let [fields (map (comp one second :address) (leaves k))
                  definitions (map #(get-in target [:fields %]) fields)]
              (prove! (and (every? :whole-bindable? (leaves k))
                           (every? #(and (= (name k) (:name %)) (false? (:required %))) definitions)
                           (= 1 (count (set (map :type-fn-id definitions))))))
              (first (sort fields))))
          [:input :default])))


(defn- worklist-routes
  [uses owner a fields graph]
  (let [links (into {} (map (juxt :from :source)) (:projections a))
        names (if (= expand owner) [:self :input :default] [:input :default])]
    (prove! (= names (:names (surface/surface-names owner graph))))
    (vec (mapcat (fn [k field]
                   (let [sites (:readers (routes/supplied-reader-ownership graph owner k))
                         addresses (set (map (partial paths/terminal links uses owner) sites))]
                     (prove! (seq addresses))
                     (mapv (fn [[[_ via] path]] (paths/project owner field [via path])) (sort addresses))))
                 [:input :default] fields))))


(defn- worklist-frame
  [{:keys [list-paths] :as ctx} {:keys [analyze closure add-frame candidate]} target id]
  (let [[stamp graphs] (activation ctx closure id)
        support (candidate id)
        _ (prove! (and support (not-any? seq (map support [:members :slots :routes :defaults :request :retirement]))
                       (if (= expand id)
                         (let [row (paths/local-row target id (paths/slot target id "func"))]
                           (= {(:id row) {:expression-kind "projection" :projection-scope-path []
                                          :projection-path [(paths/slot target id "self")]}}
                              (:edits support)))
                         (and (:constraint support) (empty? (:edits support))))))
        base (add-frame target support)
        a (analyze base id)
        _ (prove! (= :checked (:status a)))
        fields (worklist-ports base a)
        ;; Multiple occurrences of :default may share a public name while
        ;; still having separate physical reads under the operation lookup.
        reads (partial worklist-routes @list-paths id a fields)
        rows (reads (first graphs))
        _ (prove! (= rows (reads (last graphs))))
        expected (into (if (= expand id) [[:self true]] []) [[:input false] [:default false]])
        frame (merge (select-keys support [:edits :constraint])
                     (checked-frame ctx base id stamp fields rows) {:expected expected})
        trial (add-frame target frame)
        checked (analyze trial id)
        links (into {} (map (juxt :from :source)) (:projections checked))]
    (prove! (= :checked (:status checked)))
    (doseq [graph graphs [k _] expected]
      (let [sites (:readers (routes/supplied-reader-ownership graph id k))]
        (prove! (= #{[[id []] [(paths/slot trial id (name k))]]}
                   (set (map (partial paths/terminal links @list-paths id) sites))))))
    frame))


(defn replay-expansion
  [{:keys [target] :as ctx} plan {:keys [add-frame] :as ops}]
  (let [issues (filterv #(and (= :rename-projection-required (:code %)) (= expand (:id %))) (:exceptions plan))]
    (or (when (= 1 (count issues))
          (try
            (let [owners [(registry :_inst-visiting?) (registry :_inst-visited-marked) expand]
                  [_ frames] (reduce (fn [[t fs] id]
                                       (let [frame (worklist-frame ctx ops t id)]
                                         [(add-frame t frame) (conj fs frame)]))
                                     [target []] owners)]
              (actions/checked-plan target plan ops frames issues))
            (catch clojure.lang.ExceptionInfo error
              (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
                (throw error)))))
        plan)))
