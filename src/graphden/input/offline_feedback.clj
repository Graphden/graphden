(ns graphden.input.offline-feedback
  "Expose the request read under the guarded feedback body parser."
  (:require
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private feedback (partial ids/fn-id "app.feedback"))
(def ^:private predicate (feedback :_fb-honeypot?))
(def ^:private raw (feedback :_fb-body-raw))
(def ^:private api (ids/fn-id "app.routes" :api-feedback))


(defn- proposal
  [idx graph _ original _]
  (let [via (loop [owner predicate path [] names ["string" "value" "coll" "body" "string" "value"]]
              (if-let [k (first names)]
                (let [field (paths/slot idx owner k)
                      row (paths/local-row idx owner field)
                      old (get-in graph [:binding-by-fn-slot [owner field]])]
                  (prove! (and (= "ref" (:expression-kind row)) (= (:id row) (:id old))
                               (= (:ref-fn-id row) (:ref-fn-id old))))
                  (recur (:ref-fn-id row) (conj path (:id row)) (next names)))
                (do (prove! (= owner raw)) path)))
        input (get-in idx [:fns predicate :input-type-fn-id])
        field (paths/slot idx raw "request")
        reader (one (original #(:readers (routes/supplied-reader-ownership graph raw :request))))]
    (prove! (= [raw field :request []] ((juxt :fn-id :slot-id :name :uses) reader)))
    [{:callers [(feedback :_fb-result) (feedback :feedback-handler) api]
      :changes [{:member {:id (ids/fn-slot-id input field) :fn-id input :slot-id field
                          :position (inc (apply max (map :position (get-in idx [:members input]))))}
                 :rows [(paths/project predicate field [via [field]])]}]}]))


(defn- verify-handler
  [idx _ _ _ owner analysis]
  (when (= api owner)
    (let [field (paths/slot idx predicate "request")
          site (one (for [{:keys [parameters call-sites]} (vals (:closures analysis))
                          :when (= [:request] parameters)
                          {:keys [target] :as site} call-sites
                          :when (= predicate (get-in idx [:by-id (peek (second (first target))) :ref-fn-id]))]
                      site))]
      (prove! (= [:request [] [field]] [(:parameter site) (:value-path site) (second (:target site))])))))


(defn replay
  [source plan history original trusted]
  (mounted/replay source plan history original trusted
                  {:operations {predicate true} :observe-at proposal :labels [:request]
                   :verify-analysis verify-handler :version-kind :feedback-request}))
