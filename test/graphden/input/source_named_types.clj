(ns graphden.input.source-named-types
  "Frozen evidence for named source declarations used by the offline checker."
  (:require
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.format :as format]
    [graphden.input.migration :as migration]
    [graphden.input.persisted-type :as persisted]
    [graphden.input.precise-storage :as precise]
    [graphden.input.source-rich-types :as rich]
    [graphden.packages.rebase :as rebase]
    [graphden.packages.records.field-history :as history]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.types :as records]
    [graphden.packages.type-declaration :as declaration]
    [graphden.types.check.literals :as literals]
    [graphden.types.core :as types]
    [graphden.types.core.shapes :as shapes]
    [graphden.types.expansion :as expansion]))


(defn- reject!
  [code id]
  (throw (ex-info "Named type declaration lacks matching source and row evidence"
                  {:type :input/source-snapshot :code code :fn-id id})))


(defn- union-body
  [members id type-id]
  (letfn [(leaf?
            [type]
            (or (types/primitive? type) (uuid? (type-id type))
                (and (types/marker-type? type)
                     (true? (:monotone? (shapes/marker-flags (types/marker-tag type))))
                     (member? (types/marker-inner type)))))
          (member?
            [type]
            (format/collection-type? leaf? type))]
    (when-not (and (vector? members) (seq members) (every? member? members))
      (reject! :named-union-evidence-required id))
    (into [:union] members)))


