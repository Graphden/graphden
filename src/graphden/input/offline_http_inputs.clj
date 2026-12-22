(ns graphden.input.offline-http-inputs
  "Check the middleware segments at the same handler boundaries as HTTP boot."
  (:require
    [graphden.input.callback-map :as callback]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private app (partial ids/fn-id "app.server"))
(def ^:private response (ids/fn-id "web.ring-adapter" :router-ring-response))
(def ^:private branch (ids/fn-id "web.branch-router" :branch-routing-wrap))
(def ^:private application (app :_app-ring-response))
(def ^:private dispatch (app :_branch-routed-handler))
(def ^:private cached (app :_app-cached))


(def ^:private segments
  {application {:func (app :_router) :storage-query (ids/fn-id "storage.pg" :pg-query)}
   dispatch {:base-handler application}
   cached {:base-handler (app :_app-encoded)}})


(defn- segment
  [id idx]
  (let [edges (into #{} (map #(ids/binding-id id (paths/slot idx id (name %)))) (keys (segments id)))]
    (view/collect-frozen id (update-in idx [:bindings id] #(filterv (fn [r] (not (edges (:id r)))) %)))))


(defn- proposal
  [idx graph uses original _]
  (doseq [[owner links] segments [k to] links]
    (let [field (paths/slot idx owner (name k))
          old (get-in graph [:binding-by-fn-slot [owner field]])
          row (paths/local-row idx owner field)]
      (prove! (and (= to (:ref-fn-id old) (:ref-fn-id row))
                   (= (:id old) (ids/binding-id owner field) (:id row))
                   (= "ref" (:expression-kind row)) (not (:value-present row))))))
  (let [field (paths/slot idx response "func")
        writer (paths/local-row idx application field)
        reader (one (original #(paths/original-reads graph writer)))
        [via target :as address] (scoped/replay-address uses [(:uses reader) [(:slot-id reader)]])
        prior (one (filter #(and (= via (:scope-path %)) (= target (:target-path %)))
                           (get-in idx [:bindings application])))]
    (prove! (and (= #{application} (get-in graph [:children-by-fn response]))
                 (= (ids/fn-id "web.ring-adapter" :router-result) (:fn-id reader))
                 (callback/exact-projection-fallback? [] [field] prior)))
    [{:changes [{:rows [(paths/project response field address)]}]
      :drop [(dissoc prior :author-id :author-label)]}]))


(defn- verify-segment
  [idx _ _ _ owner analysis]
  (let [routes (get-in analysis [:public-input :routes])
        handler (if (#{application response} owner) :func :base-handler)]
    (doseq [k [handler :request]]
      (let [port (routes [k])
            declared (if (= :request k) (if (#{branch dispatch} owner) branch response) owner)]
        (prove! (and (:whole-bindable? port) (= :input-field (:kind port))
                     (= [[owner []] [(paths/slot idx declared (name k))]] (:address port))))))
    (prove! (types/fn-type? (:type (routes [handler]))))
    (doseq [[path entry] routes
            :when (and (#{:m :else} (first path)) (= :input-field (:kind entry)))]
      (prove! (and (= :default (last path)) (not (:required entry)))))))


(defn replay
  [source plan history original trusted]
  (let [labels {application [:m :func :request :storage-query] response [:m :func :request]
                dispatch [:request :base-handler] branch [:request :base-handler] cached [:else :base-handler :request]}
        ;; The forwarding pass can already prove the branch wrapper. It
        ;; still participates in every segment and revision check.
        pending? (some #(and (= branch (:id %)) (= :rename-projection-required (:code %))) (:exceptions plan))]
    (mounted/replay source plan history original trusted
                    {:operations (if pending? labels (dissoc labels branch))
                     :companions (when-not pending? (select-keys labels [branch]))
                     :labels labels :observe-at proposal :collect segment
                     :verify-analysis verify-segment :version-kind :http-input})))
