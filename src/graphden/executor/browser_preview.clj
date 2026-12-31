(ns graphden.executor.browser-preview
  "The self-hosted preview boundary. Stored rows and derived visibility come
   from one database snapshot. This is deliberately unavailable with tenancy."
  (:require
    [graphden.executor.browser-snapshot :as snapshot]
    [graphden.executor.browser-source :as source]
    [graphden.executor.registry.core :as registry]
    [graphden.input.browser :as browser]
    [graphden.input.compile :as compile]
    [graphden.input.list-constructor-receipt :as receipt]
    [graphden.input.read-view :as view]
    [graphden.input.rows :as rows]
    [graphden.input.stock-source :as stock]
    [graphden.tenancy.context :as tenancy]))


(defn- verify-pinned!
  [installed {:keys [fns fields members bindings]}]
  (let [ids (set (filter (:fns installed) (keys fns)))
        pinned-members (select-keys members ids)]
    (stock/verify-authorized!
      installed
      {:fns (select-keys fns ids)
       :members pinned-members
       :fields (select-keys fields (map :slot-id (mapcat val pinned-members)))
       :bindings (into {} (filter (comp ids :fn-id val)) bindings)})))


(defn- nested-projection?
  [installed {:keys [bindings fns]} {:keys [fn-id expression-kind scope-path]}]
  (and (= "projection" expression-kind)
       (not (contains? (:fns installed) fn-id))
       (some (fn [edge]
               (let [target (:ref-fn-id (bindings edge))]
                 (not (receipt/append-only? (get-in fns [target :constraint])))))
             (rows/uuid-path scope-path))))


(defn- scoped-export
  "A projection crossing a nested use needs the checked input frames.
   Collect all entries under one source policy and verify installed rows
   before lowering. A rejected projection must never retry as a flat call."
  [ctx storage authorize! entries policy]
  (let [installed source/*installed-inputs*
        roots (vec (distinct (vals entries)))]
    (when (and installed (not-any? (:fns installed) roots))
      (let [frozen (view/collect-roots storage roots authorize!)]
        (when (some (partial nested-projection? installed frozen) (vals (:bindings frozen)))
          (verify-pinned! installed frozen)
          (let [current (snapshot/capture-context-policy ctx)
                allow? (fn [id]
                         (and (contains? (:fns frozen) id)
                              (= :plain (registry/trace-capture-class id nil))
                              (= :plain (get-in policy [:classes id]) (get-in current [:classes id]))))
                builders (into {} (keep (fn [{:keys [ref-fn-id fn-id] :as edge}]
                                          (when (and ref-fn-id (receipt/linked-builder? (rows/normalize edge) (get-in frozen [:fns ref-fn-id])))
                                            [ref-fn-id fn-id])))
                               (vals (:bindings frozen)))
                allow-list? (fn [id owner]
                              (and (= owner (get builders id))
                                   (not (contains? (:classes policy) id))
                                   (not (contains? (:classes current) id))
                                   (= :unknown (registry/trace-capture-class id nil))))
                graph (update frozen :bindings #(group-by :fn-id (vals %)))]
            (browser/export-entries
              entries
              (fn [id]
                (let [input (view/collect-frozen id graph)
                      {:keys [analysis] :as prepared} (compile/prepare-boot-stored (:base-fns ctx) input id)]
                  [analysis (assoc (compile/lowering-options analysis prepared) :allow-fn? allow? :allow-list? allow-list?)])))))))))


(defn- checked-export
  [ctx storage authorize! entries policy]
  (try
    (scoped-export ctx storage authorize! entries policy)
    (catch clojure.lang.ExceptionInfo error
      (if (= :input/compile-rejected (:type (ex-data error)))
        (throw (ex-info "Cannot export the checked input graph"
                        {:type :browser-plan/unsupported :reason :input-rejected}))
        (throw error)))))


(defn export-current
  [ctx entries]
  ;; This must precede ANY privileged graph read, including registry warmup.
  (when (tenancy/tenancy-addon-active?)
    (throw (ex-info "Browser preview is limited to self-hosted installations"
                    {:type :browser-plan/unsupported :reason :tenancy-disabled})))
  (when-not (and (map? entries) (seq entries)
                 (every? #{:initial :update :view} (keys entries))
                 (every? uuid? (vals entries)))
    (throw (ex-info "Valid browser entry identities are required"
                    {:type :browser-plan/unsupported :reason :invalid-entries})))
  (let [policy (snapshot/capture-context-policy ctx)]
    (source/with-context-snapshot
      ctx (:storage ctx)
      (fn [storage authorize!]
        (or (checked-export ctx storage authorize! entries policy)
            (let [graph (source/collect-closure storage (vals entries) authorize!)
                  captured {:graph graph :namespaces (source/collect-namespaces storage graph)}]
              (snapshot/export-snapshot captured (:base-fns ctx) entries policy)))))))
