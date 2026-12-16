(ns graphden.input.offline-form-branch
  "Expose the positional index of the form branch predicate. The branch list
   stays on its typed lookup, supplied independently by the enclosing search."
  (:require
    [graphden.input.callback-map :as callback]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private predicate (ids/fn-id "app.forms" :_render-branch-fits?))
(def ^:private lookup (ids/fn-id "app.forms" :_render-indexed-branch))
(def ^:private active (ids/fn-id "app.forms" :_render-active))


(defn- proposal
  [idx graph uses original _]
  (let [reader (fn [k]
                 (let [site (one (original #(:readers (routes/supplied-reader-ownership graph predicate k))))]
                   (scoped/replay-address uses [(:uses site) [(:slot-id site)]])))
        [via target :as index] (reader :branch-index)
        [scope branches] (reader :branches)
        field (one target)
        input (get-in idx [:fns predicate :input-type-fn-id])
        caller (:ref-fn-id (paths/local-row idx active (paths/slot idx active "value")))
        edge (one (filter #(= predicate (:ref-fn-id %)) (get-in idx [:bindings caller])))
        capture (one (filter #(and (= (into [(:id edge)] via) (:scope-path %))
                                   (= branches (:target-path %))) (get-in idx [:bindings caller])))]
    (prove! (and (= ["branch-index"] (get-in graph [:fn-map predicate :lambda-params])
                    (get-in idx [:fns predicate :lambda-params]))
                 (= via scope) (= lookup (get-in idx [:by-id (peek via) :ref-fn-id]))
                 (= field (paths/slot idx lookup "branch-index"))
                 (= branches [(paths/slot idx lookup "branches")])
                 (callback/exact-projection-fallback? [] branches capture)))
    [{:callers [caller active]
      :changes [{:member {:fn-id input :slot-id field :id (ids/fn-slot-id input field)
                          :position (inc (apply max (map :position (get-in idx [:members input]))))}
                 :rows [(paths/project predicate field index)]}]}]))


(defn replay
  [source plan history original trusted]
  (mounted/replay source plan history original trusted
                  {:operations {predicate true} :observe-at proposal :version-kind :form-branch-index
                   :labels [:current-value :type-expr :value :branch-index]}))
