(ns graphden.input.offline-view-save
  "Share the handler's Ring request between command parsing and guarded publication."
  (:require
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.packages.records.ids :as ids]))


(def ^:private save (ids/fn-id "app.views" :save-explorer-view))
(def ^:private result (ids/fn-id "app.views" :_view-save-result))
(def ^:private handler (ids/fn-id "app.views" :api-view-save-handler))
(def ^:private operation (ids/fn-id "app.views" :_save-explorer-view-operation))
(def ^:private parser (ids/fn-id "app.views" :_view-save-command))


(defn- proposal
  [idx graph _ original _]
  (let [body (paths/local-row idx save (paths/slot idx save "body"))
        command (paths/local-row idx result (paths/slot idx result "command"))
        envelope (paths/local-row idx handler (paths/slot idx handler "envelope"))
        request (paths/slot idx save "request")
        raw (paths/slot idx parser "request")
        port (one (filter #(= [raw] (:projection-path %)) (get-in idx [:bindings handler])))
        input-read (one (original #(paths/original-reads graph command)))]
    (prove! (and (= [save] (get-in idx [:fns result :parent-ids]))
                 (= ["request"] (get-in idx [:fns handler :lambda-params]))
                 (= [operation parser result] (mapv :ref-fn-id [body command envelope]))
                 (= [:command [(:id body)] (paths/slot idx operation "command")]
                    ((juxt :name :uses :slot-id) input-read))
                 (= request (paths/slot idx result "request"))
                 (= ["projection" [] [(:id envelope) (:id command)] [raw]]
                    ((juxt :expression-kind :projection-scope-path :scope-path :target-path) port))))
    [{:drop [(dissoc port :author-id :author-label)]
      :changes [{:rows [(paths/project save (paths/slot idx save "command") [[(:id body)] [(:slot-id input-read)]])
                        (paths/project save request [[(:id body)] [(paths/slot idx operation "request")]])
                        (paths/project result request [[(:id command)] [raw]])
                        (paths/project handler request [[(:id envelope)] [request]])]}]}]))


(defn- typed-handler
  "Replace only the migration-generated parser port. Preserve its position and birth."
  [plan idx]
  (let [input (get-in idx [:fns handler :input-type-fn-id])
        raw (paths/slot idx handler "request")
        request (paths/slot idx save "request")
        id (:id (one (filter #(= raw (:slot-id %)) (get-in idx [:members input]))))
        member (one (filter #(= id (:id %)) (get-in plan [:additions :fn-slot])))
        version (one (filter #(= id (:fn-slot-id %)) (get-in plan [:additions :fn-slot-version])))]
    (prove! (and (= raw (paths/slot idx parser "request")) (not= raw request)
                 (= [input raw 3 nil] ((juxt :fn-id :slot-id :position :input-default) member)
                    ((juxt :fn-id :slot-id :position :input-default) version))
                 (nil? (:deleted-at version))))
    (-> plan
        (update-in [:additions :fn-slot] #(filterv (complement #{member}) %))
        (update-in [:additions :fn-slot-version] #(filterv (complement #{version}) %)))))


(defn replay
  [source plan history original trusted]
  (let [pending (set (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan)))]
    (if (and (pending save) (pending result) (:graph history) (= 1 (count (:branch source))))
      (try
        (let [idx (ordinary/index-target source plan)
              input (get-in idx [:fns handler :input-type-fn-id])
              request (paths/slot idx save "request")
              member {:fn-id input :slot-id request :id (ids/fn-slot-id input request) :position 3}
              base (typed-handler plan idx)
              candidate (mounted/replay source base history original trusted
                                        {:operations {save true result true} :companions {handler true}
                                         :labels {save [:command :request] result [:command :request] handler [:envelope :request]}
                                         :observe-at (fn [& args] (assoc-in (apply proposal args) [0 :changes 0 :member] member))
                                         :version-kind :view-save-request})]
          (if (identical? base candidate) plan candidate))
        (catch clojure.lang.ExceptionInfo error
          (if (= "graphden.input.offline-reader-paths" (some-> error ex-data :type namespace)) plan (throw error))))
      plan)))
