(ns graphden.input.offline-form-render
  "Share the form and current value with the recursive renderer's initial state."
  (:require
    [graphden.input.callback-map :as callback]
    [graphden.input.compile :as compile]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-scoped :as scoped]
    [graphden.packages.records.ids :as ids]))


(def ^:private renderer (ids/fn-id "app.forms" :build-form))
(def ^:private value-form (ids/fn-id "app.forms" :build-value-form))
(def ^:private control (ids/fn-id "app.forms" :_value-form-control))
(def ^:private route (ids/fn-id "app.routes" :api-value-form))


(defn- render-input
  [idx graph uses original owner k]
  (let [field (paths/slot idx renderer k)
        writer (paths/local-row idx owner field)
        reader (one (original #(paths/original-reads graph writer)))
        [via target :as address] (scoped/replay-address uses [(:uses reader) [(:slot-id reader)]])
        prior (one (filter #(and (= via (:scope-path %)) (= target (:target-path %)))
                           (get-in idx [:bindings owner])))
        state (paths/local-row idx renderer (paths/slot idx renderer "input"))]
    (prove! (and (= [(:id state)] via) (= k (get-in idx [:fields (one target) :name]))
                 (callback/exact-projection-fallback? [] [field] prior)))
    [(dissoc prior :author-id :author-label) (paths/project renderer field address)]))


(defn- proposal
  [idx graph uses original _]
  (prove! (and (= #{value-form} (get-in graph [:children-by-fn renderer]))
               (= #{control} (get-in graph [:children-by-fn value-form]))))
  (let [inputs [(render-input idx graph uses original value-form "form")
                (render-input idx graph uses original control "current-value")]]
    [{:drop (mapv first inputs) :changes [{:rows (mapv second inputs)}] :callers [route]}]))


(defn replay
  [source plan history original trusted]
  (mounted/replay source plan history original trusted
                  {:operations {renderer true value-form true control true}
                   :labels {renderer [:form :current-value]
                            value-form [:form :current-value]
                            control [:form :current-value :eff-type]}
                   :prepare compile/prepare-form :observe-at proposal :version-kind :form-render-input}))
