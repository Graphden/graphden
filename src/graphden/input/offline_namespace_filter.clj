(ns graphden.input.offline-namespace-filter
  "Bind the namespace predicate from the same nullable id in direct and HTTP calls."
  (:require
    [graphden.input.callback-map :as callback]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-scoped :as scoped]
    [graphden.packages.records.ids :as ids]))


(def ^:private owner (ids/fn-id "web.crud" :graph-namespace-fns))


(defn- proposal
  [idx graph uses original _]
  (let [child (one (get-in graph [:children-by-fn owner]))
        field (paths/slot idx owner "namespace-id")
        writer (paths/local-row idx child field)
        reader (one (original #(paths/original-reads graph writer)))
        [via target :as address] (scoped/replay-address uses [(:uses reader) [(:slot-id reader)]])
        prior (one (filter #(and (= via (:scope-path %)) (= target (:target-path %)))
                           (get-in idx [:bindings child])))]
    (prove! (and (= [owner] (get-in idx [:fns child :parent-ids]))
                 (= "ref" (:expression-kind writer))
                 (callback/exact-projection-fallback? [] [field] prior)))
    [{:changes [{:rows [(paths/project owner field address)]}]
      :drop [(dissoc prior :author-id :author-label)]
      :callers [child]}]))


(defn replay
  [source plan history original trusted]
  (mounted/replay source plan history original trusted
                  {:operations {owner true} :observe-at proposal :labels [:namespace-id]
                   :version-kind :namespace-filter-input}))
