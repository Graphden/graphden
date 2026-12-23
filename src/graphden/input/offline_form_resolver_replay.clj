(ns graphden.input.offline-form-resolver-replay
  "Recover the archived resolver's initializer and its inherited literal calls."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.descriptor :as contract]
    [graphden.input.migration :as migration]
    [graphden.input.offline-form-captures :as forms]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.stored-value-program :as program]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private form (partial ids/fn-id "app.forms"))
(def ^:private resolver (form :resolve-form))
(def ^:private descriptor (form :_build-value-form-descriptor))
(def ^:private control (form :_value-form-control))
(def ^:private step (form :_descriptor-step))
(def ^:private guarded (form :_resolve-nullable-descriptor-step))
(def ^:private expression (ids/slot-id resolver :type-expr))
(def ^:private effective (ids/slot-id descriptor :eff-type))
(def ^:private type-id (ids/fn-id "core.refinements" :type-expression))
(def ^:private nullable (migration/derived-id :archived-resolver-nullable type-id))
(def ^:private fix (ids/fn-id "core.recursion" :fix))
(def ^:private conditional (ids/fn-id "core.logic" :if))
(def ^:private nil-test (ids/fn-id "core.logic" :nil?))
(def ^:private zip-id (ids/fn-id "core.collections" :zipmap))
(def ^:private getter (ids/fn-id "core.collections" :get))
(def ^:private keyword-id (ids/primitive-fn-id :keyword))
(def ^:private address (juxt (juxt :fn-id :scope-path) :target-path))
(def ^:private stamp-keys [:branch-id :change-id :change-revision :created-at :author-id :author-label])


(defn- only
  [[one & more]]
  (when (empty? more) one))


(defn- binding-at
  [graph owner native arg]
  (get-in graph [:binding-by-fn-slot [owner (ids/slot-id native arg)]]))


