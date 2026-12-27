(ns graphden.input.legacy-use
  "Resolve offline lexical binding rows with the existing executor selectors."
  (:require
    [graphden.executor.compile.bindings :as legacy]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.renames :as renames]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.rows :as rows]
    [graphden.input.source-reader-writers :as writers]
    [graphden.packages.records.ids :as ids]))


(defn- plain-origin?
  [{:keys [kind value ref-id]} origin]
  (and origin
       (not-any? origin [:type-override-fn-id :required :terminal :resolver-fn-id
                         :list-append :list-closed :override-kind :description])
       (case kind
         :ref (and (not (:value-present origin)) (= ref-id (:ref-fn-id origin)))
         :value (and (true? (:value-present origin)) (= value (:value origin))
                     (nil? (:ref-fn-id origin)))
         false)))


(defn- coalesce-default?
  "Match a fallback whose stored slot belongs to an already bound lookup.
   The legacy environment also routed it to coalesce's free default slot."
  [graph owner writer reader arguments]
  (let [base (ids/fn-id "core.logic" :coalesce)
        [value & other] (remove #{reader} arguments)
        target (:ref-id value)
        field (:env-name writer)]
    (and (= base (:id (lookups/root-fn owner (:fn-map graph) graph)))
         (= :default field (:base-name reader) (:ext-name reader))
         (= (ids/slot-id base :default) (:slot-id reader))
         (= :value (:base-name value) (:ext-name value))
         (= (ids/slot-id base :value) (:slot-id value))
         (= :ref (:kind writer) (:kind value)) (false? (:is-fn value))
         (empty? other) (uuid? target) (uuid? (:ref-id writer))
         (some #(and (= (:slot-id writer) (:slot-id %)) (= :value (:kind %)) (nil? (:value %)))
               (legacy/collect-bindings target graph))
         (not-any? (fn [callee] (contains? (set (renames/cache-projection-frees callee graph)) field))
                   [target (:ref-id writer)]))))


(defn- independent-rename?
  "A second native argument can stay free when its only reader is the
   owner's public rename, disjoint from the initializer and its producer."
  [graph owner writer reader arguments]
  (let [[sibling & more] (remove #{reader} arguments)
        {:keys [ext-name base-name slot-id]} sibling
        base (:id (lookups/root-fn owner (:fn-map graph) graph))
        reader-alias (when (simple-keyword? ext-name) (ids/slot-id owner ext-name))
        row (get-in graph [:slot-map reader-alias])
        source (:ref-id writer)]
    (and (= :ref (:kind writer)) (uuid? source) (= :free (:kind sibling)) (empty? more)
         (= [base] (get-in graph [:fn-map owner :parent-ids]))
         (simple-keyword? base-name) (not= ext-name base-name) (not= ext-name (:env-name writer))
         (= slot-id (ids/slot-id base base-name) (:source-slot-id row))
         (= ext-name (keyword (:name row)) (lookups/chain-rename-for-slot owner slot-id graph))
         (= reader-alias (lookups/effective-reader-slot-id owner slot-id graph))
         (not-any? #{reader-alias slot-id} [(:slot-id writer) (:slot-id reader)])
         (not-any? #{ext-name (:env-name writer)} (renames/cache-projection-frees source graph)))))


(defn- independent-get-key?
  "The index and collection producer may read caller inputs, but neither
   may observe the lexical collection write through a name, UUID or rename."
  [graph owner writer reader arguments routes]
  (let [base (ids/fn-id "core.collections" :get)
        expected (into {} (map #(vector % (ids/slot-id base %))) [:coll :key :default])
        by-field (into {} (map (juxt :base-name identity)) arguments)
        index (by-field :key)
        fallback (by-field :default)
        writes (conj (set routes) (:env-name writer))]
    (and (= base (:id (lookups/root-fn owner (:fn-map graph) graph)))
         (= (:env-name writer) :coll (:base-name reader) (:ext-name reader))
         (= expected (into {} (map (juxt :base-name :slot-id)) arguments)) (= 3 (count arguments))
         (= :value (:kind fallback)) (nil? (:value fallback))
         (= :ref (:kind index) (:kind writer)) (false? (:is-fn index)) (false? (:is-fn writer))
         (every? (fn [target]
                   (and (uuid? target) (empty? (renames/build-ref-renames target owner graph))
                        (not-any? writes (renames/cache-projection-frees target graph))))
                 [(:ref-id writer) (:ref-id index)]))))


(defn- independent-string-predicate?
  "Route a locally bound str-lower initializer to the native predicate reader when
   both operand graphs are independent of its lexical name and physical routes."
  [graph owner writer reader arguments routes]
  (let [base (:id (lookups/root-fn owner (:fn-map graph) graph))
        sibling-name ({(ids/fn-id "core.strings" :str-contains?) :substring
                       (ids/fn-id "core.strings" :str-starts-with?) :prefix} base)
        [sibling & more] (remove #{reader} arguments)
        lower (ids/fn-id "core.strings" :str-lower)
        source (:ref-id writer)
        original-sibling (get-in graph [:binding-by-fn-slot [owner (:slot-id sibling)]])
        stored (:slot-id writer)
        routes (conj (set routes) (:env-name writer))]
    (and sibling-name (empty? more)
         (= :string (:env-name writer) (:base-name reader) (:ext-name reader))
         (= (:slot-id reader) (ids/slot-id base :string))
         (= sibling-name (:base-name sibling) (:ext-name sibling))
         (= (:slot-id sibling) (ids/slot-id base sibling-name))
         (= (:id original-sibling) (ids/binding-id owner (:slot-id sibling)))
         (= (:ref-id sibling) (:ref-fn-id original-sibling))
         (= :ref (:kind writer) (:kind sibling))
         (every? false? [(:is-fn writer) (:is-fn sibling)])
         (not-any? :produces-callable? [writer sibling])
         (not (contains? (:accepted (surface/surface-names owner graph)) :string))
         (= lower (:id (lookups/root-fn source (:fn-map graph) graph)))
         (= stored (ids/slot-id lower :string))
         (some #(and (= stored (:slot-id %)) (= :ref (:kind %)) (false? (:is-fn %)))
               (legacy/collect-bindings source graph))
         (every? (fn [target]
                   (and (uuid? target) (empty? (renames/build-ref-renames target owner graph))
                        (not-any? routes (renames/cache-projection-frees target graph))))
                 [source (:ref-id sibling)]))))


(defn- independent-native-reader?
  "One stored lexical initializer feeds a free native operand with a
   different UUID. Its writer name and both physical routes must be invisible
   to the initializer and every other operand, including their transitive
   cache reads. The V2 replay checks the original graph and source rows."
  [graph owner writer reader arguments routes]
  (when (and (= :ref (:kind writer)) (uuid? (:ref-id writer)))
    (let [field (:env-name writer)
          writes (conj (set routes) field)
          source (surface/surface-entries (:ref-id writer) graph)
          source-names (:accepted (surface/surface-names (:ref-id writer) graph))
          caller (surface/surface-entries owner graph)
          accepted (:accepted (surface/surface-names owner graph))
          independent-ref? (fn [{:keys [kind ref-id is-fn produces-callable?]}]
                             (and (= :ref kind) (uuid? ref-id) (false? is-fn) (not produces-callable?)
                                  (empty? (renames/build-ref-renames ref-id owner graph))
                                  (not-any? writes (renames/cache-projection-frees ref-id graph))))]
      (and (empty? (get-in graph [:children-by-fn owner]))
           (= field (:base-name reader) (:ext-name reader))
           (empty? (renames/compute-rename-aliases owner graph))
           (not (contains? accepted field))
           (every? accepted source-names) (every? (set caller) source)
           (independent-ref? writer)
           (or (every? (fn [{:keys [kind ext-name slot-id] :as sibling}]
                         (case kind
                           :value true
                           :free (not-any? writes [ext-name (lookups/effective-reader-slot-id owner slot-id graph)])
                           :ref (independent-ref? sibling)
                           false))
                       (remove #{reader} arguments))
               (= #{{:fn-id owner :slot-id (:slot-id reader) :name field :uses [] :callbacks []}}
                  (writers/separate-writer-occurrences graph owner writer)))))))


(defn select-binding
  "Select a legacy lexical initializer separately for each final function.
   Return the exact stored row identity and a use-local binding for the
   single supported reader. The caller must still verify typed replay,
   inheritance, and the emitted source before accepting a migration."
  [graph final-id]
  (let [[winner & other-winners] (legacy/collect-env-bindings final-id graph)
        {:keys [slot-id env-name kind is-fn]} winner]
    (when (and winner (empty? other-winners) (#{:ref :value} kind) (not is-fn))
      (let [arguments (legacy/collect-bindings final-id graph)
            [reader & other-readers] (filter #(and (= :free (:kind %)) (= env-name (:ext-name %))) arguments)
            lineage (lookups/inheritance-chain* final-id graph)
            sources (into [] (keep #(get-in graph [:binding-by-fn-slot [% slot-id]])) lineage)
            origin (first sources)
            reader-slot (:slot-id reader)
            routes (lookups/env-binding-route-ids final-id winner arguments
                                                  (lookups/fn-owned-slot-ids final-id graph) graph)
            pure-use? (delay (or (independent-get-key? graph final-id winner reader arguments routes)
                                 (independent-string-predicate? graph final-id winner reader arguments routes)))
            previous? (delay (or (every? #(or (= :value (:kind %)) (= reader %)) arguments)
                                 (coalesce-default? graph final-id winner reader arguments)
                                 (independent-rename? graph final-id winner reader arguments)
                                 @pure-use?))]
        (when (and reader (empty? other-readers) (uuid? reader-slot) (not= reader-slot slot-id)
                   (= (hash-set slot-id reader-slot) (set routes))
                   (or @previous? (independent-native-reader? graph final-id winner reader arguments routes))
                   (plain-origin? winner origin)
                   (= (:id origin) (ids/binding-id (:fn-id origin) slot-id)))
          {:stored-slot slot-id
           :stored-owner (:fn-id origin)
           :pure-lookup? (or (not @previous?) @pure-use?)
           :independent-operands? (not @previous?)
           :declarations (mapv #(vector (:fn-id %) env-name) sources)
           :binding (rows/normalize
                      (merge (select-keys origin [:id :fn-id :org-id])
                             {:kind :input-binding :scope-path [] :target-path [reader-slot]}
                             (case kind
                               :ref {:expression-kind "ref" :value-present false :ref-fn-id (:ref-fn-id origin)}
                               :value {:expression-kind "value" :value-present true :value (:value origin)})))})))))
