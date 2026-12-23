(ns graphden.input.offline-method-readers
  "Place an installed route handler at the original method's callable input."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.ambient-method :as method]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]))


(defn- method-scope
  [graph paths owner id handler]
  (when-let [writer (get-in graph [:binding-by-fn-slot [owner method/method-port]])]
    (when (= [id handler] ((juxt :id :ref-fn-id) writer))
      (try
        (let [index (routes/reference-reader-index graph owner writer {})
              [{:keys [reader]} & more] (filter #(= id (:binding-id (:origin %))) (:reads index))]
          (when (and (:complete? index) reader (empty? more) (empty? (:callbacks reader))
                     (= method/method-port (:slot-id reader)) (seq (:uses reader)))
            (first (scoped/replay-address paths [(:uses reader) []]))))
        (catch clojure.lang.ExceptionInfo error
          (when-not (= ::routes/unsupported (:type (ex-data error))) (throw error)))))))


(defn- stable-step
  [{:keys [root target projected]} id]
  (let [events (projected id)
        row (get-in target [:by-id id])
        link (juxt :fn-id :scope-path :target-path :expression-kind :ref-fn-id)]
    (when (and (seq events) (= "ref" (:expression-kind row)) (uuid? (:ref-fn-id row))
               (every? #(and (revisions/single-root-event root [%]) (= (link row) (link %))) events))
      (first (sort-by :created-at events)))))


(defn- request-uses
  [graph handler]
  (try
    (let [sites (:readers (routes/supplied-reader-ownership graph handler :request))]
      (when (and (seq sites) (every? #(and (seq (:uses %)) (empty? (:callbacks %))) sites))
        (set (map (juxt :uses :slot-id) sites))))
    (catch clojure.lang.ExceptionInfo error
      (when-not (= ::routes/unsupported (:type (ex-data error))) (throw error)))))


(defn- placement
  [{:keys [root projected origins] :as ctx} {:keys [fn-id id target-path] :as row} scope uses]
  (let [birth (revisions/single-root-event root (projected id))
        events (map (partial stable-step ctx) (into (conj scope id) (mapcat first uses)))
        edit {:scope-path scope}]
    (when (and birth (every? some? events)
               (= id (origins [[fn-id []] target-path]))
               (not (origins [[fn-id scope] target-path]))
               (apply = (map (comp class :created-at) events)))
      (let [stamp (last (sort-by (juxt :created-at :id) events))]
        (cond-> {:owner fn-id :edits {id edit} :events [stamp]}
          (neg? (compare (:created-at birth) (:created-at stamp)))
          (assoc :transition (ordinary/projection-version
                               stamp (dissoc (merge row edit) :author-id :author-label :org-id))))))))


(defn- same-call?
  [analysis owner scope handler-args]
  (let [reference (get-in analysis [:scopes scope :bindings [[owner scope] [method/method-port]] :reference])]
    (and (= :checked (:status analysis))
         (empty? (get-in analysis [:public-input :root :fields]))
         (= :graph-callable (:mode reference)) (:capture-resolved? reference)
         (= (or (seq handler-args) [:arg]) (keys (second (:callable-type reference)))))))


(defn frame
  "Prove the factory stays nullary and its handler retains the original
   callback arguments at the unique live assignment in every batch."
  [{:keys [target graph installed timeline list-paths] :as ctx} owner id analyze]
  (let [{:keys [ref-fn-id target-path scope-path] :as row} (get-in target [:by-id id])]
    (when (and (= [method/method-port] target-path) (= [] scope-path)
               (= owner (:fn-id row)) (installed owner) (installed ref-fn-id)
               (= {:names [] :accepted #{}} (surface/surface-names owner graph)))
      (when-let [scope (method-scope graph @list-paths owner id ref-fn-id)]
        (let [args (surface/surface-names ref-fn-id graph)
              uses (when (= [:request] (:names args)) (request-uses graph ref-fn-id))]
          (when-let [proposal (placement ctx row scope uses)]
            (let [{:keys [cuts root-only?] at :graph} @timeline
                  cutoff (:created-at (first (:events proposal)))]
              (when (and root-only? (root-only? owner) (root-only? ref-fn-id)
                         (contains? cuts cutoff) (or (= [] (:names args)) uses)
                         (= (:accepted args) (set (:names args)))
                         (same-call? (analyze proposal) owner scope (:names args))
                         (every? (fn [cut]
                                   (let [original (at cut)]
                                     (and (= scope (method-scope original @list-paths owner id ref-fn-id))
                                          (= args (surface/surface-names ref-fn-id original))
                                          (or (not uses) (= uses (request-uses original ref-fn-id))))))
                                 (subseq cuts >= cutoff)))
                proposal))))))))


(defn- literal-reader?
  [graph owner id slot path]
  (when-let [writer (get-in graph [:binding-by-fn-slot [owner slot]])]
    (when (= id (:id writer))
      (try
        (let [index (routes/literal-reader-index graph owner writer)
              readers (for [[origin readers] (:readers-by-origin index)
                            :when (= id (:binding-id origin)) reader readers]
                        (mapv reader [:uses :slot-id :callbacks]))]
          (and (:complete? index) (= [[path slot []]] readers)))
        (catch clojure.lang.ExceptionInfo error
          (when-not (= ::routes/unsupported (:type (ex-data error))) (throw error)))))))


(defn literal-frame
  "Move a method literal together with its handler at the first callable
   revision. Older versions retain the original unscoped writer."
  [{:keys [root graph target stock projected installed original histories origins timeline]}
   owner id {:keys [scope activation]}]
  (let [{:keys [target-path] :as row} (get-in target [:by-id id])
        slot (first target-path)
        path (when (next scope) (pop scope))
        pinned (dissoc (get-in stock [:by-id id]) :org-id :author-id :author-label)
        birth (revisions/single-root-event root (get-in histories [:binding id]))
        cutoff (:created-at activation)
        {:keys [cuts] at :graph} @timeline]
    (when (and path birth cutoff (contains? cuts cutoff)
               (= "method" (get-in graph [:slot-map slot :name]))
               (= [owner [] [slot] "value" true] (mapv row [:fn-id :scope-path :target-path :expression-kind :value-present]))
               (string? (:value row)) (nil? (:org-id row))
               (installed owner) (migration/same-edn? (installed owner) (original owner))
               (migration/same-edn? (migration/path-binding {} birth true) (revisions/single-root-event root (projected id)))
               (migration/same-edn? pinned (assoc (dissoc row :author-id :author-label :org-id) :scope-path path))
               (= id (origins [[owner []] target-path])) (not (origins [[owner path] target-path]))
               (= (class cutoff) (class (:created-at birth))) (neg? (compare (:created-at birth) cutoff))
               (literal-reader? graph owner id slot path)
               (every? #(literal-reader? (at %) owner id slot path) (subseq cuts >= cutoff)))
      {:owner owner :edits {id {:scope-path path}}
       :transition (ordinary/projection-version activation pinned)})))