(defn- items
  [graph owner native arg]
  (let [row (binding-at graph owner native arg)]
    (when (:list-append row)
      (mapv #(or (:ref-fn-id %) (:value %)) (sort-by :position (get-in graph [:items-by-binding (:id row)]))))))


(defn- nil-branch
  ;; The initial depth is zero. At an absent type none of the three
  ;; classifiers matches. Both terminal arms construct the same leaf.
  [graph]
  (let [type-reader (form :_descriptor-type)
        leaf (form :_descriptor-leaf)
        canonical (form :_form-canonical-type)
        read-id (:ref-fn-id (binding-at graph type-reader canonical :type-expr))
        input (:ref-fn-id (binding-at graph resolver fix :input))
        depth (form :_descriptor-depth)
        gt (ids/fn-id "core.arithmetic" :gt)
        clauses (items graph step (ids/fn-id "core.logic" :cond) :clauses)
        predicates (mapv form [:_form-union-type? :_form-list-type? :_form-record-type?])
        parent? (fn [id parent] (= [parent] (get-in graph [:fn-map id :parent-ids])))
        lookup? (fn [owner key fallback]
                  (and (parent? owner getter)
                       (= (ids/slot-id getter :coll) (get-in graph [:slot-by-fn-name [owner :input] :source-slot-id]))
                       (= [true key] ((juxt :value-present :value) (binding-at graph owner getter :key)))
                       (= [true fallback] ((juxt :value-present :value) (binding-at graph owner getter :default)))))]
    (when (and (parent? resolver fix) (parent? input zip-id) (parent? leaf zip-id)
               (parent? type-reader canonical) (parent? step (ids/fn-id "core.logic" :cond))
               (lookup? read-id :type nil) (lookup? depth :depth 0)
               (= [:type :depth] (items graph input zip-id :keys))
               (= 2 (count (items graph input zip-id :vals)))
               (let [position (second (items graph input zip-id :vals))] (and (integer? position) (zero? position)))
               (= [:kind :type] (items graph leaf zip-id :keys))
               (= [:leaf type-reader] (items graph leaf zip-id :vals))
               (= ["input" "self"] (get-in graph [:fn-map step :lambda-params]))
               (= 10 (count clauses)) (= [leaf true leaf] (mapv clauses [1 8 9]))
               (parent? (first clauses) gt) (= [depth 12] (items graph (first clauses) gt :nums))
               (every? true? (map (fn [arm native]
                                    (and (parent? arm native)
                                         (= type-reader (:ref-fn-id (binding-at graph arm native :type-expr)))))
                                  (map clauses [2 4 6]) predicates)))
      read-id)))


(defn- initializer-reader
  [target graph owner initializer literal]
  (let [profiles (:profiles (forms/public-arguments graph owner))
        field (ids/slot-id (:ref-fn-id initializer) :type-expr)
        read-one
        (fn [[args translated]]
          (let [{:keys [complete? reads]} (routes/reference-initializer-index graph owner initializer translated)
                {:keys [reader origin]} (only reads)]
            (when (and complete? reader
                       (= [(:ref-fn-id initializer) field [(:id initializer)] [] 0 (ids/slot-id zip-id :vals)]
                          (mapv reader [:fn-id :slot-id :uses :callbacks :item-position :list-slot-id]))
                       (:item-id reader) (ordinary/exact-list-reader? target graph reader)
                       (cond
                         literal (= [:writer :value (:id literal) expression owner [] :plain]
                                    (mapv origin [:kind :writer-kind :binding-id :slot-id :fn-id :uses :transport]))
                         (contains? args :type-expr)
                         (and (= [:supplied field] (mapv origin [:kind :input-key]))
                              (identical? (:type-expr args) (:value origin)))
                         :else (= {:kind :absent} origin)))
              reader)))]
    (when (and (= (if literal #{} #{:type-expr}) (:accepted (surface/surface-names owner graph)))
               (= (if literal 1 3) (count profiles)))
      (only (distinct (map read-one profiles))))))


(defn- control-modes?
  [graph reader template]
  (let [writer (get-in graph [:binding-by-fn-slot [control effective]])
        path [(:id template) (first (:uses reader))]
        site (assoc reader :uses path)
        profiles (:profiles (forms/public-arguments graph control))]
    (and (= (form :_value-form-eff-type) (:ref-fn-id writer))
         (= #{:request :parsed :type-expr} (:accepted (surface/surface-names control graph)))
         (= 27 (count profiles))
         (every? (fn [[args translated]]
                   (if (contains? args :type-expr)
                     (routes/archived-supplied-read? graph control translated (:slot-id reader) (:type-expr args) path site)
                     (routes/archived-reference-read? graph control translated [] writer site)))
                 profiles))))


(defn- original-shape
  [target graph]
  (let [heirs (into #{} (filter #(some #{resolver} (lookups/inheritance-chain* % graph))) (keys (:fn-map graph)))
        initializer (binding-at graph resolver fix :input)
        callback (binding-at graph resolver fix :step)
        read-id (nil-branch graph)
        template (only (filter #(= descriptor (:ref-fn-id %)) (get-in graph [:bindings-by-fn (form :build-value-form)])))
        literal (fn [id] (only (get-in graph [:bindings-by-fn id])))
        literals (into {} (map #(vector % (literal %))) (disj heirs resolver descriptor))
        values (map :value (vals literals))
        reader (when initializer (initializer-reader target graph resolver initializer nil))]
    (when (and read-id template reader (= step (:ref-fn-id callback)) (heirs descriptor)
               (= type-id (:type-override-fn-id (literal descriptor)))
               (= (frequencies [:int :int [:list :text] [:list :text] [:union :int :text] [:union :int :text]
                                {:a :int :b :text} {:a :int :b :text} {:a :int}])
                  (frequencies values))
               (every? (fn [[id row]]
                         (and (:value-present row) (= expression (:slot-id row))
                              (= (ids/binding-id id expression) (:id row)))) literals)
               (every? #(= reader (initializer-reader target graph % initializer (literals %))) (disj heirs resolver))
               (control-modes? graph reader template))
      {:heirs heirs :literals literals :initializer initializer :callback callback
       :template template :reader reader :read-id read-id})))


(defn- guard-rows
  [target read-id]
  ;; Keep the original callback as the lazy else arm. The guard reads
  ;; the very same get(:input, :type, nil) before any native type predicate.
  (let [declaration {:id guarded :name "_resolve-nullable-descriptor-step"
                     :namespace-id (get-in target [:fns step :namespace-id])
                     :parent-ids [conditional] :lambda-params ["input" "self"]
                     :input-type-fn-id (get-in target [:fns conditional :input-type-fn-id])
                     :return-type-fn-id (get-in target [:fns step :return-type-fn-id])}
        binding (fn [native name]
                  (let [slot (ids/slot-id native name)]
                    {:id (ids/binding-id guarded slot) :fn-id guarded :scope-path [] :target-path [slot]
                     :expression-kind "ref" :value-present false}))
        test (assoc (binding conditional :test) :ref-fn-id nil-test)]
    {:fn [declaration]
     :input-binding [test
                     (assoc (binding nil-test :value) :scope-path [(:id test)] :ref-fn-id read-id)
                     (assoc (binding conditional :then) :expression-kind "value" :value-present true
                            :value {:kind :leaf :type nil})
                     (assoc (binding conditional :else) :ref-fn-id step)]}))


(defn- record-type
  [fields]
  (migration/derived-id :archived-resolver-record (vec (sort fields))))


(defn- record-rows
  [fields]
  (let [id (record-type fields)
        slots (mapv (fn [k] {:id (ids/slot-id id k) :name (name k) :required true :type-fn-id keyword-id}) fields)]
    {:fn [{:id id :parent-ids []}]
     :slot slots
     :fn-slot (mapv (fn [position slot]
                      {:id (ids/fn-slot-id id (:id slot)) :fn-id id :slot-id (:id slot) :position position})
                    (range) slots)}))


(defn- replacement
  [slot]
  (migration/derived-id :archived-resolver-field slot))


(defn- resolver-rows
  [target {:keys [reader literals read-id]}]
  (let [from (replacement expression)
        to (replacement (:slot-id reader))
        type-body (get-in target [:fns type-id :constraint])
        keyword-list (:id (only (filter #(= keyword-id (:element-fn-id %)) (vals (:fns target)))))
        project {:id (migration/derived-id :archived-resolver-initializer (:item-id reader))
                 :fn-id resolver :scope-path (:uses reader) :target-path [to]
                 :expression-kind "projection" :projection-scope-path [] :projection-path [from] :value-present false}
        ;; The list builder specializes each inherited literal. Record the
        ;; same domain at its initializer, without narrowing either open call.
        asserted (fn [[owner {:keys [id value]}]]
                   {:id (migration/derived-id :archived-resolver-literal id)
                    :fn-id owner :scope-path (:uses reader) :target-path [to]
                    :expression-kind nil :value-present false
                    :type-override-fn-id (cond (keyword? value) keyword-id (vector? value) keyword-list
                                               (map? value) (record-type (keys value)))})]
    (when (and keyword-list
               (= [:union :keyword :text [:list :any]
                   [:graphden.input/nominal (str (ids/fn-id "core.refinements" :keyword-map))]] type-body))
      (merge-with into (guard-rows target read-id) (record-rows [:a]) (record-rows [:a :b])
                  {:fn [{:id nullable :parent-ids [] :constraint (into [:union :null] (rest type-body))}]
                   :slot (mapv #(hash-map :id % :name "type-expr" :type-fn-id nullable :required false) [from to])
                   :input-binding (into [project] (map asserted) (sort-by key literals))}))))


(defn- with-versions
  [{:keys [fn-slot input-binding] :as rows} stamp]
  (let [version (fn [foreign row]
                  (merge (select-keys stamp stamp-keys)
                         (dissoc row :namespace-id :parent-ids)
                         {foreign (:id row) :id (migration/derived-id :archived-resolver-version (:id row) (:id stamp))}))]
    (assoc rows :fn-version (mapv (partial version :fn-id) (:fn rows))
           :fn-slot-version (mapv (partial version :fn-slot-id) fn-slot)
           :input-binding-version (mapv (partial ordinary/projection-version stamp) input-binding))))


(defn- unique-rows?
  [source additions delta]
  (every? (fn [[kind rows]]
            (let [fresh (set (map :id rows))]
              (and (= (count fresh) (count rows))
                   (not-any? (comp fresh :id) (concat (get source kind) (get additions kind))))))
          delta))


(defn- one-generation?
  [rows versions foreign stamp]
  (let [by-id (group-by foreign versions)]
    (every? (fn [{:keys [id] :as row}]
              (let [version (only (by-id id))
                    payload (dissoc row :id :org-id :author-id :author-label)
                    revision (juxt :branch-id :change-id :change-revision)]
                (and version (nil? (:deleted-at version)) (= (revision stamp) (revision version))
                     (every? #(migration/same-edn? (get row %) (get version %)) (keys payload)))))
            rows)))


(defn- revise
  [additions kind version foreign selected change]
  (let [edit (fn [id-key rows]
               (into [] (keep #(if (selected (id-key %)) (change (id-key %) %) %)) rows))]
    (-> additions
        (update kind (partial edit :id))
        (update version (partial edit foreign)))))


(defn- revise-members
  [plan target stamp {:keys [heirs reader]}]
  (let [nested (:slot-id reader)
        input #(get-in target [:fns % :input-type-fn-id])
        owners (into #{(input (:fn-id reader))} (map input heirs))
        local (migration/derived-id :membership descriptor (ids/fn-slot-id descriptor effective))
        additions (:additions plan)
        selected (filterv #(or (= local (:id %)) (and (owners (:fn-id %)) (#{nested expression} (:slot-id %))))
                          (:fn-slot additions))
        change (fn [id row]
                 (when (not= local id)
                   (cond-> (update row :slot-id replacement)
                     (= expression (:slot-id row)) (assoc :input-default {:value nil}))))]
    (when (and (= {:id (ids/fn-slot-id descriptor effective) :fn-id descriptor}
                  (get-in plan [:mapping :memberships local]))
               (= [(input descriptor) effective] ((juxt :fn-id :slot-id) (only (filter #(= local (:id %)) selected))))
               (= (frequencies (map (juxt :fn-id :slot-id) selected))
                  (frequencies (into [[(input descriptor) effective] [(input (:fn-id reader)) nested]]
                                     (map #(vector (input %) expression)) heirs)))
               (every? #(and (nil? (:input-default %)) (nil? (:org-id %))) selected)
               (one-generation? selected (:fn-slot-version additions) :fn-slot-id stamp))
      (-> plan
          (update :additions revise :fn-slot :fn-slot-version :fn-slot-id (set (map :id selected)) change)
          (update-in [:mapping :memberships] dissoc local)))))


(defn- control-links
  [target {:keys [template reader]}]
  (let [source (get-in target [:by-id (ids/binding-id control effective)])
        scope [(:id template)]
        deep (into scope (:uses reader))
        shallow (migration/derived-id :archived-form-type-default (:id source) (:id template))
        fallback (migration/derived-id :archived-ordinary-lexical-reader (:id source) deep [(:slot-id reader)])
        shape (juxt :fn-id :scope-path :target-path :expression-kind :projection-scope-path :projection-path)]
    (when (and (= (form :_value-form-eff-type) (:ref-fn-id source))
               (= [control scope [expression] "projection" [] [effective]] (shape (get-in target [:by-id shallow])))
               (= [control deep [(:slot-id reader)] nil [] [effective]] (shape (get-in target [:by-id fallback]))))
      {:shallow shallow :fallback fallback :scope scope})))


(defn- binding-edits
  [target {:keys [callback reader literals] :as proof}]
  (when-let [{:keys [shallow fallback scope]} (control-links target proof)]
    (let [port (ids/binding-id descriptor expression)
          item (:item-id reader)
          nested (:slot-id reader)
          affected (into #{port item shallow fallback (:id callback)} (map :id) (vals literals))
          touched? (fn [row]
                     (or (= (:id callback) (:id row))
                         (some #{expression nested} (concat (:projection-path row) (:target-path row)))))
          selected (filterv touched? (vals (:by-id target)))
          policy (get-in target [:by-id port])]
      (when (and (= affected (set (map :id selected)))
                 (= [descriptor [] [expression] type-id nil]
                    ((juxt :fn-id :scope-path :target-path :type-override-fn-id :expression-kind) policy))
                 (= step (get-in target [:by-id (:id callback) :ref-fn-id]))
                 (every? (fn [[owner {:keys [id value]}]]
                           (let [row (get-in target [:by-id id])]
                             (and (= [owner [] [expression] "value" true]
                                     ((juxt :fn-id :scope-path :target-path :expression-kind :value-present) row))
                                  (migration/same-edn? value (:value row)))))
                         literals))
        {:selected selected
         :change (fn [id row]
                   (cond
                     ;; Keep the old fallback's own identity and timestamp.
                     ;; The previous mandatory alias projection is redundant.
                     (= id shallow) nil
                     (= id fallback) (assoc row :scope-path scope :target-path [(replacement expression)])
                     (= id (:id callback)) (assoc row :ref-fn-id guarded)
                     (= id item) (assoc row :projection-path [(replacement nested)])
                     :else (cond-> (assoc row :target-path [(replacement expression)])
                             (= id port) (assoc :type-override-fn-id nullable))))}))))


(defn- install
  [source plan target stamp proof]
  (when-let [{:keys [selected change]} (binding-edits target proof)]
    (when-let [rows (resolver-rows target proof)]
      (let [delta (with-versions rows stamp)
            additions (:additions plan)
            ids (set (map :id selected))
            original (get-in plan [:mapping :binding-origins])
            item (get-in proof [:reader :item-id])
            rewritten (keep #(change (:id %) %) (remove #(= item (:id %)) selected))
            origins (apply dissoc original (map address selected))
            inserted (concat rewritten (:input-binding delta))
            addresses (map address inserted)
            occupied (into #{} (comp (remove (comp ids :id)) (map address)) (vals (:by-id target)))]
        (when (and (unique-rows? source additions delta)
                   (not-any? (comp ids :id) (:input-binding source))
                   (not-any? (comp ids :input-binding-id) (:input-binding-version source))
                   (= (count addresses) (count (set addresses))) (not-any? occupied addresses)
                   (not-any? #(contains? origins %) addresses)
                   (every? #(= (when (not= item (:id %)) (:id %)) (original (address %))) selected)
                   (one-generation? selected (:input-binding-version additions) :input-binding-id stamp))
          (when-let [prepared (revise-members plan target stamp proof)]
            (-> prepared
                (update :additions revise :input-binding :input-binding-version :input-binding-id ids change)
                (update :additions #(merge-with into % delta))
                (assoc-in [:mapping :binding-origins] (into origins (map (juxt address :id)) inserted)))))))))


(defn- checked-mount?
  [index trusted]
  (let [api (ids/fn-id "app.routes" :api-value-form)
        frozen (view/collect-frozen api index)
        prepared (program/prepare frozen api trusted
                                  {:target (form :_control-bounds) :argument :type-expr
                                   :returned (ids/fn-id "core.refinements" :nullable-keyword-map)}
                                  compile/compile-stored)
        analysis (:analysis (compile/compile-stored (or (:context prepared) frozen) api
                                                    (or (:trusted prepared) trusted)))
        [scope node] (only (filter #(= descriptor (:fn-id (val %))) (:scopes analysis)))
        port (contract/find-node (:configured-contract node) [(replacement expression)])]
    (and (seq scope) (= :checked (:status analysis))
         (= [:items] (mapv :name (get-in analysis [:public-input :root :fields])))
         (= control (get-in analysis [:scopes (pop scope) :fn-id]))
         (= [[api (pop scope)] [effective]] (:default-source port)))))


(defn- checked-owner?
  [trusted {:keys [reader literals callback]} owner frozen]
  (let [analysis (:analysis (compile/compile-stored frozen owner trusted))
        input (replacement expression)
        fields (get-in analysis [:public-input :root :fields])
        frame (get-in analysis [:scopes []])
        closure (get-in analysis [:closures [[owner []] [(:slot-id callback)]]])
        path (:uses reader)
        source [[owner []] [input]]
        leaf [[owner path] [(replacement (:slot-id reader))]]
        access (get-in analysis [:scopes path :bindings leaf])
        item (get-in frozen [:bindings (:item-id reader)])
        usage (into path (:scope-path item))
        operand (get-in analysis [:scopes usage :bindings [[owner usage] (:target-path item)]])]
    (and (= :checked (:status analysis))
         (every? #(= #{} (get-in % [:signature :effects])) (vals (:scopes analysis)))
         (= [[:input :self] true [] []] ((juxt :parameters :recursive-parameters? :captures :external-captures) closure))
         (= source (get-in access [:reference :source]))
         (= leaf (get-in operand [:reference :source])) (= (:item-id reader) (:binding-id operand))
         (if-let [row (literals owner)]
           (let [bound (get-in frame [:bindings source])]
             (and (empty? fields) (= (:id row) (:binding-id bound))
                  (migration/same-edn? {:kind :value :value (:value row)} (:expression bound))))
           (let [port (contract/find-node (:configured-contract frame) [input])]
             (and (= [[:type-expr false]] (mapv (juxt :name :required) fields))
                  (contains? port :default) (nil? (:default port))
                  (contains? (set (:type port)) :null)))))))


(defn- checked-family?
  [source candidate {:keys [cuts births]} trusted proof]
  (let [at (revisions/structured-target-at source candidate)
        ids (:heirs proof)
        owners (into #{control guarded (get-in proof [:reader :fn-id])} ids)
        active (subseq cuts >= (births resolver))]
    (loop [[cut & more] active previous {}]
      (let [index (ordinary/index-target (at cut) {})
            storage (assoc index :bindings (:by-id index))
            frozen (into {} (map #(vector % (view/collect-frozen % index))) ids)]
        (doseq [owner owners row (get-in index [:bindings owner])]
          (inputs/validate-row! storage row))
        (when (every? #(or (= (previous %) (frozen %)) (checked-owner? trusted proof % (frozen %))) ids)
          (if (seq more) (recur more frozen) (checked-mount? index trusted)))))))


(defn- same-birth?
  [source graph stamp {:keys [initializer callback template literals]}]
  (let [stamps {:branch (:branch-id stamp)
                :writers (group-by :binding-id (:binding-version source))
                :functions (group-by :fn-id (:fn-version source))}
        rows (into [initializer callback template
                    (get-in graph [:binding-by-fn-slot [control effective]])
                    (get-in graph [:binding-by-fn-slot [descriptor expression]])]
                   (vals literals))
        revision (juxt :change-id :change-revision)]
    (every? #(= (revision stamp) (revision (ordinary/archived-writer-stamp stamps %))) rows)))


(defn- certified-shape
  [source target {:keys [graph cuts latest births]} with-original]
  (let [stamp (only (filter #(= resolver (:fn-id %)) (:fn-version source)))
        proof (with-original #(original-shape target (graph latest)))
        birth (:change-revision stamp)
        slot (get-in proof [:reader :slot-id])
        original-types (mapv (fn [id] (get-in target [:fields id :type-fn-id])) [expression slot effective])]
    (when (and proof birth (nil? (:deleted-at stamp))
               (same-birth? source (graph latest) stamp proof)
               (= (get-in source [:branch 0 :id]) (:branch-id stamp))
               (= [type-id type-id type-id] original-types)
               (not-any? #(get-in target [:fields % :org-id]) [expression slot effective])
               (not-any? #(get-in target [:fns % :org-id]) (conj (:heirs proof) step control))
               (= [true false false] (mapv #(get-in target [:fields % :required]) [expression slot effective]))
               (= expression (get-in target [:fields effective :source-slot-id]))
               (every? #(= birth (births %)) (conj (:heirs proof) control (get-in proof [:reader :fn-id])))
               (with-original #(every? (fn [cut] (= proof (original-shape target (graph cut))))
                                       (subseq cuts >= birth < latest))))
      [stamp proof])))


(defn replay
  "Install one verified initializer for the complete resolver inheritance.
   Decline the entire change if a caller, version or physical reader differs."
  [source plan history with-original trusted]
  (let [pending (into #{} (keep #(when (= :rename-projection-required (:code %)) (:id %))) (:exceptions plan))]
    (or (when (and (:graph history) (pending resolver) (pending descriptor))
          (try
            (let [target (ordinary/index-target source plan)]
              (when-let [[stamp proof] (certified-shape source target history with-original)]
                (when (every? pending (:heirs proof))
                  (when-let [candidate (install source plan target stamp proof)]
                    (when (checked-family? source candidate history trusted proof)
                      (update candidate :exceptions
                              #(filterv (fn [{:keys [code id]}]
                                          (not (and (= :rename-projection-required code) ((:heirs proof) id)))) %)))))))
            (catch clojure.lang.ExceptionInfo error
              (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                (throw error)))))
        plan)))


(defn- installed-members
  "Retire only the generated input memberships. A replacement has its own
   identity, so historical restoration never moves a membership between slots."
  [{:keys [root target member-events memberships]} stamp {:keys [reader heirs]}]
  (let [input #(get-in target [:fns % :input-type-fn-id])
        port (fn [id field] (only (filter #(= field (:slot-id %)) (get-in target [:members (input id)]))))
        old (mapv #(port % expression) (sort heirs))
        local (port descriptor effective)
        nested (port (:fn-id reader) (:slot-id reader))
        prior (conj old local)
        version #(revisions/single-root-event root (member-events (:id %)))
        new (mapv (fn [{:keys [id] :as row}]
                    (assoc row :id (migration/derived-id :installed-resolver-member id)
                           :slot-id (replacement expression) :input-default {:value nil})) old)
        retire (fn [{:keys [id] :as row}]
                 (assoc (merge row (select-keys stamp stamp-keys))
                        :fn-slot-id id :deleted-at (:created-at stamp)
                        :id (migration/derived-id :installed-resolver-retirement id (:id stamp))))]
    (when (and (every? some? (conj prior nested))
               (= (count prior) (count (set (map :id prior))))
               (every? #(and (memberships (:id %)) (nil? (:org-id %)) (nil? (:input-default %))) (conj prior nested))
               (every? (fn [row]
                         (when-let [event (version row)]
                           (and (= (:id row) (:fn-slot-id event)) (nil? (:change-revision event))
                                (neg? (compare (:created-at event) (:created-at stamp)))))) prior)
               (= (:change-id stamp) (:change-id (version nested)))
               (= (:change-revision stamp) (:change-revision (version nested))))
      {:new new :prior old :retired (mapv retire prior) :nested nested})))


(defn- installed-edits
  [{:keys [root target projected origins]} stamp {:keys [callback literals reader]}]
  (let [port (ids/binding-id descriptor expression)
        item (:item-id reader)
        delayed (into #{port} (map :id) (vals literals))
        ids (conj delayed (:id callback) item)
        fields #{expression (:slot-id reader)}
        used (filter #(some fields (concat (:projection-path %) (:target-path %))) (vals (:by-id target)))
        event #(revisions/single-root-event root (projected %))
        edit (fn [id]
               (cond
                 (= id item) {:projection-path [(replacement (:slot-id reader))]}
                 (= id (:id callback)) {:ref-fn-id guarded}
                 :else (cond-> {:target-path [(replacement expression)]}
                         (= id port) (assoc :type-override-fn-id nullable))))]
    (when (and (= (conj delayed item) (set (map :id used)))
               (= step (get-in target [:by-id (:id callback) :ref-fn-id]))
               (= type-id (get-in target [:by-id port :type-override-fn-id]))
               (every? (fn [id]
                         (let [v (event id)
                               row (get-in target [:by-id id])]
                           (and (= id (:input-binding-id v))
                                (= (when-not (= item id) id) (origins (address row)))
                                (if (delayed id)
                                  (and (nil? (:change-revision v))
                                       (neg? (compare (:created-at v) (:created-at stamp))))
                                  (= (:change-id stamp) (:change-id v)))))) ids))
      {:edits (into {} (map #(vector % (edit %))) ids)
       :transitions (mapv (fn [id]
                            (ordinary/projection-version
                              stamp (merge (dissoc (get-in target [:by-id id]) :author-id :author-label) (edit id))))
                          (sort delayed))})))


(defn- installed-rows
  [target stamp proof {:keys [new retired]}]
  (let [list-id (migration/derived-id :archived-list-return keyword-id)
        list-type {:id list-id :parent-ids [] :element-fn-id keyword-id}]
    (when-not (get-in target [:fns list-id])
      (when-let [rows (resolver-rows (assoc-in target [:fns list-id] list-type) proof)]
        (-> rows
            (update :fn conj list-type)
            (update :fn-slot into new)
            (with-versions stamp)
            (update :fn-slot-version into retired))))))


(defn- install-numbered
  [{:keys [source target origins] :as ctx} plan stamp proof apply-edits]
  (when-let [{:keys [new prior nested] :as members} (installed-members ctx stamp proof)]
    (when-let [{:keys [edits transitions]} (installed-edits ctx stamp proof)]
      (when-let [delta (installed-rows target stamp proof members)]
        (let [changed (mapv #(get-in target [:by-id %]) (keys edits))
              moved (mapv #(merge % (edits (:id %))) changed)
              inserted (concat moved (:input-binding delta))
              paths (map address inserted)
              free (apply dissoc origins (map address changed))
              occupied (into #{} (comp (remove (comp edits :id)) (map address)) (vals (:by-id target)))
              rename (fn [_ row] (update row :slot-id replacement))]
          (when (and (unique-rows? source (:additions plan) delta)
                     (= (count paths) (count (set paths))) (not-any? occupied paths) (not-any? free paths)
                     (not-any? (comp edits :id) (:input-binding source))
                     (not-any? (comp edits :input-binding-id) (:input-binding-version source)))
            [(-> plan
                 (update :additions revise :fn-slot :fn-slot-version :fn-slot-id #{(:id nested)} rename)
                 (apply-edits edits transitions)
                 (update :additions #(merge-with into % delta))
                 (assoc-in [:mapping :binding-origins] (into free (map (juxt address :id)) inserted)))
             (zipmap (map :id new) (map :id prior))]))))))


(defn- unchanged-since?
  "A later package install may repeat a declaration with a new stamp.
   Require the actual version payload, including deletion, to be identical."
  [root stamp events]
  (let [ordered (sort-by :created-at (filter #(= root (:branch-id %)) events))
        later? #(pos? (compare (:created-at %) (:created-at stamp)))
        [before after] (split-with (complement later?) ordered)
        payload #(apply dissoc % :id stamp-keys)]
    (or (empty? after)
        (and (seq before) (every? #(migration/same-edn? (payload (last before)) (payload %)) after)))))


(defn- stable-family?
  [{:keys [timeline graph root source]} plan stamp closure]
  (let [checks [[:fn-version :fn-id] [:fn-slot-version :fn-slot-id] [:input-binding-version :input-binding-id]]
        snapshot (migration/target-snapshot source plan)]
    (and (every? (:reader-isolated? @timeline) (filter (:fn-map graph) closure))
         (every? (fn [[entity foreign]]
                   (let [rows (entity snapshot)
                         selected (into #{} (comp (filter #(closure (:fn-id %))) (map foreign)) rows)]
                     (every? (partial unchanged-since? root stamp)
                             (vals (group-by foreign (filter #(selected (foreign %)) rows))))))
                 checks))))


(defn- checked-numbered?
  [{:keys [root source] :as ctx} plan stamp proof trusted matches?]
  (when-let [snapshot (revisions/structured-root source plan root)]
    (let [index (ordinary/index-target snapshot {})
          owners (:heirs proof)
          frozen (into {} (map #(vector % (view/collect-frozen % index))) owners)
          closure (into #{} (mapcat (comp keys :fns)) (vals frozen))
          storage (assoc index :bindings (:by-id index))]
      (when (and (matches? index) (stable-family? ctx plan stamp closure))
        (doseq [owner (conj owners guarded (get-in proof [:reader :fn-id]))
                row (get-in index [:bindings owner])]
          (inputs/validate-row! storage row))
        (every? #(checked-owner? trusted proof % (frozen %)) owners)))))


(defn- installation
  [{:keys [graph target histories timeline root installed original projected]} pending]
  (when (and (pending resolver) (pending descriptor))
    (when-let [history (revisions/numbered-root-readers @timeline histories root)]
      (when-let [{:keys [heirs reader callback initializer] :as proof} (original-shape target graph)]
        (let [owners (conj heirs (:fn-id reader))
              event #(revisions/single-root-event root (projected %))
              calls (mapv event [(:id callback) (:id initializer) (:item-id reader)])
              stamp (last (sort-by :created-at calls))
              birth (:change-revision stamp)]
          (when (and birth (every? some? calls) (apply = (map :change-id calls))
                     (= birth (get-in history [:births step]) (get-in history [:births (:fn-id reader)]))
                     (every? pending heirs)
                     (every? #(and ((:root-only? @timeline) %) (installed %)
                                   (migration/same-edn? (installed %) (original %))) owners)
                     (every? #(= proof (original-shape target ((:graph history) %)))
                             (subseq (:cuts history) >= birth)))
            [stamp proof owners]))))))


(defn replay-installed
  "Preserve the old resolver inputs until the numbered installation of
   its recursive step. Recover all literal descendants together."
  [ctx plan trusted apply-edits matches?]
  (let [pending (into #{} (keep #(when (= :rename-projection-required (:code %)) (:id %))) (:exceptions plan))]
    (or (try
          (when-let [[stamp proof owners] (installation ctx pending)]
            (when-let [[candidate replacements] (install-numbered ctx plan stamp proof apply-edits)]
              (when (checked-numbered? ctx candidate stamp proof trusted
                                       (partial matches? (conj owners guarded nullable) replacements))
                (update candidate :exceptions
                        #(filterv (fn [{:keys [code id]}]
                                    (not (and (= :rename-projection-required code) ((:heirs proof) id)))) %)))))
          (catch clojure.lang.ExceptionInfo error
            (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
              (throw error))))
        plan)))
