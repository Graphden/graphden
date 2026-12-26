(ns graphden.input.offline-inspector-actions
  "Restore captured and public inputs of the inspector's lint and test views."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-public-aliases :as aliases]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private editor (partial ids/fn-id "app.editor"))
(def ^:private parent (editor :_insp-lint-opt))
(def ^:private field (ids/slot-id (editor :_lint-suppression-keys) :suppressed))
(def ^:private producers (into #{} (map editor) [:_plint-suppressed :_plint-supp-appended :_plint-supp-removed]))
(def ^:private request (migration/derived-id :query-request-field (ids/fn-id "app.lookups" :fn-id-param)))


(defn- suppression-route
  "Stop at the inner reader's exposed port when it already owns the
   projection into the suppression-key builder."
  [target uses owner {:keys [name slot-id callbacks item-id] :as site}]
  (let [[via path] (scoped/replay-address uses [(:uses site) [slot-id]])]
    (prove! (and (= :suppressed name) (empty? callbacks) (nil? item-id) (seq via)))
    (if (= field slot-id)
      (let [cuts (for [n (range 1 (count via))
                       :let [callee (get-in target [:by-id (nth via (dec n)) :ref-fn-id])]
                       row (get-in target [:bindings callee])
                       :when (and (= "projection" (:expression-kind row)) (= [] (:projection-scope-path row))
                                  (= path (:target-path row) (:projection-path row))
                                  (= (subvec via n) (:scope-path row)))]
                   (subvec via 0 n))]
        (paths/project owner field [(one cuts) path]))
      (do
        (prove! (= "suppressed" (get-in target [:fields slot-id :name])))
        (paths/project owner field [via path])))))


(defn- suppression-frame
  [{:keys [histories root target origins projected list-paths]} graph id]
  (let [owner (get-in target [:by-id id :fn-id])
        input (get-in target [:fns owner :input-type-fn-id])
        source (revisions/single-root-event root (get-in histories [:binding id]))
        birth (revisions/single-root-event root (projected id))
        writer (get-in graph [:binding-by-fn-slot [owner field]])
        trace (routes/reference-reader-index graph owner writer {})
        [origin sites] (one (:readers-by-origin trace))]
    (prove! (and source birth (= [parent] (get-in graph [:fn-map owner :parent-ids]))
                 (= id (ids/binding-id owner field) (:id writer) (:binding-id origin) (origins [[owner []] [field]]))
                 (producers (:ref-fn-id writer)) (= (:ref-fn-id writer) (:ref-fn-id source))
                 (migration/same-edn? (migration/path-binding {} source true) birth)
                 (:complete? trace) (= 4 (count sites))
                 (= #{0 1 2} (set (map :position (get-in target [:members input]))))))
    {:owner owner :input input :births {field birth}
     :members [{:id (ids/fn-slot-id input field) :fn-id input :slot-id field :position 3}]
     :routes (mapv (partial suppression-route target @list-paths owner) (sort-by :uses sites))}))


(defn- public-reads
  [graph owner analysis uses request-port {:keys [captured? ext-name slot-id]}]
  (let [sites (if captured?
                (routes/captured-readers graph owner ext-name)
                (:readers (routes/supplied-reader-ownership graph owner ext-name)))
        links (into {} (map (juxt :from :source)) (:projections analysis))
        terminals (set (map (partial aliases/terminal links uses owner) sites))
        routes (filter #(and (= :input-field (:kind %)) (= ext-name (:name %)))
                       (vals (get-in analysis [:public-input :routes])))
        port (if (= :request ext-name) request-port slot-id)]
    (prove! (and (seq terminals) (= (count routes) (count terminals)) (every? :whole-bindable? routes)
                 (= terminals (set (map :address routes)))))
    [port (mapv (fn [[[_ via] path]] (paths/project owner port [via path])) (sort terminals))]))


(def ^:private test-api (partial ids/fn-id "app.test-api"))
(def ^:private status-join (test-api :_tests-status-apply))
(def ^:private status-request (ids/slot-id (test-api :_tests-status-facts) :request))


(defn- status-frame
  [{:keys [histories root target origins projected list-paths]} graph id]
  (let [{owner :fn-id [port] :target-path} (get-in target [:by-id id])
        input (get-in target [:fns owner :input-type-fn-id])
        join? (= status-join owner)
        position (if join? 2 3)
        source (revisions/single-root-event root (get-in histories [:binding id]))
        birth (revisions/single-root-event root (projected id))
        writer (get-in graph [:binding-by-fn-slot [owner port]])
        trace (routes/reference-reader-index graph owner writer {})
        [origin sites] (one (:readers-by-origin trace))
        func (ids/slot-id (ids/fn-id "core.hof" :map) :func)
        callback [owner func (test-api :_tests-status-row) (ids/binding-id owner func)]
        label (if join? :statuses :row)]
    (prove! (and source birth (= id (ids/binding-id owner port) (:id writer) (:binding-id origin) (origins [[owner []] [port]]))
                 (= (:ref-fn-id source) (:ref-fn-id writer) (if join? (test-api :_tests-status-index) (editor :_insp-test-row)))
                 (migration/same-edn? (migration/path-binding {} source true) birth)
                 (= (name label) (get-in target [:fields port :name]))
                 (= (range position) (sort (map :position (get-in target [:members input]))))
                 (:complete? trace)
                 (= (if join? {port 1} {port 1 (ids/slot-id (editor :_insp-test-row-map) :row) 8})
                    (frequencies (map :slot-id sites)))))
    {:owner owner :input input :births {port birth}
     :members [{:id (ids/fn-slot-id input port) :fn-id input :slot-id port :position position}]
     :routes (mapv (fn [{:keys [slot-id callbacks item-id uses name]}]
                     (prove! (and (= label name) (nil? item-id)
                                  (if join? (= [callback] callbacks) (empty? callbacks))))
                     (paths/project owner port (scoped/replay-address @list-paths [uses [slot-id]])))
                   (sort-by :uses sites))}))


(defn- frame
  [{:keys [timeline installed original graph target root member-events projected origins list-paths] :as ctx}
   {:keys [closure analyze add-frame]} id capture request-port expected]
  (let [owner (get-in target [:by-id id :fn-id])
        nodes (closure owner)
        stamp (last (sort-by (juxt :created-at :id) (revisions/closure-events ctx nodes)))]
    (prove! (and (installed owner) (migration/same-edn? (installed owner) (original owner))
                 (seq nodes) (uuid? (:change-id stamp)) (revisions/single-root-event root [stamp])))
    (let [before ((:graph @timeline) (:created-at stamp))
          {:keys [input] :as base} (capture ctx before id)
          a (analyze (add-frame target base) owner)
          entries (surface/public-free-entries owner before)
          reads (mapv (partial public-reads before owner a @list-paths request-port) entries)
          members (into (:members base)
                        (map-indexed (fn [n [port]]
                                       {:id (ids/fn-slot-id input port) :fn-id input :slot-id port :position (+ 1 (:position (first (:members base))) n)}) reads))
          rows (into (:routes base) (mapcat second) reads)
          names (mapv (juxt :ext-name (comp not :optional?)) entries)]
      (prove! (and (= :checked (:status a)) (= entries (surface/public-free-entries owner graph))
                   (= (set (map first names)) expected)
                   (= (count members) (count (set (map :id members))))
                   (= (count rows) (count (set (map :id rows))))
                   (not-any? (comp member-events :id) members)
                   (not-any? #(or (projected (:id %)) (origins [[owner (:scope-path %)] (:target-path %)])) rows)))
      (assoc base :members members :routes rows :events [stamp] :expected names
             :adapter-stamps (zipmap (map :id rows) (repeat stamp))))))


(defn- checked-plan
  [target plan {:keys [install analyze resolve-plan]} frames issues]
  (let [result (install target plan frames issues)
        after (:target (resolve-plan result))]
    (when (and after (every? (fn [{:keys [owner expected]}]
                               (let [a (analyze after owner)]
                                 (and (= :checked (:status a))
                                      (= expected (mapv (juxt :name :required-now?) (get-in a [:public-input :root :fields]))))))
                             frames))
      result)))


(defn replay
  [{:keys [target] :as ctx} plan ops]
  (let [issues (filterv (fn [{:keys [code id]}]
                          (when (= :cross-reference-input code)
                            (let [{:keys [fn-id target-path]} (get-in target [:by-id id])]
                              (and (= [field] target-path) (= [parent] (get-in target [:fns fn-id :parent-ids]))))))
                        (:exceptions plan))]
    (or
      (when (and (= 3 (count issues)) (= producers (set (map #(get-in target [:by-id (:id %) :ref-fn-id]) issues))))
        (try
          (let [frames (mapv #(frame ctx ops (:id %) suppression-frame request
                                     (if (= (editor :_plint-suppressed) (get-in target [:by-id (:id %) :ref-fn-id]))
                                       #{:request :trigger} #{:request :trigger :limit})) issues)]
            (checked-plan target plan ops frames issues))
          (catch clojure.lang.ExceptionInfo error
            (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
              (throw error)))))
      plan)))


(defn replay-status
  "Restore the status join before following the inspector's request through it."
  [{:keys [target] :as ctx} plan ops]
  (let [issues (filterv (fn [{:keys [code id]}]
                          (when (= :cross-reference-input code)
                            (let [{:keys [fn-id ref-fn-id]} (get-in target [:by-id id])]
                              (or (and (= fn-id status-join) (= ref-fn-id (test-api :_tests-status-index)))
                                  (and (= [(editor :_insp-test-opt)] (get-in target [:fns fn-id :parent-ids]))
                                       (= ref-fn-id (editor :_insp-test-row)))))))
                        (:exceptions plan))]
    (or
      (when (= 2 (count issues))
        (try
          (let [join? #(= status-join (get-in target [:by-id (:id %) :fn-id]))
                join (frame ctx ops (:id (one (filter join? issues))) status-frame status-request #{:request})
                next-target ((:add-frame ops) target join)
                view (frame (assoc ctx :target next-target) ops (:id (one (remove join? issues)))
                            status-frame status-request #{:request :trigger})]
            (checked-plan target plan ops [join view] issues))
          (catch clojure.lang.ExceptionInfo error
            (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
              (throw error)))))
      plan)))
