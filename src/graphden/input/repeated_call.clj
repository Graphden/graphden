(ns graphden.input.repeated-call
  "Recognize repeated calls to the same checked database program with identical inputs."
  (:require
    [graphden.input.callback-map :as callback]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.scoped-program-memo :as scoped]))


(defn- parent
  [[owner path]]
  (when (seq path) [owner (pop path)]))


(defn- scope-chain
  [scope]
  (take-while some? (iterate parent scope)))


(defn- database-read?
  [{:keys [root-entry]}]
  (and (= #{:db} (:effects root-entry)) (true? (:share-read? root-entry))))


(defn- shareable?
  [{:keys [root-entry effects] :as scope}]
  (and (or (= #{} (:effects root-entry)) (database-read? scope))
       (every? #{:db} effects)))


(defn- database-programs
  [scopes]
  (into #{} (comp (filter (comp database-read? val))
                  (mapcat (comp scope-chain key))) scopes))


(defn- once-per-input?
  "An operation may opt into shared evaluation inside one invocation.
   Unlike a read, it never makes its enclosing program shareable."
  [{:keys [root-entry]}]
  (and (= #{:db} (:effects root-entry)) (true? (:once-per-input? root-entry))))


(defn- candidate-groups
  [{:keys [frame-layouts scopes expressions]}]
  (let [db (database-programs scopes)
        invoked (into #{} (keep #(when (= :invoke (:op %)) (:scope %))) (vals expressions))]
    (->> (for [[frame layout] frame-layouts
               scope (:scopes layout)
               :when (and (invoked scope) (or (db scope) (once-per-input? (scopes scope))))]
           [scope frame])
         (group-by #(get-in scopes [(first %) :target-id]))
         (keep (fn [[target uses]]
                 (when (and target (next uses)) uses))))))


(defn- comparison-index
  "Index the address tables once per plan. Each candidate compares only
   its subtree, including checks whose addresses have no expression."
  [plan]
  (into {}
        (keep (fn [table]
                (when-let [entries (seq (get plan table))]
                  [table (group-by (comp first key) entries)])))
        [:closures :value-obligations :container-obligations :whole-record-inputs :host-input-domains]))


(defn- program-index
  [plan roots]
  (let [by-scope (group-by (comp first key) (:expressions plan))
        creators (into {} (map (fn [[scope entries]] [scope (mapv key entries)]))
                       (group-by (comp :scope val)
                                 (filter #(#{:invoke :closure} (:op (val %))) (:expressions plan))))
        children (reduce (fn [m scope]
                           (reduce #(update %1 %2 (fnil conj []) scope) m (filter roots (scope-chain scope))))
                         {} (keys (:scopes plan)))]
    {:by-scope by-scope :creators creators :children children :tables (comparison-index plan)}))


(defn- frame-ports
  [closures]
  (into {} (map (fn [{:keys [scope call-sites]}]
                  [scope (into {} (map (juxt :address #(select-keys % [:name :value-path]))) call-sites)]))
        (vals closures)))


(defn- projection-source
  [analysis plan start]
  (loop [address start seen #{}]
    (let [{:keys [op source enclosing-projection] :as expr} (get-in plan [:expressions address])
          {:keys [expression reference]} (get-in analysis [:scopes (second (first address)) :bindings address])]
      (if (and (= :read op) source (not (seen source))
               (every? #{:op :source :binding-id :type :enclosing-projection} (keys expr))
               (or (nil? enclosing-projection) (= enclosing-projection (first source)))
               (every? #{:any} (get-in plan [:value-obligations address]))
               (empty? (get-in plan [:container-obligations address]))
               (nil? (get-in plan [:whole-record-inputs address]))
               (nil? (get-in plan [:host-input-domains address]))
               (= [:projection source] ((juxt :mode :source) reference))
               (= {:kind :projection :scope (first source) :path (second source)} expression))
        (recur source (conj seen address))
        address))))


(defn- canonical-inputs
  "Remove transparent projection hops from comparison only. Keep the
   original expressions and every read check in the executable program."
  [analysis plan nodes scopes]
  (let [outside? #(and % (not (contains? scopes (first %))))]
    (update-vals nodes
                 (fn [{:keys [source op] :as expr}]
                   (if (and (= :read op) (outside? source))
                     (-> expr
                         (assoc :source (projection-source analysis plan source))
                         (dissoc :enclosing-projection))
                     expr)))))


(defn- external-inputs
  [nodes scopes]
  (into #{} (comp (mapcat (juxt :source :default-source)) (filter some?)
                  (remove #(contains? scopes (first %)))) (vals nodes)))


(defn- optional-inputs
  [analysis nodes]
  (into {} (filter (fn [[_ {:keys [address kind required]}]]
                     (and (= :input-field kind) (false? required)
                          (= {:op :supplied :type :any} (nodes address)))))
        (get-in analysis [:public-input :routes])))


(defn- forwarded-nil?
  "Follow only unmodified, unconstrained reads of a literal nil.
   A presence check, resolver or nontrivial obligation stops the proof."
  [{:keys [expressions scopes] :as plan} start]
  (loop [[scope :as address] start seen #{}]
    (when (and (not (seen address))
               (= #{} (get-in scopes [scope :root-entry :effects]))
               (every? #{:any} (get-in plan [:value-obligations address]))
               (not-any? #(contains? (get plan %) address)
                         [:container-obligations :whole-record-inputs :host-input-domains :closures]))
      (let [{:keys [source] :as expr} (expressions address)]
        (or (= {:op :literal :type :any :value nil} expr)
            (when (and source (= {:op :read :type :any :source source} expr))
              (recur source (conj seen address))))))))


(defn- local-tables
  [plan tables local]
  (reduce-kv (fn [result table scopes]
               (assoc result table (into {} (mapcat scopes) local)))
             plan tables))


(defn- comparison-plan
  [plan nodes tables local]
  (let [constants (into #{} (keep (fn [[address expr]]
                                    (when (and (#{:read :literal} (:op expr)) (= :any (:type expr))
                                               (forwarded-nil? plan address))
                                      address))) nodes)]
    ;; The nil proof above still sees the complete graph, including external reads.
    (cond-> (assoc (local-tables plan tables local) :expressions nodes)
      (seq constants)
      (-> (update :expressions merge (zipmap constants (repeat {:op :literal :type :any :value nil})))
          (update :value-obligations #(apply dissoc % constants))))))


(defn- captured-inputs
  "Only closed expressions may outlive a callback iteration. Each external
   read must resolve to the very same cell in the enclosing invocation."
  [nodes external]
  (when (and (seq external)
             (every? (fn [{:keys [op fields] :as node}]
                       (and (#{:literal :record :invoke :read} op)
                            (not-any? #(contains? node %) [:presence-source :default-source :lexical-value-owner])
                            (or (not= op :record) (every? #(contains? nodes (second %)) fields))))
                     (vals nodes)))
    external))


(defn- checked
  [analysis plan {:keys [children by-scope creators tables]} inputs root]
  (let [local (children root)
        scopes (select-keys (:scopes plan) local)
        once? (once-per-input? (scopes root))]
    (when (every? shareable? (vals (if once? (dissoc scopes root) scopes)))
      (let [comparison (comparison-plan plan (into {} (mapcat by-scope) local) tables local)
            nodes (canonical-inputs analysis plan (:expressions comparison) scopes)
            closed (into #{} (comp (keep (:closures plan {})) (mapcat :call-sites) (map :address)) (keys nodes))
            supplied (into [] (comp (filter #(= :supplied (:op (val %)))) (map key) (remove closed)) nodes)
            external (external-inputs nodes scopes)
            optional (when-not (every? inputs supplied) (optional-inputs analysis nodes))
            omitted (set (map :address (vals optional)))
            verified (if (seq optional) (update-in analysis [:public-input :routes] #(apply dissoc % (keys optional))) analysis)]
        (when (and (or (seq external) (some inputs supplied)) (every? #(or (inputs %) (omitted %)) supplied))
          (when-let [program (scoped/program verified (assoc comparison :scopes scopes :expressions nodes)
                                             root external creators (constantly true))]
            {:code [program (into {} (map (fn [[[_ path] fields :as address]]
                                            [[(subvec path (count (second root))) fields] (inputs address)])) supplied)]
             :captures (when-not once? (captured-inputs nodes external))
             :omitted omitted}))))))


(defn- add-group
  [result matches]
  (if (next matches)
    (let [group {:token (Object.)
                 :captures (vec (:captures (first matches)))
                 :omitted (into #{} (mapcat :omitted) matches)}]
      (into result (map #(vector (:scope %) group)) matches))
    result))


(defn groups
  "Parameter reads belong to one callback frame. Programs that depend
   exclusively on enclosing cells can share across iterations of a callback."
  [plan analysis]
  (when-let [candidates (seq (candidate-groups plan))]
    (let [index (program-index plan (into #{} (comp cat (map first)) candidates))
          ports (frame-ports (:closures plan))
          check (fn [[scope frame]]
                  (when-let [p (checked analysis plan index (get ports frame {}) scope)]
                    (assoc p :scope scope :frame (when-not (:captures p) frame))))]
      (reduce (fn [result calls]
                (reduce add-group result (vals (group-by (juxt :frame :captures :code) (keep check calls)))))
              {} candidates))))


(defn- selector-input?
  [analysis {:keys [scopes expressions]} external {:keys [op lexical-value-owner target-id scope]}]
  (when (and (= :invoke op) lexical-value-owner (= callback/selector-id target-id)
             (domain/native? analysis scopes scope target-id
                             {:envelope :any :preferred :any :secondary :any :fallback :any} :any #{}))
    (let [argument #(expressions [scope (get-in scopes [scope :argument-paths %])])
          envelope (argument :envelope)
          carrier (:source envelope)]
      (and (= :read (:op envelope)) (external carrier) (= lexical-value-owner (first carrier))
           (every? #(= :literal (:op (argument %))) [:preferred :secondary :fallback])
           (nil? (:value (argument :fallback)))))))


(defn- guard-program
  [analysis plan {:keys [children by-scope creators tables]} root]
  (let [local (children root)
        scopes (select-keys (:scopes plan) local)
        nodes (canonical-inputs analysis plan (into {} (mapcat by-scope) local) scopes)
        external (external-inputs nodes scopes)]
    (when (and (seq external) (get scopes root)
               (every? shareable? (vals scopes))
               (not-any? #(or (= :supplied (:op %)) (:resolver-call? %)) (vals nodes)))
      (let [relative (update-vals nodes #(if (selector-input? analysis plan external %)
                                           (dissoc % :lexical-value-owner) %))]
        (when-let [program (scoped/program analysis (assoc (local-tables plan tables local) :scopes scopes :expressions relative)
                                           root external creators (constantly true))]
          [(:target-id (scopes root)) external program])))))


(defn guarded-groups
  "A guard may narrow a later read only when both execute the same checked
   program on the same captured cells."
  [plan analysis reads]
  (when (seq reads)
    (let [roots (into #{} (mapcat second) reads)
          index (program-index plan roots)
          guard-code (memoize (partial guard-program analysis plan index))
          verify (fn [address [test selected]]
                   (let [a (guard-code test)]
                     (when-not (and a (= a (guard-code selected)))
                       (throw (ex-info "Guard and selected input differ"
                                       {:type :input/compile-rejected :address address
                                        :code :guarded-branch-sharing-required})))
                     a))
          by-program (group-by (fn [[address pair]] (verify address pair)) reads)]
      (into {} (mapcat (fn [[[_ captures] pairs]]
                         (let [key {:token (Object.) :captures (vec captures)}]
                           (for [address (mapcat second pairs)] [address key]))))
            by-program))))
