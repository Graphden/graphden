(ns graphden.packages.records.field-history
  "Published native and record field identity revisions. A slot in an older
   branch retains its original physical row. The revised declaration belongs
   to the owning branch's record or input contract."
  (:require
    [graphden.packages.records.ids :as ids]
    [graphden.types.core.shapes :as shapes]
    [graphden.types.nominal :as nominal]))


(defn- field
  [module owner field-name]
  (ids/slot-id (ids/fn-id module owner) field-name))


(def ^:private subtype-candidate (field "web.crud" :subtype? :candidate))
(def ^:private first-collection (field "core.collections" :first :coll))
(def ^:private contains-collection (field "core.collections" :contains? :coll))
(def ^:private every-predicate (field "core.hof" :every? :pred))
(def ^:private present-names (field "app.registry" :_anon-77360ac96318012a :present-names))


(def ^:private revisions
  {subtype-candidate {:before :type-expression :before-id (ids/fn-id "core.refinements" :type-expression)
                      :after [:union :null :type-expression]}
   first-collection {:before '[:list a] :after '[:union :null [:list a]]}
   contains-collection
   {:before '[:union :null [:map a :any] [:list :any]]
    :after '[:union :null [:map a :any] [:list :any] [:set :any]]
    :descriptions ["Collection to test. Nil treated as empty."
                   "Collection to test for a map key, vector index, or set member. Nil is empty."]}
   every-predicate
   {:before '[:fn {:item a} :any #{}]
    :after '[:union [:fn {:item a} :any #{}] [:set :any]]
    :descriptions ["Pure predicate callable." "Pure predicate or set invoked as a membership predicate."]}
   (field "core.hof" :every? :coll)
   {:before '[:list a] :after '[:union [:list a] [:set a]]}
   (field "web.crud" :_types-candidates-parsed-shape :allowed-effects)
   {:before [:union :null [:list [:union :keyword :null]]] :after [:union :null [:set [:union :keyword :null]]]}
   present-names
   {:before [:list :nullable-text] :after [:set :nullable-text] :source contains-collection}})


(defn vector-binding-type
  "Keep the original append semantics when the slot now also admits nil."
  [slot type]
  (or (shapes/vector-binding-type type)
      (let [{:keys [before after]} (revisions slot)]
        (when (and (= after type) (shapes/list-type? before)
                   (= [:union :null before] after))
          before))))


(def tag :graphden.input/field-abi-revision-v1)


(defn revision-id
  [{:keys [id source-slot-id]}]
  (if-let [own (revisions id)]
    (when (= source-slot-id (:source own)) id)
    (when (#{subtype-candidate first-collection contains-collection every-predicate} source-slot-id) source-slot-id)))


(defn token
  [row]
  (when (::logical-type (meta row)) [tag (str (revision-id row))]))


(defn revision-token?
  [form]
  (and (vector? form) (= tag (first form))))


(defn resolve-token
  [form]
  (when (revision-token? form)
    (let [[_ text] form
          id (when (string? text) (parse-uuid text))
          revision (revisions id)]
      (when-not (and revision (= form [tag (str id)]))
        (throw (ex-info "Invalid field ABI revision" {:type :types/field-receipt :code :invalid-field-abi-revision})))
      (assoc revision :id id))))


(defn logical-body
  [revision]
  (condp = (:id revision)
    subtype-candidate [:union :null [nominal/tag (str (ids/fn-id "core.refinements" :type-expression))]]
    present-names [:set [nominal/tag (str (ids/fn-id "core.refinements" :nullable-text))]]
    (:after revision)))


(defn revision
  [row]
  (revisions (revision-id row)))


(defn declared-field-id
  [row resolve-type]
  (let [field-revision (resolve-token (token row))]
    (if (and field-revision (= (:type-fn-id row) (resolve-type (:before field-revision))))
      (resolve-type (:after field-revision))
      (:type-fn-id row))))


(defn immutable-slot
  [row resolve-type]
  (if-let [{:keys [before after descriptions]} (when (= :slot (:kind row)) (revision row))]
    (if (= (:type-fn-id row) (resolve-type after))
      (with-meta (cond-> (assoc row :type-fn-id (resolve-type before))
                   (and descriptions (= (:id row) (revision-id row)) (= (:description row) (second descriptions))) (assoc :description (first descriptions)))
        (assoc (meta row) ::logical-type after))
      row)
    row))
