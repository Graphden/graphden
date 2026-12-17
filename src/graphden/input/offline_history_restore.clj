(ns graphden.input.offline-history-restore
  "Share the request and parsing options of history preview and commit."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private labels [:request :default :limit])


(def ^:private operations
  {(ids/fn-id "app.editor" :_history-restore-commit-loaded) [6 67]
   (ids/fn-id "app.editor" :_history-restore-preview-loaded) [5 18]})


(defn- move-input
  [fields [[_ via k] copies]]
  (let [[row & others] (sort-by :id copies)
        field (fields k)]
    (prove! (and (uuid? field) (apply = (map #(dissoc % :scope-path :target-path :id) copies))
                 (if (= k :request)
                   (= ["projection" [] [field] false]
                      (mapv row [:expression-kind :projection-scope-path :projection-path :value-present]))
                   (= ["value" true nil] (mapv row [:expression-kind :value-present :value])))))
    {:move [row (assoc row :scope-path via :target-path [field])] :drop others}))


(defn- proposal
  [idx graph uses original trusted id]
  (let [[request-count mounted-count] (operations id)
        a (:analysis (compile/compile-stored (view/collect-frozen id idx) id trusted))
        links (into {} (map (juxt :from :source)) (:projections a))
        sites (original #(into {} (for [k labels]
                                    [k (set (map (partial paths/terminal links uses id)
                                                 (:readers (routes/supplied-reader-ownership graph id k))))])))
        labels-at (into {} (for [[k addresses] sites [[_ via] path] addresses] [[via path] k]))
        mounted (for [r (vals (:by-id idx))
                      [n edge] (map-indexed vector (:scope-path r))
                      :when (= id (get-in idx [:by-id edge :ref-fn-id]))
                      :let [via (:scope-path r) k (labels-at [(subvec via (inc n)) (:target-path r)])]]
                  (do (prove! k)
                      [[(:fn-id r) (subvec via 0 (inc n)) k] (dissoc r :author-id :author-label)]))
        groups (reduce (fn [m [k v]] (update m k (fnil conj []) v)) {} mounted)
        request (one (set (for [[[_ _ k] r] mounted :when (= :request k)] (one (:projection-path r)))))
        fields (into {:request request}
                     (for [k [:default :limit]] [k (one (set (map (comp one second) (sites k))))]))
        input (get-in idx [:fns id :input-type-fn-id])
        ms (get-in idx [:members input])
        pos (inc (apply max (map :position ms)))]
    (prove! (and (= :checked (:status a)) (empty? (get-in graph [:children-by-fn id]))
                 (= {:names labels :accepted (set labels)} (original #(surface/surface-names id graph)))
                 (= [request-count 3 3] (mapv #(count (sites %)) labels))
                 (= (+ request-count 6) (count labels-at)) (= mounted-count (count mounted))
                 (= (mapv name labels) (mapv #(get-in idx [:fields (fields %) :name]) labels))
                 (some #(= [request] (second %)) (:request sites))
                 (not-any? (comp (set (vals fields)) :slot-id) ms)))
    {:changes (mapv (fn [k n]
                      (let [field (fields k)]
                        {:member {:fn-id input :slot-id field :id (ids/fn-slot-id input field) :position n}
                         :rows (mapv (fn [[[owner via] path]]
                                       (prove! (= id owner))
                                       (paths/project id field [via path])) (sort (sites k)))}))
                    labels (range pos (+ pos 3)))
     :moves (mapv (partial move-input fields) (sort-by key groups))
     :callers (set (map first (keys groups)))}))


(defn replay
  [source plan history original trusted]
  (mounted/replay source plan history original trusted
                  {:operations operations :labels labels :version-kind :restore-input-version
                   :observe-at (fn [idx graph uses archived roots]
                                 (mapv (partial proposal idx graph uses archived roots) (keys operations)))}))
