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


(defn- relay-entry
  [target graph {:keys [fn-id slot-id uses item-id]} depth]
  (let [prefix (subvec uses 0 depth)
        suffix (subvec uses depth)
        callee (get-in target [:by-id (peek prefix) :ref-fn-id])
        input-type (get-in target [:fns callee :input-type-fn-id])
        [member & duplicate] (filter #(= slot-id (:slot-id %)) (get-in target [:members input-type]))
        [relay & others] (filter #(= ["projection" [] [slot-id]]
                                     ((juxt :expression-kind :projection-scope-path :projection-path) %))
                                 (get-in target [:bindings callee]))
        field (some-> (get-in target [:fields slot-id :name]) keyword)]
    (when (and member (empty? duplicate) (nil? (:input-default member)) relay (empty? others) field
               (= [suffix [slot-id] false] (mapv relay [:scope-path :target-path :value-present]))
               (not-any? some? (map relay [:type-override-fn-id :resolver-fn-id :required :terminal])))
      (let [{:keys [accepted]} (surface/surface-names callee graph)
            entries (surface/surface-entries callee graph)
            observed (when (disjoint-names? entries accepted)
                       (:readers (routes/supplied-reader-ownership graph callee field)))]
        (when (= #{[fn-id slot-id suffix [] item-id]}
                 (into #{} (map (juxt :fn-id :slot-id :uses :callbacks :item-id)) observed))
          [callee prefix])))))


(defn- capture-destination
  [target graph {:keys [uses] :as reader}]
  (if-let [[callee prefix] (when-not (::ordinary/default-source? reader)
                             (some (partial relay-entry target graph reader) (reverse (range 1 (count uses)))))]
    (assoc reader :fn-id callee :uses prefix)
    reader))


(defn- original-readers
  [writer trace]
  (when (:complete? trace)
    (into #{} (comp (filter #(= (:id writer) (:binding-id (key %)))) (mapcat val)) (:readers-by-origin trace))))


(defn- proven-reader?
  [target approved? graph {:keys [fn-id slot-id uses item-id] :as reader}]
  (let [input-type (get-in target [:fns fn-id :input-type-fn-id])]
    (and (seq uses) (approved? graph reader)
         (some #(= slot-id (:slot-id %)) (get-in target [:members input-type]))
         (if item-id (ordinary/exact-list-reader? target graph reader)
             (seq (routes/native-reader-slots graph reader))))))


(defn- public-arguments
  [graph owner]
  (let [fields (sort (:accepted (surface/surface-names owner graph)))
        entries (surface/surface-entries owner graph)]
    (when (and (<= (count fields) 4) (disjoint-names? entries fields))
      (let [markers (zipmap fields (repeatedly #(Object.)))]
        {:entries entries :markers markers :profiles (vec (supplied-profiles entries markers fields))}))))


(defn- reference-sites
  [target approved? destination graph owner writer]
  (let [selected (original-readers writer (routes/reference-reader-index graph owner writer {}))]
    (when (and (some :item-id selected) (every? (partial proven-reader? target approved? graph) selected))
      (when-let [{:keys [entries markers profiles]} (public-arguments graph owner)]
        (let [sites (mapv (fn [reader]
                            (when-let [mode (read-mode graph owner writer entries markers profiles reader)]
                              (cond-> reader (= :default mode) (assoc ::ordinary/default-source? true))))
                          selected)]
          (when (every? some? sites) (into #{} (map (partial destination graph)) sites)))))))


(defn- literal-sites
  [target approved? destination graph owner writer]
  (let [selected #(original-readers writer (routes/literal-reader-index graph owner writer %))
        missing (selected {})]
    (when (and (seq missing) (every? (partial proven-reader? target approved? graph) missing))
      (when-let [{:keys [profiles]} (public-arguments graph owner)]
        (when (every? #(= missing (selected (second %))) profiles)
          (into #{} (map (partial destination graph)) missing))))))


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


(defn- replay-literals
  [source plan history trusted approved? writers]
  (if (seq writers)
    (let [target (ordinary/index-target source plan)
          destination (memoize (partial capture-destination target))
          trace (memoize (partial literal-sites target approved? destination))
          claims (filterv some? (ordinary/inherited-capture-claims source target history trace writers))]
      (install-verified source plan target trusted claims))
    plan))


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
          writers (filterv #(and (unresolved (:id %)) (or (uuid? (:ref-fn-id %)) (true? (:value-present %)))
                                 (= form-namespace (get-in reachable [(:fn-id %) :namespace-id]))
                                 (contains? reachable (:fn-id %))) (:binding source))]
      (if (and (uuid? form-namespace) (seq writers))
        (let [approved? (ordinary/unary-capture-reader)
              references (filterv (comp uuid? :ref-fn-id) writers)
              destination (memoize (partial capture-destination target))
              trace (memoize (partial reference-sites target approved? destination))
              claims (filterv some? (ordinary/inherited-capture-claims source target history trace references))
              list-plan (install-verified source plan target trusted claims)
              list-target (ordinary/index-target source list-plan)
              remaining (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions list-plan))
              callback-claims (filterv some? (ordinary/inherited-unary-capture-claims
                                               source list-target history (filterv (comp remaining :id) references)
                                               approved? (memoize (partial capture-destination list-target))))
              callback-plan (install-verified source list-plan list-target trusted callback-claims)]
          (replay-literals source callback-plan history trusted approved? (filterv (comp true? :value-present) writers)))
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