(defn- normalize-form
  [kind form name->id module-ns]
  (let [resolve-ref #(parse/normalize-ref % name->id module-ns)]
    (case kind
      :list (if (and (keyword? form) (not (types/primitive? form))) (resolve-ref form) form)
      :union (if (vector? form) (mapv #(rebase/rewrite-type-references % resolve-ref) form) form)
      :type (rebase/rewrite-type-references form resolve-ref)
      :fn-type (:fn-type (rebase/rewrite-references {:fn-type form} resolve-ref))
      :map (if (map? form) (update-vals form #(rebase/rewrite-type-references % resolve-ref)) form)
      form)))


(defn- declaration-kind
  [definition]
  (some #(when (contains? definition %) %) [:union :map :type :refine :list :fn-type]))


(defn- field-membership?
  [rows owner position field type-id]
  (let [slot-id (ids/slot-id owner field)
        member-id (ids/fn-slot-id owner slot-id)
        slot (get rows slot-id)
        member (get rows member-id)]
    (and (uuid? type-id) (= :slot (:kind slot)) (= (name field) (:name slot))
         (= type-id (:type-fn-id slot)) (true? (:required slot))
         (nil? (:description slot)) (nil? (:source-slot-id slot))
         (= :fn-slot (:kind member)) (= owner (:fn-id member))
         (= slot-id (:slot-id member)) (= position (:position member)))))


(defn- record-body
  [id form row children type-id]
  (let [by-id (into {} (map (juxt :id identity)) children)]
    (when-not (and (map? form) (seq form) (every? simple-keyword? (keys form))
                   (map? row) (nil? (:constraint row)) (empty? (:parent-ids row))
                   (not-any? row [:base-fn-id :element-fn-id :return-type-fn-id :input-type-fn-id
                                  :anonymous-hash :expects-effects :lambda-params])
                   (= (* 2 (count form)) (count children) (count by-id)))
      (reject! :named-record-evidence-required id))
    (doseq [[position [field type]] (map-indexed vector form)]
      (when-not (field-membership? by-id id position field
                                   (let [slot (get by-id (ids/slot-id id field))
                                         revision (history/resolve-token (history/token slot))]
                                     (if (and revision (= (type-id type) (type-id (:after revision))))
                                       (type-id (:before revision))
                                       (type-id type))))
        (reject! :named-record-evidence-required id)))
    form))


(defn- checked-row-index
  [owner code expected actual]
  (let [index #(into {} (map (juxt :id identity)) %)
        rows (index actual)]
    (when-not (and (= (count rows) (count actual) (count expected))
                   (migration/same-edn? (index expected) rows))
      (reject! code owner))
    rows))


(defn- compound-record-field?
  [type]
  (or (types/fn-type? type) (and (map? type) (not (records/type-spec-map? type)))))


(defn- compound-record
  [id form declaration definition prepared type-id named-ids]
  (let [original (parse/parse-prepared-module (assoc prepared :fn-defs [definition]))
        expected (:declaration-records (precise/record-declaration definition original (:name->id prepared)))
        rows (checked-row-index id :named-record-evidence-required expected declaration)
        by-id (group-by :id declaration)
        owner (get rows id)]
    (when-not (and (= :fn (:kind owner)) (empty? (:parent-ids owner))
                   (not-any? owner [:anonymous-hash :base-fn-id :input-type-fn-id :return-type-fn-id :element-fn-id
                                    :lambda-params :expects-effects]))
      (reject! :named-record-evidence-required id))
    (letfn [(field-id
              [type nested?]
              (cond
                (types/fn-type? type)
                (let [fk (records/resolve-type-ref type named-ids)]
                  (when (rich/callable-field? by-id fk type named-ids) fk))

                (compound-record-field? type)
                (let [shape-hash (ids/shape-hash type)
                      fk (ids/anonymous-fn-id shape-hash)]
                  (when (and (= shape-hash (:anonymous-hash (rows fk))) (members? fk type true)) fk))

                :else
                (let [fk (type-id type)]
                  ;; Nested records have no field receipt for an erased collection.
                  (when-not (and nested? (precise/erased-primitive? type fk)) fk))))
            (members?
              [owner-id shape nested?]
              (and (seq shape) (every? simple-keyword? (keys shape))
                   (every? identity
                           (map-indexed (fn [position [field type]]
                                          (field-membership? rows owner-id position field (field-id type nested?)))
                                        shape))))]
      (when-not (members? id form false) (reject! :named-record-evidence-required id))
      {:row owner :body form})))


(defn- prepared-record-body
  [id form row children type-id definition prepared]
  (let [original-rows (filterv #(contains? #{:fn :slot :fn-slot} (:kind %))
                               (parse/parse-prepared-module (assoc prepared :fn-defs [definition])))
        adapted (precise/record-declaration definition original-rows (:name->id prepared))]
    (if (empty? (:precise-fields adapted))
      (record-body id form row children type-id)
      (do
        ;; The original authored schema and old ABI must first satisfy the
        ;; same record proof. Candidate rows never supply their own authority.
        (record-body id form (first original-rows) (rest original-rows) type-id)
        (when-not (migration/same-edn? (:declaration-records adapted) (into [row] children))
          (reject! :named-record-evidence-required id))
        form))))


(defn- named-callable
  [id form rows definition prepared]
  (let [original (parse/parse-prepared-module (assoc prepared :fn-defs [definition]))
        expected (persisted/encode-rows original (:name->id prepared) (:namespace definition))
        owner (get (checked-row-index id :named-callable-evidence-required expected rows) id)]
    (when-not (and (= :fn (:kind owner)) (nil? (:anonymous-hash owner))
                   (empty? (:parent-ids owner))
                   (not-any? owner [:base-fn-id :element-fn-id :return-type-fn-id :input-type-fn-id]))
      (reject! :named-callable-evidence-required id))
    {:row owner :body (records/fn-type-declaration form)}))


(defn- refinement-body
  [id {:keys [base constraint] :as form} row children]
  (let [base-id (if (= [:list :any] base)
                  (ids/primitive-fn-id :sequence)
                  (get (ids/primitive-fn-ids) base))
        by-id (into {} (map (juxt :id identity)) children)]
    (when-not (and (or (= #{:base} (set (keys form)))
                       (and (= #{:base :constraint} (set (keys form))) (vector? constraint)))
                   (= 2 (count children) (count by-id)) (uuid? base-id)
                   (= base-id (:base-fn-id row)) (migration/same-edn? constraint (:constraint row))
                   (empty? (:parent-ids row)) (nil? (:return-type-fn-id row))
                   (nil? (:element-fn-id row)) (nil? (:anonymous-hash row))
                   (field-membership? by-id id 0 :value base-id))
      (reject! :named-refinement-evidence-required id))
    (declaration/type-row-alias-body {:refine form})))


(defn- list-body
  [id element row children type-id]
  (let [element-id (when (keyword? element) (type-id element))
        by-id (into {} (map (juxt :id identity)) children)]
    (when-not (and (uuid? element-id) (= element-id (:element-fn-id row))
                   (nil? (:constraint row)) (empty? (:parent-ids row))
                   (not-any? row [:base-fn-id :return-type-fn-id :input-type-fn-id
                                  :anonymous-hash :expects-effects :lambda-params])
                   (= 2 (count children) (count by-id))
                   (field-membership? by-id id 0 :items (ids/primitive-fn-id :sequence)))
      (reject! :named-list-evidence-required id))
    [:list element]))


(defn named-id-index
  "Index named types once per prepared source snapshot. Binding proposals
   may change arguments, while the names and declaration kinds stay fixed."
  [name->id declarations]
  (into {} (filter (fn [[_ id]] (declaration-kind (get declarations id)))) name->id))


(defn lookup
  "Build a memoized reader of verified named type declarations. Resolve only
   through the package's prepared names, checking the original and row by UUID."
  [{:keys [prepared declarations named-type-ids]} plan-entry]
  (let [name->id (:name->id prepared)
        named-ids (if named-type-ids @named-type-ids (named-id-index name->id declarations))
        type-id (fn [type]
                  (when (format/collection-with-record-leaves? #(or (types/primitive? %) (uuid? (get named-ids %))) type)
                    (let [id (if (keyword? type)
                               (or (get (ids/primitive-fn-ids) type) (get named-ids type))
                               (records/resolve-type-ref type named-ids))]
                      (when (and (uuid? id) (descriptor/stored-source-type? type id named-ids)) id))))]
    (memoize
      (fn [type]
        (let [id (get name->id type)
              definition (get declarations id)
              kind (declaration-kind definition)]
          (when kind
            (let [{:keys [verification v2 source]} (plan-entry id)
                  form (get-in v2 [:source kind])
                  normalized-form (normalize-form kind form name->id (:namespace definition))
                  [first-row & children :as rows] (:declaration-records v2)
                  checked (cond
                            (= :fn-type kind) (named-callable id normalized-form rows definition prepared)
                            (and (= :type kind) (map? normalized-form) (some compound-record-field? (vals normalized-form)))
                            (compound-record id normalized-form rows definition prepared type-id named-ids))
                  row (or (:row checked) first-row)
                  body (case kind
                         :fn-type (:body checked)
                         :type (or (:body checked) (prepared-record-body id normalized-form row children type-id definition prepared))
                         :refine (refinement-body id form row children)
                         :list (list-body id normalized-form row children type-id)
                         :union (union-body normalized-form id type-id)
                         :map (let [{:keys [key value]} normalized-form]
                                (when-not (and (map? normalized-form) (= #{:key :value} (set (keys normalized-form)))
                                               (every? #(and (keyword? %) (uuid? (type-id %))) [key value]))
                                  (reject! :named-dictionary-evidence-required id))
                                [:map key value]))
                  declared-name (:name definition)
                  ns-name (:namespace definition)
                  qualified (keyword ns-name (name declared-name))]
              (when-not (and (= :authored-source-equivalent verification) (contains? #{declared-name qualified} type)
                             (= id (ids/fn-id ns-name declared-name) (:id row)) (= :fn (:kind row))
                             (= ns-name (:namespace source) (:namespace-id row)) (= declared-name (:name source))
                             (= (name declared-name) (:name row))
                             (migration/same-edn? form (get source kind)) (migration/same-edn? normalized-form (get definition kind))
                             (case kind
                               :type (= (vec (keys form)) (vec (keys (:type source))) (vec (keys (:type definition))))
                               (:fn-type :refine :list) true
                               (and (empty? children)
                                    (migration/same-edn? (:constraint (first (persisted/encode-rows [{:constraint body}] name->id ns-name)))
                                                         (:constraint row)))))
                (reject! (case kind :type :named-record-evidence-required :union :named-union-evidence-required
                               :map :named-dictionary-evidence-required :fn-type :named-callable-evidence-required
                               :refine :named-refinement-evidence-required
                               :list :named-list-evidence-required) id))
              {:id id :kind kind :body body :row row :rows rows
               :origin (merge {:namespace ns-name :name declared-name kind form} (select-keys source [:source-file]))})))))))


(defn- nested-type-names
  [type]
  (filter keyword? (tree-seq (comp seq shapes/child-types) shapes/child-types type)))


(defn- rule-aliases
  [frozen aliases]
  (reduce-kv (fn [frozen type-alias qualified]
               (let [id (get-in frozen [:alias-ids qualified])
                     prior (get-in frozen [:alias-ids type-alias])]
                 (when-not (and (simple-keyword? type-alias) (qualified-keyword? qualified) (uuid? id)
                                (or (nil? prior) (= id prior)))
                   (reject! :rule-type-source-required id))
                 (-> frozen (assoc-in [:aliases type-alias] (get-in frozen [:aliases qualified]))
                     (assoc-in [:alias-ids type-alias] id))))
             frozen aliases))


(defn- alias-body
  [frozen id]
  (some (fn [[name body]] (when (= id (get-in frozen [:alias-ids name])) body)) (:aliases frozen)))


(defn- union-constraints
  [frozen]
  (keep (fn [[id origin]]
          (when (:union origin)
            (alias-body frozen id)))
        (:type-origins frozen)))


(defn evidence
  ([entries resolve-named] (evidence entries resolve-named {}))
  ([entries resolve-named aliases] (evidence entries resolve-named aliases []))
  ([entries resolve-named aliases rule-types]
   (let [forms (concat rule-types
                       (mapcat (fn [{:keys [contract source configurations]}]
                                 (concat [(:return-type source)] (map :type (:fields contract))
                                         (keep :type (vals configurations))))
                               (vals entries)))]
     (loop [pending (into (vec (mapcat nested-type-names forms)) (vals aliases))
            seen #{}
            frozen {:aliases {} :alias-ids {} :fns {} :type-rows {} :type-origins {}}]
       (if-let [name (peek pending)]
         (if-let [{:keys [id body row rows origin]} (when-not (contains? seen name) (resolve-named name))]
           (recur (into (pop pending) (nested-type-names body)) (conj seen name)
                  (cond-> (-> frozen (assoc-in [:aliases name] body) (assoc-in [:alias-ids name] id)
                              (update :fns into (into {} (comp (filter #(= :fn (:kind %))) (map (juxt :id identity))) rows))
                              (assoc-in [:type-rows id] rows) (assoc-in [:type-origins id] origin))
                    (or (map? body) (and (:refine origin) (nil? (:constraint row))))
                    (assoc-in [:type-bodies id] body)
                    (map? body)
                    (update :source-field-types merge
                            (into {} (for [field rows :when (= :slot (:kind field))
                                           :let [field-name (keyword (:name field)) type (get body field-name)]
                                           :when (and (= (:id field) (ids/slot-id id field-name)) (some? type) (not (keyword? type)))]
                                       [[(:id field) (:type-fn-id field)] type])))))
           (recur (pop pending) (conj seen name) frozen))
         (let [frozen (rule-aliases frozen aliases)]
           (context/call-with-types frozen
                                    #(doseq [[id origin] (:type-origins frozen)
                                             :when (or (:union origin) (:map origin))]
                                       (expansion/assert-finite! (alias-body frozen id))))
           frozen))))))


(defn checked-expression
  "Check known literal shapes against frozen unions and records. A collection
   hole cannot stand for an unrelated union member and a partial map literal
   cannot supply an absent required field. Preserve prior obligations."
  [ctx check]
  (let [origins (vals (:type-origins ctx))
        unions (context/call-with-types ctx
                                        #(into #{} (map types/resolve-alias) (union-constraints ctx)))
        records (into #{} (keep :type) origins)]
    (if (and (empty? records) (empty? unions))
      check
      (let [mismatch (memoize (fn [expected]
                                (condp types/type-any? expected
                                  (fn [type] (some #(= type (types/resolve-alias %)) records)) :named-record-mismatch
                                  unions :named-union-mismatch
                                  nil)))]
        (fn [{:keys [expression expected actual address] :as request}]
          (let [proof (check request)
                expected (types/resolve-alias expected)
                reason (mismatch expected)]
            (cond
              (or (nil? actual) (nil? reason)
                  (if (= :value (:kind expression))
                    (empty? (literals/diff-value-against-type (:value expression) expected))
                    (types/subtype? actual expected))) proof
              (and (not= :value (:kind expression))
                   (types/type-any? #(or (#{:any :jsonb} %) (types/type-var? %)) actual))
              (assoc proof :status :deferred :reason :runtime-type-obligation)
              :else (throw (ex-info "Input does not match the frozen source type"
                                    {:type :types/check-failed :reason reason :address address})))))))))
