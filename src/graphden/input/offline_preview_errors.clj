(ns graphden.input.offline-preview-errors
  "Restore the inherited error fields and the inputs used to compute their messages."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-action-frames :as actions]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private editor (partial ids/fn-id "app.editor"))
(def ^:private outcome (editor :_pv-outcome))


(def ^:private parameters
  {(editor :_pv-failed-rej) [:request]
   (editor :_pv-validation-rej) [:storage-query :request]})


(defn- row-return
  [{:keys [target graph stock installed original histories projected root]} plan]
  (let [parent (ids/fn-id "app.execution" :_execute-fn-row)
        field (ids/slot-id (ids/fn-id "app.execution" :_execute-apply) :fn-row)
        id (ids/binding-id outcome field)
        writer (get-in graph [:binding-by-fn-slot [outcome field]])
        child (:ref-fn-id writer)
        returned (get-in target [:fns parent :return-type-fn-id])
        event #(revisions/single-root-event root (get-in histories [:fn %]))
        version (event child)
        source (revisions/single-root-event root (get-in histories [:binding id]))
        attach (fn [id rows] (mapv #(cond-> % (= id (:id %)) (assoc :return-type-fn-id returned)) rows))]
    (prove! (and (uuid? child) (uuid? returned) (= id (:id writer)) source
                 (= child (:ref-fn-id source))
                 (migration/same-edn? (migration/path-binding {} source true)
                                      (revisions/single-root-event root (projected id)))
                 (every? #(and (event %) (installed %) (migration/same-edn? (installed %) (original %)))
                         [outcome parent child returned])
                 (= [parent] (get-in target [:fns child :parent-ids]))
                 (= returned (:return-type-fn-id (event parent)) (get-in stock [:fns child :return-type-fn-id])
                    (get-in target [:fields field :type-fn-id]))
                 (nil? (:return-type-fn-id version)) (nil? (get-in target [:fns child :return-type-fn-id]))
                 (nil? (get-in plan [:mapping :return-type-origins child]))
                 (some #(= child (:id %)) (get-in plan [:changes :fn]))
                 (some #(= (:id version) (:id %)) (get-in plan [:changes :fn-version]))))
    (-> plan
        (update-in [:changes :fn] (partial attach child))
        (update-in [:changes :fn-version] (partial attach (:id version)))
        (assoc-in [:mapping :return-type-origins child]
                  {:source-type-fn-id nil :target-type-fn-id returned :source-versions {(:id version) nil}}))))


(defn- shared-port
  [target owner label rows]
  (let [id (ids/slot-id owner label)
        fields (map #(get-in target [:fields (one (:target-path %))]) rows)
        type (one (set (map :type-fn-id fields)))]
    (prove! (and (uuid? type) (get-in target [:fns type]) (not (get-in target [:fields id]))
                 (every? #(= (name label) (:name %)) fields)))
    {:id id :type-fn-id type :name (name label) :required true}))


(defn- rejection
  [{:keys [graph timeline target list-paths member-events origins projected root] :as ctx}
   {:keys [analyze add-frame inherited closure]} owner]
  (let [base (inherited ctx owner)
        input (:input base)
        nodes (closure owner)
        stamp (last (sort-by (juxt :created-at :id) (revisions/closure-events ctx nodes)))
        labels (parameters owner)
        entries (surface/public-free-entries owner graph)]
    (prove! (and input (seq nodes) (uuid? (:change-id stamp)) (revisions/single-root-event root [stamp])
                 (= labels (mapv :ext-name entries)) (not-any? :optional? entries)))
    (let [before ((:graph @timeline) (:created-at stamp))
          a (analyze (add-frame target base) owner)
          ports (zipmap labels (map #(ids/slot-id owner %) labels))
          reads (fn [g] (mapv (partial actions/public-reads g owner a @list-paths ports) entries))
          public (reads graph)
          rows (vec (mapcat second public))
          fields (mapv (fn [label [_ rs]] (shared-port target owner label rs)) labels public)
          members (mapv (fn [n {:keys [id]}]
                          {:id (ids/fn-slot-id input id) :fn-id input :slot-id id :position (+ 3 n)}) (range) fields)]
      (prove! (and (= :checked (:status a)) (= entries (surface/public-free-entries owner before))
                   (= public (reads before))
                   (= (count rows) (count (set (map :id rows))))
                   (not-any? (comp member-events :id) members)
                   (not-any? #(or (projected (:id %)) (origins [[owner (:scope-path %)] (:target-path %)])) rows)))
      (assoc base :slots (into {} (map (juxt :id identity)) fields)
             :members members :routes rows :events [stamp] :expected (mapv #(vector % true) labels)
             :adapter-stamps (zipmap (map :id rows) (repeat stamp))))))


(defn restore
  [ctx plan {:keys [resolve-plan analyze] :as ops} issues]
  (let [candidate (row-return ctx plan)
        {:keys [target] :as current} (resolve-plan candidate)]
    (prove! (and target (= :checked (:status (analyze target outcome)))))
    (actions/checked-plan target candidate ops (mapv #(rejection current ops (:id %)) issues) issues)))


(defn replay
  [ctx plan ops]
  (let [issues (filterv #(and (= :rename-projection-required (:code %)) (parameters (:id %))) (:exceptions plan))]
    (or (when (= (set (keys parameters)) (set (map :id issues)))
          (try
            (restore ctx plan ops issues)
            (catch clojure.lang.ExceptionInfo error
              (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
                (throw error)))))
        plan)))
