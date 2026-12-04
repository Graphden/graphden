(ns graphden.input.source-reader-writers
  "Recover the physical values that statically linked callers can supply to legacy readers."
  (:require
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.renames :as renames]
    [graphden.executor.compile.surface :as surface]
    [graphden.executor.registry.core :as registry]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.source-record-writer :as record-writer]
    [graphden.packages.records.ids :as ids]
    [graphden.types.check.literals :as literals]))


(defn incoming-uses
  [{:keys [children-by-fn binding-by-fn-slot items-by-binding]}]
  (let [rows (vals binding-by-fn-slot)
        by-binding (into {} (map (juxt :id identity)) rows)]
    (group-by :target
              (concat (for [[p children] children-by-fn c children] {:target p :owner c :kind :parent})
                      (for [row rows k [:ref-fn-id :resolver-fn-id] :when (uuid? (k row))]
                        {:target (k row) :owner (:fn-id row) :kind k :row row})
                      (for [[b items] items-by-binding item items :when (:ref-fn-id item)]
                        {:target (:ref-fn-id item) :owner (:fn-id (by-binding b)) :kind :list :binding-id b :row item})))))


(defn- environment-writes
  [graph owner field targets]
  (let [native (bindings/collect-bindings owner graph)
        owned (lookups/fn-owned-slot-ids owner graph)]
    (keep (fn [writer]
            (let [routes (set (lookups/env-binding-route-ids owner writer native owned graph))]
              (when (or (= field (:env-name writer)) (some targets routes))
                (assoc writer :routes routes))))
          (bindings/collect-env-bindings owner graph))))


