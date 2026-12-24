(ns graphden.input.offline-inheritance-intent
  "Connect the editor's unary request to each separately verified command
   and preview call, preserving the original list and writer timeline."
  (:require
    [graphden.input.migration :as migration]
    [graphden.input.offline-callback-maps :as callbacks]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private owner (ids/fn-id "app.routes" :partial-inheritance-intent))
(def ^:private handler (ids/fn-id "app.editor" :_partial-inheritance-intent-handler))
(def ^:private preview (ids/fn-id "app.editor" :_inheritance-intent-preview))
(def ^:private command (ids/fn-id "app.editor" :_inheritance-intent-command))
(def ^:private request (ids/slot-id (ids/fn-id "app.inheritance" :preview-inheritance) :request))


(defn- handler-paths
  [{:keys [graph list-paths target]}]
  (let [sites (routes/request-boundaries graph handler #{command preview})
        groups (group-by (comp first key) sites)
        [body & others] (get-in target [:bindings handler])
        [inherited] (remove #{(:id body)} (keys groups))
        parent (get-in target [:by-id inherited])
        relative (fn [id] (into {} (map (fn [[via consumer]] [(subvec via 1) consumer])) (groups id)))]
    ;; Both the inherited Ring body alias and the local writer reach the
    ;; same 17 consumers. Only the local writer invokes the renderer.
    (when (and (= 34 (count sites)) (= 2 (count groups)) (empty? others)
               (= "ref" (:expression-kind body)) (= [] (:scope-path body))
               (= "projection" (:expression-kind parent))
               (= [] (:scope-path parent) (:projection-scope-path parent))
               (= (:target-path body) (:projection-path parent))
               (= (relative inherited) (relative (:id body))))
      (into {} (map (fn [[via child]]
                      [(first (scoped/replay-address @list-paths [via [request]])) child]))
            (groups (:id body))))))


(defn- edge-event
  [{:keys [root projected target]} id]
  (let [versions (sort-by :created-at (projected id))
        last-event (last versions)]
    (when (and (or (= 1 (count versions))
                   (and (= 2 (count versions)) (:change-revision last-event)
                        (revisions/historical-event root [(first versions)])
                        (neg? (compare (:created-at (first versions)) (:created-at last-event)))))
               (= (:ref-fn-id last-event) (get-in target [:by-id id :ref-fn-id]))
               (revisions/single-root-event root [last-event]))
      last-event)))


(defn- route-pair
  [{:keys [target member-events root projected origins] :as ctx} [via child]]
  (let [input (get-in target [:fns child :input-type-fn-id])
        [port & more] (filter #(= "request" (get-in target [:fields (:slot-id %) :name])) (get-in target [:members input]))
        available (revisions/single-root-event root (member-events (:id port)))
        events (mapv (partial edge-event ctx) via)]
    (when (and available (empty? more) (seq via) (every? some? events)
               (= child (get-in target [:by-id (peek via) :ref-fn-id])))
      (let [row (paths/project handler request [via [(:slot-id port)]])]
        (when-not (or (projected (:id row)) (origins [[handler via] [(:slot-id port)]]))
          [row (last (sort-by (juxt :created-at :id) (conj events available)))])))))


(defn- handler-frame
  [{:keys [target member-events] :as ctx}]
  (let [input (get-in target [:fns handler :input-type-fn-id])
        ports (get-in target [:members input])
        member {:fn-id input :slot-id request :id (ids/fn-slot-id input request)
                :position (inc (reduce max -1 (keep :position ports)))}
        calls (handler-paths ctx)]
    (when (and input (= {preview 13 command 4} (frequencies (vals calls)))
               (not (member-events (:id member)))
               (not-any? #(= "request" (get-in target [:fields (:slot-id %) :name])) ports))
      (let [pairs (mapv (partial route-pair ctx) (sort-by key calls))]
        (when (every? some? pairs)
          {:owner handler :input input :members [member] :routes (mapv first pairs)
           :events (sort-by (juxt :created-at :id) (map second pairs))
           :adapter-stamps (into {} (map (fn [[row event]] [(:id row) event])) pairs)})))))


(defn replay
  [{:keys [target installed original] :as ctx} plan trusted install resolve-plan]
  (let [pending (into #{} (keep #(when (= :rename-projection-required (:code %)) (:id %))) (:exceptions plan))]
    (or (when (and (not-any? pending [preview command])
                   (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) [handler owner command preview]))
          (when-let [moved (callbacks/install-request-handler ctx plan trusted owner handler)]
            (try
              (when-let [frame (handler-frame ctx)]
                (let [trial (install target moved [frame] [])
                      idx (:target (resolve-plan trial))
                      storage (assoc idx :bindings (:by-id idx))]
                  (when idx
                    (doseq [id [owner handler] row (get-in idx [:bindings id])]
                      (inputs/validate-row! storage row))
                    trial)))
              (catch clojure.lang.ExceptionInfo error
                (when-not (= ::routes/unsupported (:type (ex-data error))) (throw error))))))
        plan)))
