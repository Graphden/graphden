(ns graphden.input.offline-form-captures
  "Recover archived form readers of stored list operands and their scoped defaults."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(defn- supplied-profiles
  [entries markers fields]
  (map (fn [args] [args (surface/translate-arguments entries args)])
       (reduce (fn [profiles field]
                 (mapcat #(vector % (assoc % field nil) (assoc % field (markers field))) profiles))
               [{}] fields)))


(defn- disjoint-names?
  [entries fields]
  (let [paths (mapcat #(keys (surface/translate-arguments entries {% true})) fields)]
    (= (count paths) (count (set paths)))))


(defn- read-mode
  [graph owner writer entries markers profiles {:keys [name uses] :as reader}]
  (let [field-keys (keys (surface/translate-arguments entries {name (markers name)}))
        writer-origin? (fn [[_ args]] (routes/archived-reference-read? graph owner args [] writer reader))]
    (cond
      (every? writer-origin? profiles) :projection
      (and (contains? markers name)
           (every? (fn [[args translated :as profile]]
                     (if-let [value (find args name)]
                       (some #(routes/archived-supplied-read? graph owner translated % (val value) uses reader) field-keys)
                       (writer-origin? profile)))
                   profiles))
      :default)))


(defn- capture-sites
  [target graph owner writer]
  (let [trace (routes/reference-reader-index graph owner writer {})
        selected (into #{} (comp (filter #(= (:id writer) (:binding-id (key %)))) (mapcat val))
                       (:readers-by-origin trace))]
    (when (and (:complete? trace) (some :item-id selected)
               (every? #(and (seq (:uses %)) (empty? (:callbacks %))) selected))
      (let [fields (:accepted (surface/surface-names owner graph))
            entries (surface/surface-entries owner graph)]
        (when (and (<= (count fields) 4) (disjoint-names? entries fields))
          (let [markers (zipmap (sort fields) (repeatedly #(Object.)))
                profiles (vec (supplied-profiles entries markers (sort fields)))
                sites (mapv (fn [{:keys [fn-id slot-id item-id] :as reader}]
                              (let [input-type (get-in target [:fns fn-id :input-type-fn-id])]
                                (when (and (some #(= slot-id (:slot-id %)) (get-in target [:members input-type]))
                                           (if item-id (ordinary/exact-list-reader? target graph reader)
                                               (seq (routes/native-reader-slots graph reader))))
                                  (when-let [mode (read-mode graph owner writer entries markers profiles reader)]
                                    (cond-> reader (= :default mode) (assoc ::ordinary/default-source? true))))))
                            selected)]
            (when (every? some? sites) (set sites))))))))


(defn- install-verified
  [source plan base trusted claims]
  (loop [claims claims]
    (let [verified (volatile! #{})
          candidate (ordinary/install-group
                      source plan claims
                      (fn [target]
                        (vreset! verified (ordinary/verified-inherited-value-owners base claims trusted target))
                        (= (into #{} (map :owner) claims) @verified)))]
      (cond
        candidate candidate
        (seq @verified) (recur (filterv (comp @verified :owner) claims))
        :else plan))))


(defn- replay-pass
  [source plan {:keys [graph] :as history} trusted]
  (if graph
    (let [target (ordinary/index-target source plan)
          route (ids/fn-id "app.routes" :api-value-form)
          reachable (when (get-in target [:fns route])
                      (try
                        (:fns (view/collect-frozen route target))
                        (catch clojure.lang.ExceptionInfo error
                          (when-not (= "input" (some-> error ex-data :type namespace)) (throw error)))))
          unresolved (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
          form-namespace (get-in target [:fns (ids/fn-id "app.forms" :value-form) :namespace-id])
          writers (filterv #(and (unresolved (:id %)) (uuid? (:ref-fn-id %))
                                 (= form-namespace (get-in reachable [(:fn-id %) :namespace-id]))
                                 (contains? reachable (:fn-id %))) (:binding source))]
      (if (and (uuid? form-namespace) (seq writers))
        (let [trace (memoize (partial capture-sites target))
              claims (filterv some? (ordinary/inherited-capture-claims source target history trace writers))
              list-plan (install-verified source plan target trusted claims)
              list-target (ordinary/index-target source list-plan)
              remaining (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions list-plan))
              callback-claims (filterv some? (ordinary/inherited-unary-capture-claims
                                               source list-target history (filterv (comp remaining :id) writers)))]
          (install-verified source list-plan list-target trusted callback-claims))
        plan))
    plan))


(defn replay
  "Restore proven list and unary callback captures in the mounted value form.
   A site that accepts a supplied value keeps its original deferred default.
   Each productive pass clears unresolved writers and can expose the next
   independent group to the usual type checker."
  [source plan history trusted]
  (loop [current plan]
    (let [candidate (replay-pass source current history trusted)]
      (if (= current candidate) current (recur candidate)))))
