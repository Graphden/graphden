(ns graphden.input.offline-descriptor-state
  "Share the recursive form state between the union branch and its depth calculation."
  (:require
    [graphden.input.callback-map :as callback]
    [graphden.input.compile :as compile]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private branch (ids/fn-id "app.forms" :_anon-9a782815d6a7328e))
(def ^:private caller (ids/fn-id "app.forms" :_anon-b4ba34f64b78d65f))


(defn- proposal
  [idx graph uses original trusted]
  (let [a (:analysis (compile/compile-stored (view/collect-frozen branch idx) branch trusted))
        links (into {} (map (juxt :from :source)) (:projections a))
        sites (fn [k]
                (set (map (partial paths/terminal links uses branch)
                          (original #(:readers (routes/supplied-reader-ownership graph branch k))))))
        state (paths/slot idx caller "descriptor-state")
        input (get-in idx [:fns branch :input-type-fn-id])
        reads (sort (sites :descriptor-state))
        rows (mapv (fn [[[owner via] target]]
                     (prove! (= branch owner))
                     (paths/project branch state [via target])) reads)
        copies (for [r (get-in idx [:bindings caller]) :when (= [state] (:projection-path r))]
                 (dissoc r :author-id :author-label))
        direct (one (filter #(= [state] (:target-path %)) copies))
        nested (one (remove #{direct} copies))
        prefix (subvec (:scope-path direct) 0 (min 3 (count (:scope-path direct))))]
    (prove! (and (= :checked (:status a)) (empty? (get-in graph [:children-by-fn branch]))
                 (= #{[[branch []] [(paths/slot idx branch "item")]]} (sites :item))
                 (= (ids/fn-id "app.forms" :_descriptor-union-branch) (get-in idx [:by-id (first prefix) :ref-fn-id]))
                 (= branch (get-in idx [:by-id (peek prefix) :ref-fn-id]))
                 (every? #(callback/exact-projection-fallback? [] [state] %) copies)
                 (= 2 (count rows))
                 (= (set (map (juxt :scope-path :target-path) copies))
                    (set (for [item rows] [(into prefix (:scope-path item)) (:target-path item)])))))
    [{:changes [{:member {:fn-id input :slot-id state :position 2 :id (ids/fn-slot-id input state)}
                 :rows rows}]
      :moves [{:move [direct (assoc direct :scope-path prefix)] :drop [nested]}]
      :callers [caller]}]))


(defn replay
  [source plan history original trusted]
  (mounted/replay source plan history original trusted
                  {:operations {branch true} :labels [:item :descriptor-state] :observe-at proposal
                   :version-kind :descriptor-state-version}))
