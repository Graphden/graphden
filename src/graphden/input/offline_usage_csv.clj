(ns graphden.input.offline-usage-csv
  "Share the usage row query's optional request with the CSV exporter."
  (:require
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private execution (partial ids/fn-id "app.execution"))
(def ^:private exporter (execution :_usage-csv-text))
(def ^:private rows (execution :_usage-csv-rows))


(defn- proposal
  [idx graph _ original _]
  (let [readers (original #(:readers (routes/supplied-reader-ownership graph exporter :request)))
        writer (paths/local-row idx exporter (paths/slot idx exporter "rows"))
        input (get-in idx [:fns exporter :input-type-fn-id])
        request (paths/slot idx rows "request")
        memberships (get-in idx [:members (get-in idx [:fns rows :input-type-fn-id])])
        fallback (:input-default (one (filter #(= request (:slot-id %)) memberships)))]
    (prove! (and (= rows (:ref-fn-id writer)) (= {:value nil} fallback)
                 (= 6 (count readers))
                 (every? #(and (= :request (:name %)) (= (:id writer) (first (:uses %)))) readers)))
    [{:callers [(execution :api-usage-csv-handler) (ids/fn-id "app.routes" :api-usage-csv)]
      :changes [{:member {:id (ids/fn-slot-id input request) :fn-id input :slot-id request
                          :input-default fallback :position (inc (apply max (map :position (get-in idx [:members input]))))}
                 :rows [(paths/project exporter request [[(:id writer)] [request]])]}]}]))


(defn replay
  [source plan history original trusted]
  (mounted/replay source plan history original trusted
                  {:operations {exporter true} :observe-at proposal :labels [:request] :version-kind :usage-csv-request}))
