(ns graphden.input.offline-guarded-parser
  "Verify that a parser success read lies behind its archived error-tag check."
  (:require
    [graphden.executor.compile.bindings :as bindings]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.list-read-domain :as domain]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(defn- base
  [g owner]
  (let [[parent & other] (get-in g [:fn-map owner :parent-ids])]
    (when (and (uuid? parent) (empty? other) (empty? (get-in g [:fn-map parent :parent-ids]))) parent)))


(defn- arg
  [g owner port]
  (when-let [id (base g owner)]
    (let [field (ids/slot-id id port)
          row (get-in g [:binding-by-fn-slot [owner field]])]
      (when (and (= owner (:fn-id row)) (= field (:slot-id row)) (uuid? (:id row))
                 (not-any? row [:resolver-fn-id :type-override-fn-id :terminal :org-id :required]))
        row))))


(defn- items
  [g owner port]
  (let [row (arg g owner port)
        xs (get-in g [:items-by-binding (:id row)])]
    (when (and (true? (:list-append row)) (nil? (:ref-fn-id row)) (seq xs)
               (= (range (count xs)) (map :position xs))
               (every? #(= (:id row) (:binding-id %)) xs))
      xs)))


(defn- literal?
  [row value]
  (and row (bindings/value-binding? row) (not-any? row [:ref-fn-id :list-append :list-closed])
       (= value (:value row))))


(defn- item-literal?
  [item value]
  (and (uuid? (:id item)) (nil? (:ref-fn-id item)) (= value (:value item))))


(defn- error-arm?
  [g target]
  (condp = (base g target)
    (ids/fn-id "core.system" :throw) true
    (ids/fn-id "core.logic" :const)
    (let [row (arg g target :value)] (and (bindings/value-binding? row) (false? (:ok (:value row)))))
    (ids/fn-id "core.collections" :zipmap)
    (let [field-keys (items g target :keys) values (items g target :vals)
          names (mapv :value field-keys) tag (java.util.List/.indexOf names :ok)]
      (and (seq field-keys) (= (count field-keys) (count values))
           (every? #(and (nil? (:ref-fn-id %)) (keyword? (:value %))) field-keys)
           (= (count field-keys) (count (set names))) (<= 0 tag)
           (item-literal? (nth values tag) false)))
    false))


(defn source-guard
  "Identify the original tag test, enclosed native reader and complete parser error outcomes."
  [g parser roles]
  (let [{early :then lookup :lookup target :native} roles
        choose (:fn-id early)
        condition (:ref-fn-id (arg g choose :test))
        read-ok (:ref-fn-id (arg g condition :a))
        guarded-try (:ref-fn-id (arg g choose :else))
        parser-body (:ref-fn-id (arg g parser :body))
        parser-error (:ref-fn-id (arg g parser :on-throw))
        clauses (items g parser-error :clauses)
        outcomes (mapv :ref-fn-id (take-nth 2 (rest clauses)))
        success-type (get-in g [:fn-map parser-body :return-type-fn-id])]
    (when (and (uuid? success-type) (= success-type (get-in g [:slot-map (:slot-id target) :type-fn-id]))
               (= (base g parser) (base g guarded-try) (ids/fn-id "core.system" :try))
               (= (base g choose) (ids/fn-id "core.logic" :if))
               (= (base g condition) (ids/fn-id "core.logic" :equal?))
               (= (base g read-ok) (ids/fn-id "core.collections" :get))
               (= read-ok (:fn-id lookup)) (literal? (arg g read-ok :key) :ok)
               (literal? (arg g read-ok :default) nil) (literal? (arg g condition :b) false)
               (= (into (:uses early) [(:id (arg g choose :test)) (:id (arg g condition :a))]) (:uses lookup))
               (= (into (:uses early) [(:id (arg g choose :else)) (:id (arg g guarded-try :body))]) (:uses target))
               (= (:fn-id target) (:ref-fn-id (arg g guarded-try :body)))
               (= (base g parser-error) (ids/fn-id "core.logic" :cond))
               (seq outcomes) (even? (count clauses)) (every? uuid? outcomes)
               (item-literal? (nth clauses (- (count clauses) 2)) true)
               (every? #(error-arm? g %) outcomes))
      {:success-type success-type :targets outcomes :if choose :try guarded-try :body parser-body :on-throw parser-error})))


(defn- port
  [analysis owner path name]
  (let [node (get-in analysis [:scopes path])
        field (get-in node [:signature-source :argument-paths name])]
    (get-in node [:bindings [[owner path] field]])))


(defn- child
  [analysis path binding mode]
  (let [id (:binding-id binding)
        node (get-in analysis [:scopes (conj path id)])]
    (when (and (uuid? id) (= mode (get-in binding [:reference :mode]))
               (uuid? (:fn-id node)) (= {:kind :ref :fn-id (:fn-id node)} (:expression binding)))
      (conj path id))))


(defn- native
  [analysis path]
  (let [{:keys [root-entry base-fn-id] :as source} (get-in analysis [:scopes path :signature-source])]
    (when (and (uuid? base-fn-id)
               (domain/native-source? source base-fn-id (:args root-entry) (:return root-entry) (:effects root-entry)))
      base-fn-id)))


(defn- checked-literal?
  [binding value]
  (and (= :literal (get-in binding [:reference :mode]))
       (= value (get-in binding [:expression :value]))))


(defn- list-ports
  [analysis owner path name]
  (let [binding (port analysis owner path name)
        list-path (child analysis path binding :value)
        builder (get-in analysis [:scopes list-path :signature-source :generated-list])
        args (:operands builder)]
    (when (and (seq args) (= (count args) (count (set args)))
               (= (:owner-id builder) (get-in analysis [:scopes path :fn-id]))
               (checked-literal? (port analysis owner list-path :tail) []))
      [list-path (mapv #(port analysis owner list-path %) args)])))


(defn- checked-error?
  [analysis owner path]
  (condp = (native analysis path)
    (ids/fn-id "core.system" :throw) true
    (ids/fn-id "core.logic" :const)
    (let [binding (port analysis owner path :value)]
      (and (= :literal (get-in binding [:reference :mode])) (false? (get-in binding [:expression :value :ok]))))
    (ids/fn-id "core.collections" :zipmap)
    (let [[_ field-keys] (list-ports analysis owner path :keys)
          [_ field-values] (list-ports analysis owner path :vals)
          names (mapv #(get-in % [:expression :value]) field-keys)
          index (java.util.List/.indexOf names :ok)]
      (and (seq field-keys) (= (count field-keys) (count field-values) (count (set names)))
           (every? keyword? names) (every? true? (map checked-literal? field-keys names))
           (<= 0 index) (checked-literal? (nth field-values index) false)))
    false))


(defn- same-read?
  [analysis address source]
  (let [binding (get-in analysis [:scopes (second (first address)) :bindings address])]
    (and (= :projection (get-in binding [:reference :mode]))
         (= source (get-in binding [:reference :source]))
         (= {:kind :projection :scope (first source) :path (second source)} (:expression binding)))))


(defn guarded-target?
  "Check the actual error-producing branches and both reads of the tag's source
   in the frozen, package-authenticated target graph."
  [analysis owner writer roles proof]
  (let [supply [[owner []] [(:slot-id writer)]]
        parser [(:id writer)]
        chooser (get-in roles [:then :uses])
        conditional (child analysis chooser (port analysis owner chooser :test) :value)
        lookup (child analysis conditional (port analysis owner conditional :a) :value)
        guard (child analysis chooser (port analysis owner chooser :else) :value)
        consumer (child analysis guard (port analysis owner guard :body) :graph-callable)
        body (child analysis parser (port analysis owner parser :body) :graph-callable)
        error (child analysis parser (port analysis owner parser :on-throw) :graph-callable)
        success (get-in analysis [:scopes body :signature :return])
        failure (get-in analysis [:scopes error :signature :return])
        field (descriptor/find-node (get-in analysis [:scopes consumer :configured-contract]) [(get-in roles [:native :slot-id])])
        [clauses arguments] (list-ports analysis owner error :clauses)
        outcomes (mapv #(child analysis clauses % :value) (take-nth 2 (rest arguments)))
        then-source (get-in (port analysis owner chooser :then) [:reference :source])
        coll-source (get-in (port analysis owner lookup :coll) [:reference :source])]
    (and proof
         (= (:ref-fn-id writer) (get-in analysis [:scopes parser :fn-id]))
         (types/record-type? success) (= success (:type field)) (= (:success-type proof) (:type-id field))
         (types/record-type? failure) (= :bool (:ok failure))
         (= (types/make-union [success failure]) (get-in analysis [:scopes parser :signature :return]))
         (= (native analysis parser) (native analysis guard) (ids/fn-id "core.system" :try))
         (= (native analysis chooser) (ids/fn-id "core.logic" :if))
         (= (native analysis conditional) (ids/fn-id "core.logic" :equal?))
         (= (native analysis lookup) (ids/fn-id "core.collections" :get))
         (= (native analysis error) (ids/fn-id "core.logic" :cond))
         (= (:if proof) (get-in analysis [:scopes chooser :fn-id]))
         (= (:try proof) (get-in analysis [:scopes guard :fn-id]))
         (= (:body proof) (get-in analysis [:scopes body :fn-id]))
         (= (:on-throw proof) (get-in analysis [:scopes error :fn-id]))
         (= lookup (get-in roles [:lookup :uses])) (= consumer (get-in roles [:native :uses]))
         (= (get-in roles [:native :fn-id]) (native analysis consumer))
         (same-read? analysis (:address (port analysis owner chooser :then)) then-source)
         (same-read? analysis (:address (port analysis owner lookup :coll)) coll-source)
         (same-read? analysis then-source supply) (same-read? analysis coll-source supply)
         (checked-literal? (port analysis owner conditional :b) false)
         (checked-literal? (port analysis owner lookup :key) :ok)
         (checked-literal? (port analysis owner lookup :default) nil)
         (seq arguments) (even? (count arguments))
         (checked-literal? (nth arguments (- (count arguments) 2)) true)
         (= (:targets proof) (mapv #(get-in analysis [:scopes % :fn-id]) outcomes))
         (every? #(checked-error? analysis owner %) outcomes))))


(defn- prefix?
  [prefix path]
  (and (<= (count prefix) (count path)) (= prefix (subvec path 0 (count prefix)))))


(defn protected-in-callers?
  "Reject persisted caller overrides that can change the parser, discriminator,
   or selected argument. A sibling projection onto the native graph input
   supplies independent data to the same consumer."
  [target owner writer roles]
  (let [rows (concat (:input-binding target) (:input-binding-version target))
        calls (into #{} (keep #(when (= owner (:ref-fn-id %)) (or (:input-binding-id %) (:id %)))) rows)
        chooser (get-in roles [:then :uses])
        consumer (get-in roles [:native :uses])
        graph-port (ids/slot-id (get-in roles [:native :fn-id]) :graph)
        allowed? (fn [row scope]
                   (or (and (= consumer scope) (= [graph-port] (:target-path row))
                            (= "projection" (:expression-kind row))
                            (not-any? row [:resolver-fn-id :type-override-fn-id :terminal :value-present]))
                       (not (or (empty? scope) (= (:id writer) (first scope))
                                (prefix? chooser scope) (prefix? scope chooser)))))]
    (and (seq calls)
         (not-any? #(some #{owner} (:parent-ids %)) (concat (:fn target) (:fn-version target)))
         (every? (fn [{:keys [scope-path] :as row}]
                   (every? (fn [i] (allowed? row (subvec scope-path (inc i))))
                           (keep-indexed (fn [i id] (when (calls id) i)) scope-path)))
                 rows))))


(defn- original-value
  [analysis address]
  (loop [at address seen #{}]
    (when (and at (not (seen at)))
      (let [binding (get-in analysis [:scopes (second (first at)) :bindings at])
            source (get-in binding [:reference :source])]
        (if (and source (same-read? analysis at source))
          (recur source (conj seen at))
          at)))))


(defn- failure-tag-input
  [analysis root path]
  (let [test (child analysis path (port analysis root path :test) :value)
        lookup-value (child analysis test (port analysis root test :a) :value)]
    (when (and (= (ids/fn-id "core.logic" :if) (native analysis path))
               (= (ids/fn-id "core.logic" :equal?) (native analysis test))
               (= (ids/fn-id "core.collections" :get) (native analysis lookup-value))
               (checked-literal? (port analysis root test :b) false)
               (checked-literal? (port analysis root lookup-value :key) :ok)
               (checked-literal? (port analysis root lookup-value :default) nil))
      (original-value analysis (:address (port analysis root lookup-value :coll))))))


(defn- preserved-map-input
  [analysis root path]
  (let [source (original-value analysis (:address (port analysis root path :map)))
        [scope] source
        binding (get-in analysis [:scopes (second scope) :bindings source])
        entity-id (child analysis (second scope) binding :value)]
    (if (= (ids/fn-id "core.logic" :const) (native analysis entity-id))
      (original-value analysis (:address (port analysis root entity-id :value)))
      source)))


(defn successful-build-reads?
  "Every stage passes through its input when the failure tag is false and
   replaces only :nodes on success. Follow that input to the original build."
  [analysis root supply native-build success typed-paths]
  (let [selected (fn [path] (child analysis path (port analysis root path :else) :value))
        outer (second (first supply))
        used (selected outer)
        choose (fn [path]
                 (let [early (original-value analysis (:address (port analysis root path :then)))]
                   (when (and early (= early (failure-tag-input analysis root path))) early)))]
    (when (and (= supply (choose outer)) (seq used) (seq typed-paths)
               (every? #(and (<= (count used) (count %)) (= used (subvec % 0 (count used)))) typed-paths))
      (loop [at supply seen #{}]
        (when-not (seen at)
          (let [scope (second (first at))
                condition (child analysis scope (get-in analysis [:scopes scope :bindings at]) :value)
                prior (choose condition)
                outcome (selected condition)
                producer (native analysis outcome)]
            (when prior
              (cond
                (= producer (ids/fn-id "core.system" :try))
                (let [body (child analysis outcome (port analysis root outcome :body) :graph-callable)
                      error (child analysis outcome (port analysis root outcome :on-throw) :graph-callable)]
                  (and (= native-build (native analysis body))
                       (true? (get-in analysis [:scopes body :signature-source :root-entry :materialized-result?]))
                       (= success (get-in analysis [:scopes body :signature :return]))
                       (checked-error? analysis root error)))
                (= producer (ids/fn-id "core.collections" :assoc))
                (when (and (checked-literal? (port analysis root outcome :key) :nodes)
                           (= (ids/fn-id "core.collections" :vec)
                              (native analysis (child analysis outcome (port analysis root outcome :value) :value)))
                           (= prior (preserved-map-input analysis root outcome)))
                  (recur prior (conj seen at)))))))))))
