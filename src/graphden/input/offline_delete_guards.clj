(ns graphden.input.offline-delete-guards
  "Keep the checked arguments of packaged delete and revive actions."
  (:require
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-action-frames :as actions]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private entity-type-source (ids/fn-id "web.crud" :_delete-apply-entity-type-str))
(def ^:private process-delete (ids/fn-id "web.crud" :process-delete-entity))
(def ^:private invalid-request (ids/fn-id "web.crud" :_delete-request-invalid?))
(def ^:private invalid-response (ids/fn-id "web.crud" :_delete-err-invalid-request))
(def ^:private text (ids/primitive-fn-id :text))


(def ^:private consumers
  (mapv (fn [[owner parent]]
          (let [owner (ids/fn-id "web.crud" owner)
                parent (ids/fn-id "web.crud" parent)
                port (ids/slot-id parent :entity-type)]
            [owner parent port entity-type-source text]))
        [[:_delete-apply-existing :get-entity]
         [:_delete-apply-do-delete :delete-entity]
         [:_delete-pkg-guard-reason :pkg-delete-guard-reason]]))


(defn- starts-with-validation?
  [history bindings stamps process success]
  (let [conditional (ids/fn-id "core.logic" :cond)
        port (ids/slot-id conditional :clauses)
        binding (get bindings (ids/binding-id process port))
        leading-items (fn [graph owner writer]
                        (when (= [conditional] (get-in graph [:fn-map owner :parent-ids]))
                          (mapv (juxt :position :ref-fn-id :value)
                                (cond->> (get-in graph [:items-by-binding (:id writer)]) (nil? success) (take 2)))))]
    (and (ordinary/archived-writer-stamp stamps binding)
         (revisions/same-readers? history process binding
                                  (cond-> [[0 invalid-request nil] [1 invalid-response nil]]
                                    success (into [[2 nil true] [3 success nil]]))
                                  leading-items))))