(defn- direct-native?
  [graph roots target field slot targets]
  (let [{:keys [name args] module-ns :namespace :as native} (get roots target)
        row (get-in graph [:fn-map target])
        slots (set (map :slot-id (get-in graph [:fn-slots-by-fn target])))]
    (and (uuid? target) (= target (:id row) (:fn-id native))
         (string? module-ns) (simple-keyword? name)
         (= target (ids/fn-id module-ns name)) (= [(clojure.core/name name) module-ns] [(:name row) (:namespace-id row)])
         (empty? (:parent-ids row)) (nil? (:base-fn-id row)) (nil? (:element-fn-id row))
         (empty? (get-in graph [:bindings-by-fn target]))
         (some? (:return native)) (uuid? (:type-fn-id slot)) (= (:type-fn-id slot) (:return-type-fn-id row))
         (map? args) (not (contains? args field)) (not-any? targets slots)
         (= slots (set (map #(ids/slot-id target %) (keys args))))
         (every? (fn [[k t]]
                   (and (contains? #{:int :text :bool :jsonb} t)
                        (= (ids/primitive-fn-id t) (get-in graph [:slot-map (ids/slot-id target k) :type-fn-id]))))
                 args))))


(defn- scalar-literal?
  [graph owner field slot writer row]
  (let [value (:value writer)
        type (when-not (coll? value) (literals/classify-literal value))
        type-id (:type-fn-id slot)]
    (and (= {:kind :value :env-name field :slot-id (:id slot) :value value} (dissoc writer :routes))
         (= [owner (:id slot) (ids/binding-id owner (:id slot))] ((juxt :fn-id :slot-id :id) row))
         (true? (:value-present row)) (= value (:value row))
         (not-any? some? ((juxt :ref-fn-id :resolver-fn-id :type-override-fn-id :list-append :list-closed) row))
         (or (and (contains? #{:text :int :bool :keyword} type) (= type-id (ids/primitive-fn-id type)))
             (and (contains? #{:null :text} type) (= type-id (ids/fn-id "core.refinements" :nullable-text))
                  (= [type-id [:union :null :text] [] nil nil nil]
                     ((juxt :id :constraint :parent-ids :return-type-fn-id :base-fn-id :element-fn-id)
                      (get-in graph [:fn-map type-id]))))))))


(defn- immediate-writer
  [graph roots parent field {:keys [id source-slot-id] :as slot} targets {:keys [kind owner]}]
  (when (and (= :parent kind) (= [parent] (get-in graph [:fn-map owner :parent-ids])))
    (let [[writer & others] (environment-writes graph owner field targets)
          bound (get-in graph [:binding-by-fn-slot [owner id]])]
      (when (and writer (empty? others) (= field (:env-name writer)) (= id (:slot-id writer))
                 (= #{id source-slot-id} (:routes writer))
                 (case (:kind writer)
                   :value (scalar-literal? graph owner field slot writer bound)
                   :ref (and (false? (:is-fn writer)) (false? (:produces-callable? writer))
                             (= (:ref-id writer) (:ref-fn-id bound))
                             (or (direct-native? graph roots (:ref-id writer) field slot targets)
                                 (record-writer/qualified? graph roots (:ref-id writer) field slot targets)))
                   false))
        writer))))


(defn- independent-source?
  [graph owner field targets]
  (let [{:keys [accepted]} (surface/surface-names owner graph)
        entries (surface/surface-entries owner graph)]
    (and (not (contains? accepted field))
         (not-any? (fn [{:keys [slot-id ext-name source-name]}]
                     (and (targets slot-id) (or (accepted ext-name) (accepted source-name)))) entries)
         (not-any? (fn [{:keys [chain-name rename-name]}] (and (= field chain-name) (not= field rename-name)))
                   (renames/compute-rename-aliases owner graph)))))


(defn- uniform-routing?
  [routes field targets]
  (let [used (select-keys routes targets)]
    (or (empty? used) (= used (zipmap targets (repeat field))))))


(defn- uniform-callback?
  [{:keys [field targets] :as companion} parameters slots captures]
  (or (nil? companion)
      (and (uniform-routing? slots field targets)
           (uniform-routing? captures field targets)
           (or (not-any? #{field} parameters) (every? slots targets)))))


(defn- preserves-frame?
  [graph field targets companion {:keys [kind target owner row]}]
  (case kind
    (:parent :list) true
    :ref-fn-id
    (let [sid (:slot-id row)
          [reader & others] (filter #(and (= sid (:slot-id %)) (= target (:ref-id %)))
                                    (concat (bindings/collect-bindings owner graph)
                                            (bindings/collect-env-bindings owner graph)))
          translations (renames/build-ref-renames target owner graph)]
      (and (= :ref (:kind reader)) (empty? others)
           (not (contains? translations field))
           (or (nil? companion) (not (contains? translations (:field companion))))
           (or (not (:is-fn reader)) (:produces-callable? reader)
               (let [parameters (renames/hof-lambda-params target sid row owner graph)
                     slots (renames/hof-lambda-slot-routes target parameters graph)
                     captures (renames/build-hof-translation target parameters graph)]
                 (and (not-any? #{field} parameters)
                      (not-any? targets (keys slots))
                      (every? #{field} (vals (select-keys captures targets)))
                      (uniform-callback? companion parameters slots captures))))))
    false))


(defn inherited-writer?
  "Before the inheriting frame is entered, no named entry point, callback
   parameter, capture, rename or environment writer may supply the name or
   an independent reader UUID. Inheritance carries the same lexical writer.
   A scalar/list call starts another frame and may not install that writer."
  [graph incoming roots owner field slot targets]
  (let [uses (get @incoming owner)
        writers (mapv #(immediate-writer graph roots owner field slot targets %) uses)]
    (when (and (seq uses) (every? some? writers))
      (loop [pending (mapv (fn [edge writer] [(:owner edge) writer]) uses writers) seen #{}]
        (if-let [[id writer :as state] (peek pending)]
          (if (seen state)
            (recur (pop pending) seen)
            (let [edges (get @incoming id)
                  writes (environment-writes graph id field targets)]
              (when (and (get-in graph [:fn-map id])
                         (independent-source? graph id field targets)
                         (= (if writer [writer] []) writes)
                         (every? #(preserves-frame? graph field targets nil %) edges))
                (recur (into (pop pending)
                             (map (fn [{:keys [owner kind]}] [owner (when (= :parent kind) writer)])) edges)
                       (conj seen state)))))
          true)))))


(defn- uniform-input?
  [graph owner field targets]
  (let [{:keys [accepted]} (surface/surface-names owner graph)
        entries (surface/surface-entries owner graph)]
    (and (not-any? #(= field (:chain-name %)) (renames/compute-rename-aliases owner graph))
         (empty? (environment-writes graph owner field targets))
         (every? (fn [name]
                   (let [hits (select-keys (surface/translate-arguments entries {name true}) targets)]
                     (or (empty? hits) (and (= field name) (= targets (set (keys hits)))))))
                 accepted))))


(defn- closed-environment-writer?
  [graph owner field targets writer companion inherited-binding]
  (when-let [incoming (::incoming graph)]
    (loop [todo [[owner true]] seen #{}]
      (if-let [[id carries-writer? :as state] (peek todo)]
        (if (seen state) (recur (pop todo) seen)
            (let [edges (get @incoming id)
                  writes (environment-writes graph id field targets)]
              (when (and (get-in graph [:fn-map id])
                         (independent-source? graph id field targets)
                         (or (nil? companion) (uniform-input? graph id (:field companion) (:targets companion)))
                         (= (if carries-writer? [writer] []) writes)
                         (or (= id owner) (not carries-writer?)
                             (= inherited-binding (lookups/closest-binding-for-slot id (:slot-id writer) graph)))
                         (every? #(preserves-frame? graph field targets companion %) edges))
                (recur (into (pop todo)
                             (map (fn [{:keys [kind owner]}] [owner (boolean (and inherited-binding carries-writer? (= :parent kind)))]))
                             edges)
                       (conj seen state)))))
        true))))


(defn- child-writer-row
  [graph parent child slot rows]
  (let [stored (get-in graph [:binding-by-fn-slot [child slot]])
        owned (group-by :kind (filter #(or (= child (:fn-id %)) (= child (:id %))) rows))]
    (when (and stored (= [child slot (ids/binding-id child slot)] ((juxt :fn-id :slot-id :id) stored))
               (= [parent] (get-in graph [:fn-map child :parent-ids]) (:parent-ids (first (:fn owned))))
               (= [stored] (:binding owned) (get-in graph [:bindings-by-fn child]))
               (empty? (:fn-slot owned)) (empty? (get-in graph [:fn-slots-by-fn child]))
               (not-any? some? (map stored [:type-override-fn-id :resolver-fn-id :description :required :override-kind
                                            :terminal :list-append :list-closed])))
      stored)))


(defn- supplies-row?
  [row writer]
  (and (= (:slot-id row) (:slot-id writer))
       (case (:kind writer)
         :value (and (true? (:value-present row)) (nil? (:ref-fn-id row)) (= (:value writer) (:value row)))
         :ref (and (false? (:value-present row)) (uuid? (:ref-fn-id row)) (= (:ref-id writer) (:ref-fn-id row))
                   (false? (:is-fn writer)) (false? (:produces-callable? writer)))
         false)))


(defn original-occurrence
  [graph [uses fields]]
  ;; The V2 builder has its own call scope. The original sequence reads the
  ;; item's binding-list-item UUID directly in the contributing frame.
  (loop [[binding-id item-id :as path] uses result []]
    (cond
      (empty? path) [result fields]
      (some (fn [{:keys [id position ref-fn-id] :as item}]
              (and (= item-id id) (= binding-id (:binding-id item)) (uuid? ref-fn-id)
                   (= id (ids/binding-list-item-id binding-id position))))
            (get-in graph [:items-by-binding binding-id]))
      (recur (nnext path) (conj result item-id))
      :else (recur (next path) (conj result binding-id)))))


(defn- supplied-occurrences
  [graph owner field]
  (let [readers (:readers (routes/supplied-reader-ownership graph owner field))]
    (when (every? (comp empty? :callbacks) readers)
      (into #{} (map (fn [{:keys [uses slot-id]}] [uses [slot-id]])) readers))))


(defn- positional-alias-use?
  [graph child exposed slots {:keys [kind owner row]}]
  (let [{:keys [slot-id ref-fn-id]} row
        [edge & more] (filter #(= slot-id (:slot-id %)) (bindings/collect-bindings owner graph))]
    (and (= :ref-fn-id kind) (= child ref-fn-id (:ref-id edge))
         (= row (lookups/closest-binding-for-slot owner slot-id graph))
         (empty? more) (:is-fn edge) (not (:produces-callable? edge))
         (let [parameters (renames/hof-lambda-params child slot-id row owner graph)
               positional (renames/hof-lambda-slot-routes child parameters graph)]
           (and (= [exposed] parameters)
                (every? #(= exposed (get positional %)) slots))))))


(defn- caller-keeps-ambient?
  [graph incoming initial field targets]
  (loop [todo (vec initial) seen #{}]
    (if-let [owner (peek todo)]
      (if (seen owner)
        (recur (pop todo) seen)
        (let [parents (get incoming owner)]
          (when (and (get-in graph [:fn-map owner])
                     (uniform-input? graph owner field targets)
                     (every? #(preserves-frame? graph field targets nil %) parents))
            (recur (into (pop todo) (map :owner) parents) (conj seen owner)))))
      true)))


(defn split-alias-occurrences
  "Prove the two precedence groups at named and positional boundaries. Each
   group is identified by its complete original use path and physical reader.
   Incoming callers can propagate the ambient name only as one uniform value."
  [graph parent child supplied ambient occurrences]
  (when-let [observed (routes/competing-input-readers graph child supplied ambient)]
    (let [addresses (fn [rs]
                      (when (every? (comp empty? :callbacks) rs)
                        (into #{} (map (fn [{:keys [uses slot-id]}] [uses [slot-id]])) rs)))
          expected (into #{} (map (partial original-occurrence graph)) occurrences)
          uses (get @(::incoming graph) child)
          preferred (addresses (get-in observed [:both supplied]))
          fallback (addresses (get-in observed [:both ambient]))
          slots (set (map (comp first second) preferred))
          others (set (map (comp first second) fallback))
          ambient-only (addresses (get-in observed [:single ambient]))]
      (when (and (seq expected) (= (count expected) (count occurrences))
                 (= expected (addresses (get-in observed [:single supplied]))
                    (supplied-occurrences graph parent ambient))
                 (or (= expected ambient-only)
                     (and (= fallback ambient-only)
                          (every? (or (addresses (:ambient-alone-nil observed)) #{}) preferred)))
                 (every? (or (addresses (:absent observed)) #{}) expected)
                 (seq preferred) (seq fallback)
                 (not-any? fallback preferred) (not-any? others slots)
                 (= expected (into preferred fallback))
                 (seq uses)
                 (every? (fn [{:keys [kind owner row target]}]
                           (let [slot (:slot-id row)
                                 [reader & more] (filter #(= slot (:slot-id %)) (bindings/collect-bindings owner graph))]
                             (and (= :ref-fn-id kind) (= child target (:ref-id reader) (:ref-fn-id row))
                                  (= row (lookups/closest-binding-for-slot owner slot graph))
                                  (empty? more) (:is-fn reader) (not (:produces-callable? reader))
                                  (let [parameters (renames/hof-lambda-params child slot row owner graph)
                                        positional (renames/hof-lambda-slot-routes child parameters graph)
                                        captured (renames/build-hof-translation child parameters graph)
                                        env {ambient (Object.)}
                                        replay (routes/callback-readers graph owner reader env)]
                                    (and (= [supplied] parameters)
                                         (= (zipmap slots (repeat supplied)) (select-keys positional (into slots others)))
                                         (= (zipmap others (repeat ambient)) (select-keys captured others))
                                         (= expected (addresses (:positional (routes/callback-readers graph owner reader {}))))
                                         (= preferred (addresses (:positional replay))) (= fallback (addresses (:ambient replay)))))))) uses)
                 (caller-keeps-ambient? graph @(::incoming graph) (map :owner uses) ambient others))
        {:preferred preferred :ambient-fallback? (= expected ambient-only)}))))


(defn inherited-alias?
  "Verify that a leaf child's original public rename feeds every exact use
   of its parent's declared field. Any incoming callback must overwrite every
   physical reader with its positional argument before the body runs."
  [graph roots parent child field exposed source occurrences rows]
  (let [parent-slot (ids/slot-id parent field)
        alias-id (ids/slot-id child exposed)
        alias-row (get-in graph [:slot-map alias-id])
        member (get-in graph [:fn-slots-by-fn child])
        binding (get-in graph [:binding-by-fn-slot [child parent-slot]])
        expected (into #{} (map #(original-occurrence graph %)) occurrences)]
    (when (and (seq occurrences) (simple-keyword? exposed) (not= field exposed)
               (::incoming graph) (= (count occurrences) (count expected))
               (= [parent] (get-in graph [:fn-map child :parent-ids]))
               (= source (get-in graph [:slot-map parent-slot :source-slot-id]))
               (some #(= [source] (second %)) occurrences)
               (= [alias-id (name exposed) parent-slot] ((juxt :id :name :source-slot-id) alias-row))
               (= [alias-row] (filter #(and (= :slot (:kind %)) (= alias-id (:id %))) rows))
               (= [alias-id] (map :slot-id member))
               (= (ids/fn-slot-id child alias-id) (:id (first member)))
               (= [binding] (filter #(= :binding (:kind %)) rows))
               (= (ids/binding-id child parent-slot) (:id binding))
               (false? (:value-present binding))
               (not-any? some? (map binding [:ref-fn-id :resolver-fn-id :type-override-fn-id
                                             :required :description :list-closed :list-append :terminal])))
      (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
                registry/*per-org-rich-override* (atom {})]
        (and (= expected (supplied-occurrences graph parent field)
                (supplied-occurrences graph child exposed))
             (every? (partial positional-alias-use? graph child exposed (set (map (comp first second) expected)))
                     (get @(::incoming graph) child))
             (every? (fn [key]
                       (or (= exposed key)
                           (when-let [other (supplied-occurrences graph child key)]
                             (not-any? expected other))))
                     (:accepted (surface/surface-names child graph))))))))


(defn closed-parent-writer?
  "Compare a verified parent's projection targets with every original physical reader.
   An immediate child may supply their value when its incoming frames cannot shadow
   any reader UUID that falls outside the lexical writer's own route."
  [graph roots parent child field links targets rows]
  (let [slot (ids/slot-id parent field)
        stored (get links slot)
        parent-links (into {} (keep (fn [{:keys [slot-id]}]
                                      (when-let [src (get-in graph [:slot-map slot-id :source-slot-id])]
                                        [slot-id src]))) (get-in graph [:fn-slots-by-fn parent]))]
    (when (and (uuid? stored) (contains? targets stored) (= links parent-links))
      (when-let [row (child-writer-row graph parent child slot rows)]
        (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
                  registry/*per-org-rich-override* (atom {})]
          (let [[writer & others] (bindings/collect-env-bindings child graph)
                public (surface/surface-entries parent graph)
                readers (into #{} (comp (filter #(= field (:ext-name %))) (map :slot-id)) public)
                routes (when writer (set (lookups/env-binding-route-ids child writer (bindings/collect-bindings child graph)
                                                                        (lookups/fn-owned-slot-ids child graph) graph)))]
            (and (= targets readers) (empty? others) (= field (:env-name writer)) (supplies-row? row writer)
                 (= #{slot stored} routes)
                 (closed-environment-writer? graph child field (into readers routes) (assoc writer :routes routes) nil row))))))))


(defn- parent-cell-replayed?
  [graph index parent child {:keys [links readers occurrences]} row]
  (let [slot (:slot-id row)
        field (keyword (get-in graph [:slot-map slot :name]))
        targets (get readers slot)
        expected (into #{} (map (partial original-occurrence graph)) (get occurrences slot))
        [writer & others] (environment-writes graph child field targets)
        [origin & more] (filter #(and (= child (:fn-id %)) (= [] (:uses %) (:callbacks %))
                                      (= (:id row) (:binding-id %))) (keys (:initializers index)))
        observed (get-in index [:readers-by-origin origin])
        actual (into #{} (map (fn [{:keys [uses slot-id]}] [uses [slot-id]])) observed)
        writer-id (:id row)]
    (and (= slot (ids/slot-id parent field))
         (uuid? (get links slot)) (contains? targets (get links slot))
         (= writer-id (ids/binding-id child slot))
         (not-any? some? (map row [:type-override-fn-id :resolver-fn-id :description :required :override-kind
                                   :terminal :list-append :list-closed]))
         (= field (:env-name writer)) (empty? others) (supplies-row? row writer)
         (= :writer (:kind origin)) (= slot (:slot-id origin)) (empty? more)
         (= #{row} (into #{} (map :binding) (get-in index [:initializers origin])))
         (seq expected) (= (count expected) (count (get occurrences slot)) (count observed))
         (= targets (into #{} (map (comp first second)) expected)) (= expected actual)
         (every? (comp empty? :callbacks) observed)
         ;; A ref initializer may compute from its own graph. Reading a
         ;; captured outer cell needs an independent producer-input proof.
         (or (true? (:value-present row))
             (and (= [{:fn-id (:ref-fn-id row) :uses [writer-id] :callbacks []}]
                     (map :frame (get-in index [:invocations origin])))
                  (every? (fn [{:keys [reader origin]}]
                            (or (not= writer-id (first (:uses reader)))
                                (and (= :writer (:kind origin)) (= writer-id (first (:uses origin))))))
                          (:reads index))))
         (closed-environment-writer? graph child field (into targets (:routes writer)) writer nil row))))


(defn parent-replay-verifier
  "Prove independent writes to inherited forwarding cells against all original
   reader occurrences and incoming frames. The ordinary source lowerer emits
   the child's value/ref bindings at the original parent ports."
  [graph roots]
  (let [indexes (memoize (partial routes/origin-cell-index graph))]
    (fn [parent child {:keys [links] :as proof} rows]
      (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
                registry/*per-org-rich-override* (atom {})]
        (let [grouped (group-by :kind rows)
              writes (get-in graph [:bindings-by-fn child])
              parent-links (into {} (keep (fn [{:keys [slot-id]}]
                                            (when-let [source (get-in graph [:slot-map slot-id :source-slot-id])]
                                              [slot-id source]))) (get-in graph [:fn-slots-by-fn parent]))]
          (and (= [parent] (get-in graph [:fn-map child :parent-ids]))
               (= [(get-in graph [:fn-map child])] (:fn grouped))
               (every? #{:fn :binding} (keys grouped))
               (empty? (get-in graph [:fn-slots-by-fn child]))
               (< 1 (count writes)) (= (frequencies writes) (frequencies (:binding grouped)))
               (= links parent-links)
               (= (bindings/collect-bindings parent graph) (bindings/collect-bindings child graph))
               (let [index (indexes child)]
                 (and (:complete? index) (every? (partial parent-cell-replayed? graph index parent child proof) writes)))))))))


(defn closed-value-writer?
  "Prove that neither the public surface nor any original incoming frame can
   supply a competing value for this environment writer's physical readers."
  [graph owner field writer readers]
  (let [native (bindings/collect-bindings owner graph)
        owned (lookups/fn-owned-slot-ids owner graph)
        routes (set (lookups/env-binding-route-ids owner writer native owned graph))
        binding (get-in graph [:binding-by-fn-slot [owner (:slot-id writer)]])]
    (and (= field (:env-name writer)) (some? binding)
         (contains? readers (:slot-id writer)) (supplies-row? binding writer)
         (closed-environment-writer? graph owner field (into readers routes) (assoc writer :routes routes) nil binding))))


(defn closed-reference?
  "Match a closed original environment writer whose value comes from a reference."
  [graph owner field writer readers]
  (and (= :ref (:kind writer)) (closed-value-writer? graph owner field writer readers)))


(defn closed-literal?
  "Check all original incoming frames of an exact lexical literal writer.
   Its other physical readers must enter unbound. Each named/positional
   route of the companion field must supply the same value to all readers."
  [graph {:keys [owner-id field written prefer-incoming value write-mask slot-id]} companion]
  (when (and (seq written) (seq prefer-incoming) (seq (:targets companion)))
    (closed-environment-writer? graph owner-id field (set (concat written prefer-incoming))
                                {:kind :value :env-name field :value value :slot-id slot-id :routes write-mask}
                                companion nil)))


(defn separate-writer-occurrences
  "Return the exact original reads of a referenced writer whose physical slot
   only routes the cell. Prove the stored row and all incoming frames."
  [graph owner writer]
  (let [slot (:slot-id writer)
        field (:env-name writer)
        row (get-in graph [:binding-by-fn-slot [owner slot]])]
    (when (and (::incoming graph) (= :ref (:kind writer))
               (= [owner slot (ids/binding-id owner slot)] ((juxt :fn-id :slot-id :id) row))
               (= row (lookups/closest-binding-for-slot owner slot graph)) (supplies-row? row writer))
      (let [{:keys [readers all-reader-ids]}
            (try (routes/reader-ownership graph owner writer)
                 (catch clojure.lang.ExceptionInfo error
                   (when-not (#{::routes/unsupported :compile/ambiguous-lambda-params} (:type (ex-data error)))
                     (throw error))
                   nil))
            physical (set (lookups/env-binding-route-ids owner writer (bindings/collect-bindings owner graph)
                                                         (lookups/fn-owned-slot-ids owner graph) graph))
            read-ids (into #{} (map :slot-id) readers)]
        (when (and (contains? physical slot) (seq readers) (not (contains? read-ids slot))
                   (every? #(= field (:name %)) readers)
                   (not-any? all-reader-ids (remove read-ids physical))
                   (closed-environment-writer? graph owner field read-ids (assoc writer :routes physical) nil row))
          readers)))))


(defn closed-routed-writer?
  "A proved runtime read set may omit unused carrier aliases. A collision on
   such an alias cannot join distinct readers; every actual selected reader
   still needs the original closed incoming-frame proof."
  [graph owner field writer readers all-reader-ids]
  (let [native (bindings/collect-bindings owner graph)
        routes (set (lookups/env-binding-route-ids owner writer native (lookups/fn-owned-slot-ids owner graph) graph))
        binding (get-in graph [:binding-by-fn-slot [owner (:slot-id writer)]])
        carriers (remove readers routes)]
    (and (seq readers) (contains? readers (:slot-id writer))
         (= field (:env-name writer)) (supplies-row? binding writer)
         (not-any? all-reader-ids carriers)
         (closed-environment-writer? graph owner field readers (assoc writer :routes routes) nil binding))))
