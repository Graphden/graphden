(ns graphden.input.offline-install-step
  "Share the original state and lookup default across recursive install operations."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private operations
  ;; Physical reads of state, reads of default, and caller-supplied nils.
  {(ids/fn-id "app.registry" :_inst-i-materialized?) [5 10 2]
   (ids/fn-id "app.registry" :_inst-i-pin) [2 4 4]
   (ids/fn-id "app.registry" :_inst-resolved) [2 3 10]})


(defn- argument
  [idx graph uses owner label position count-expected]
  (let [input (get-in idx [:fns owner :input-type-fn-id])
        readers (:readers (routes/supplied-reader-ownership graph owner label))
        field (one (set (map :slot-id readers)))
        sites (set (map #(scoped/replay-address uses [(:uses %) [field]]) readers))]
    (prove! (and (= count-expected (count sites)) (every? #(empty? (:callbacks %)) readers)
                 (= (name label) (get-in idx [:fields field :name]))
                 (false? (get-in idx [:fields field :required]))
                 (not-any? #(= field (:slot-id %)) (get-in idx [:members input]))))
    {:member {:fn-id input :slot-id field :id (ids/fn-slot-id input field) :position position}
     :rows (mapv (partial paths/project owner field) (sort sites))}))


(defn- move-default
  [[[_ via] copies]]
  (let [[row & others] (sort-by :id copies)]
    (prove! (and (= "value" (:expression-kind row)) (true? (:value-present row)) (nil? (:value row))
                 (nil? (:ref-fn-id row)) (apply = (map #(dissoc % :scope-path :id) copies))))
    {:move [row (assoc row :scope-path via)] :drop others}))


(defn- proposal
  [idx graph uses owner]
  (let [[state-count defaults-count supplied] (operations owner)
        ms (get-in idx [:members (get-in idx [:fns owner :input-type-fn-id])])
        pos (inc (apply max (map :position ms)))
        state (argument idx graph uses owner :input pos state-count)
        fallback (argument idx graph uses owner :default (inc pos) defaults-count)
        addresses (set (map (juxt :scope-path :target-path) (:rows fallback)))
        mounted (for [r (vals (:by-id idx))
                      [n edge] (map-indexed vector (:scope-path r))
                      :when (= owner (get-in idx [:by-id edge :ref-fn-id]))]
                  (do (prove! (addresses [(subvec (:scope-path r) (inc n)) (:target-path r)]))
                      [[(:fn-id r) (subvec (:scope-path r) 0 (inc n))] (dissoc r :author-id :author-label)]))
        groups (reduce (fn [m [k v]] (update m k (fnil conj []) v)) {} mounted)]
    (prove! (and (= supplied (count mounted)) (empty? (get-in graph [:children-by-fn owner]))
                 (= {:names [:input :default] :accepted #{:input :default}} (surface/surface-names owner graph))))
    {:changes [state fallback] :callers (set (map first (keys groups)))
     :moves (mapv move-default (sort-by key groups))}))


(defn replay
  [source plan history original trusted]
  (mounted/replay source plan history original trusted
                  {:operations operations :labels [:input :default] :version-kind :install-step-version
                   :observe-at (fn [idx graph uses archived _]
                                 (archived #(mapv (partial proposal idx graph uses) (keys operations))))}))