(defn- checked-references
  [source plan history process success references]
  (let [[branch & siblings] (:branch source)
        bindings (into {} (map (juxt :id identity)) (:binding source))
        functions (into {} (map (juxt :id identity)) (:fn source))
        stamps {:branch (:id branch)
                :writers (group-by :binding-id (:binding-version source))
                :functions (group-by :fn-id (:fn-version source))}
        target (into {} (map (juxt :id identity)) (get-in plan [:additions :input-binding]))
        versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
        stamp-cols [:branch-id :change-id :change-revision]
        shape [:fn-id :scope-path :target-path :expression-kind :ref-fn-id :type-override-fn-id :value-present]
        proved? (fn [[owner parent port producer]]
                  (let [id (ids/binding-id owner port)
                        binding (get bindings id)
                        stamp (ordinary/archived-writer-stamp stamps binding)
                        [version & later] (versions id)
                        expected [owner [] [port] "ref" producer nil false]]
                    (and stamp version (target id) (= [parent] (:parent-ids (functions owner)))
                         (= [owner port producer nil false]
                            ((juxt :fn-id :slot-id :ref-fn-id :type-override-fn-id :value-present) binding))
                         (empty? later) (nil? (:deleted-at version))
                         (= (mapv stamp stamp-cols) (mapv version stamp-cols))
                         (= expected (mapv (target id) shape) (mapv version shape)))))]
    (if (and branch (empty? siblings) (nil? (:base-branch-id branch)) (empty? (:branch-merge source))
             (every? proved? references) (starts-with-validation? history bindings stamps process success))
      (let [types (into {} (map (fn [[owner _ port _ type]] [(ids/binding-id owner port) type])) references)
            annotate (fn [id-key rows]
                       (mapv #(if-let [t (types (id-key %))] (assoc % :type-override-fn-id t) %) rows))]
        (-> plan
            (update-in [:additions :input-binding] (partial annotate :id))
            (update-in [:additions :input-binding-version] (partial annotate :input-binding-id))))
      plan)))


(defn replay
  "Add text assertions to the original three reference uses and their migrated versions."
  [source plan history]
  (checked-references source plan history process-delete nil consumers))


(def ^:private revive (ids/fn-id "web.crud" :_revive-apply))
(def ^:private result (ids/fn-id "web.crud" :_revive-apply-result))
(def ^:private revived (ids/slot-id (ids/fn-id "web.crud" :_revive-nothing?) :revived))
(def ^:private status (ids/slot-id (ids/fn-id "core.system" :_ring-response--w-status) :status))
(def ^:private http-status (ids/fn-id "core.refinements" :http-status))


(defn- revive-references
  [source plan history]
  (let [storage (ids/fn-id "web.crud" :revive-entity)
        action (ids/fn-id "web.crud" :html-action-response)]
    (checked-references source plan history (ids/fn-id "web.crud" :process-revive-entity) revive
                        [[result storage (ids/slot-id storage :entity-type) entity-type-source text]
                         [action (ids/fn-id "core.system" :ring-response) status
                          (ids/fn-id "web.crud" :_action-status) http-status]])))


(defn- verified-revive?
  [base claims trusted target]
  (try
    (let [handler (ids/fn-id "web.crud" :revive-entity-handler)]
      (and (ordinary/verifies-inherited-values? base claims trusted target)
           (= :checked (get-in (compile/compile-stored (view/collect-frozen handler target) handler trusted)
                               [:analysis :status]))))
    (catch clojure.lang.ExceptionInfo error
      (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
        (throw error))
      false)))


(defn replay-revive
  "Keep the revive result local to the validated branch. Check the original
   response status domain when the action reads an integer from its result."
  [source plan {:keys [graph latest] :as history} original trusted]
  (let [id (ids/binding-id revive revived)
        writer (when graph (get-in (graph latest) [:binding-by-fn-slot [revive revived]]))]
    (if (and (= [id result] ((juxt :id :ref-fn-id) writer))
             (some #(and (= id (:id %)) (= :cross-reference-input (:code %))) (:exceptions plan))
             (= http-status (get-in (graph latest) [:slot-map status :type-fn-id])))
      (let [candidate (revive-references source plan history)]
        (or (when-not (identical? candidate plan)
              (let [base (ordinary/index-target source candidate)
                    rows (filterv #(= id (:id %)) (:binding source))
                    claims (original #(ordinary/inherited-value-claims source base history rows))]
                (ordinary/install-group source candidate claims (partial verified-revive? base claims trusted))))
            plan))
      plan)))


(def ^:private apply-delete (ids/fn-id "web.crud" :_delete-apply))
(def ^:private existing (ids/fn-id "web.crud" :_delete-apply-existing))
(def ^:private parsed (ids/slot-id apply-delete :parsed))


(defn- validated?
  [graph]
  (let [parent (ids/fn-id "core.logic" :cond)
        clauses (ids/slot-id parent :clauses)
        writer (get-in graph [:binding-by-fn-slot [process-delete clauses]])]
    (and (= [parent] (get-in graph [:fn-map process-delete :parent-ids]))
         (= [[0 invalid-request nil] [1 invalid-response nil]]
            (mapv (juxt :position :ref-fn-id :value) (take 2 (get-in graph [:items-by-binding (:id writer)])))))))


(defn- unchanged
  [{:keys [histories root target origins projected]} graph owner port producer]
  (let [id (ids/binding-id owner port)
        source (revisions/single-root-event root (get-in histories [:binding id]))
        birth (revisions/single-root-event root (projected id))
        writer (get-in graph [:binding-by-fn-slot [owner port]])
        row (get-in target [:by-id id])]
    (prove! (and source birth (= id (:id writer) (origins [[owner []] [port]]))
                 (= [owner [] [port] "ref" producer nil false]
                    ((juxt :fn-id :scope-path :target-path :expression-kind :ref-fn-id :type-override-fn-id :value-present) row))
                 (= producer (:ref-fn-id writer) (:ref-fn-id source))
                 (nil? (:type-override-fn-id source))
                 (migration/same-edn? (migration/path-binding {} source true) birth)))
    birth))


(defn- existing-frame
  [{:keys [target list-paths] :as ctx} graph id]
  (let [owner apply-delete
        [port] (:target-path (get-in target [:by-id id]))
        input (get-in target [:fns owner :input-type-fn-id])
        birth (unchanged ctx graph owner port existing)
        site (one (paths/original-reads graph (get-in target [:by-id id])))]
    (prove! (and (= [(ids/fn-id "core.logic" :if)] (get-in graph [:fn-map owner :parent-ids]))
                 (= "existing" (get-in target [:fields port :name]))
                 (= :existing (:name site)) (empty? (:callbacks site)) (nil? (:item-id site))
                 (= [0 1 2] (sort (map :position (get-in target [:members input]))))))
    {:owner owner :input input :births {port birth}
     :members [{:id (ids/fn-slot-id input port) :fn-id input :slot-id port :position 3}]
     :routes [(paths/project owner port (scoped/replay-address @list-paths [(:uses site) [(:slot-id site)]]))]}))


(defn- restore-delete
  [{:keys [graph target timeline] :as ctx} plan {:keys [add-frame closure] :as ops} issue]
  (prove! (and ((:reader-isolated? @timeline) process-delete) (validated? graph)))
  (let [annotations (mapv (fn [[owner parent port producer type]]
                            (prove! (and (seq (closure owner)) (= [parent] (get-in graph [:fn-map owner :parent-ids]))))
                            (unchanged ctx graph owner port producer)
                            {:owner owner :input (get-in target [:fns owner :input-type-fn-id])
                             :edits {(ids/binding-id owner port) {:type-override-fn-id type}}}) consumers)
        updated (reduce add-frame target annotations)
        frame (actions/frame (assoc ctx :target updated) ops (:id issue) existing-frame {:parsed parsed} #{:parsed})]
    (prove! (nil? (get-in target [:fields parsed])))
    (actions/checked-plan target plan ops [(assoc frame :slots {parsed {:id parsed :name "parsed" :required true :type-fn-id (ids/primitive-fn-id :any)}}
                                                  :edits (into {} (mapcat :edits) annotations))] [issue])))


(defn installed
  [{:keys [target] :as ctx} plan ops]
  (or (when-let [issue (some (fn [{:keys [code id] :as issue}]
                               (let [row (get-in target [:by-id id])]
                                 (when (and (= :cross-reference-input code)
                                            (= apply-delete (:fn-id row)) (= existing (:ref-fn-id row))) issue)))
                             (:exceptions plan))]
        (try
          (restore-delete ctx plan ops issue)
          (catch clojure.lang.ExceptionInfo error
            (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
              (throw error)))))
      plan))
