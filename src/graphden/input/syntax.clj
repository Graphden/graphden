(ns graphden.input.syntax
  "Explicit EDN expressions for structured inputs, independent of package IO.
   The caller supplies a frozen reference index and binding identity function.
   Literal contents are opaque; parsing never loads or executes a graph."
  (:require
    [graphden.input.core :as input]
    [graphden.input.format :as format]
    [graphden.input.list-builder :as builder]))


(defn- reject!
  [code path]
  (throw (ex-info "Invalid structured input expression"
                  {:type :input/invalid-syntax :code code :path path})))


(defn- field-index
  [node path]
  (when-not (contains? node :fields)
    (reject! :partial-record-required path))
  (into {} (map (juxt :name identity)) (:fields node)))


(declare ^:private parse-node)


(defn- parse-partial
  [node path form context]
  (let [fields (field-index node path)]
    (when-not (every? #(contains? fields %) (keys form))
      (reject! :unknown-field path))
    {:kind :partial
     :fields (into {}
                   (keep (fn [{:keys [id name] :as field}]
                           (when (contains? form name)
                             [id (parse-node field (conj path id) (get form name) context)])))
                   (:fields node))}))


(defn- parse-leaf
  [path form {:keys [name->id binding-id scope inline-at list-at list-inline-at root-contract installed-donors]}]
  (when-not (and (vector? form) (= 2 (count form)))
    (reject! :explicit-expression-required path))
  (let [[operator payload] form
        expression (case operator
                     :value {:kind :value :value payload}
                     :list-builder (if-let [trace (get list-at path)]
                                     (builder/reference-expression trace form name->id (get list-inline-at path) root-contract)
                                     (reject! :missing-list-construction path))
                     :project (if-let [{:keys [address public-path]} (get installed-donors path)]
                                (do
                                  (when-not (= payload public-path) (reject! :unsupported-projection path))
                                  {:scope (first address) :path (second address) :kind :projection})
                                (do
                                  (when-not (and (seq path) (format/local-projection? form))
                                    (reject! :unsupported-projection path))
                                  (let [source (input/resolve-address root-contract scope payload)]
                                    (when (= (first path) (first (:path source))) (reject! :projection-cycle path))
                                    (assoc (select-keys source [:scope :path]) :kind :projection))))
                     :ref (if-let [id (if (map? payload)
                                        (let [child (get inline-at path)]
                                          (when-not (= payload (:inline-body child))
                                            (reject! :unsupported-inline-declaration path))
                                          (:fn-id child))
                                        (and (keyword? payload) (get name->id payload)))]
                            {:kind :ref :fn-id id}
                            (reject! :unresolved-ref path))
                     (reject! :unknown-operator path))
        origin (binding-id scope path)]
    (when-not (some? origin)
      (reject! :binding-identity-required path))
    (assoc expression :binding-id origin)))


(defn- parse-node
  [node path form context]
  (if (map? form)
    (parse-partial node path form context)
    (parse-leaf path (if (coll? form) form [:value form]) context)))


(defn parse-expression
  "Normalize partial maps and [:value data]/[:ref name] into the binding AST.
   contract must be a resolved input descriptor. context supplies :name->id
   and :binding-id (fn [scope field-ID-path]), preserving migration origins.
   Bare scalars are literals (including keywords); refs are always explicit.
   Literal collections require [:value data], separate from partial maps.
   Run the result through bind-input for occupancy and identity validation."
  [contract scope form {:keys [name->id binding-id] :as context}]
  (when-not (and (some? scope) (map? name->id) (ifn? binding-id))
    (reject! :invalid-context []))
  (let [root (input/input-contract contract)]
    (parse-node root [] form (assoc context :scope scope :root-contract root))))


(declare ^:private emit-node)


(defn- emit-partial
  [node path expression context]
  (let [fields (:fields node)
        children (:fields expression)]
    (field-index node path)
    (when-not (and (map? children)
                   (every? (set (map :id fields)) (keys children)))
      (reject! :unknown-field path))
    (into (array-map)
          (keep (fn [{:keys [id name] :as field}]
                  (when (contains? children id)
                    [name (emit-node field (conj path id) (get children id) context)])))
          fields)))


(defn- emit-node
  [node path expression {:keys [id->name] :as context}]
  (case (:kind expression)
    :partial (emit-partial node path expression context)
    :value (if (contains? expression :value)
             [:value (:value expression)]
             (reject! :missing-value path))
    :projection (if-let [{:keys [address public-path]} (get-in context [:installed-donors path])]
                  (do
                    (when-not (= address ((juxt :scope :path) expression)) (reject! :unsupported-expression path))
                    [:project public-path])
                  (let [[id] (:path expression)
                        field (some #(when (= id (:id %)) %) (get-in context [:root-contract :fields]))]
                    (when-not (and field (= [id] (:path expression)) (= (:scope expression) (:scope context)))
                      (reject! :unsupported-expression path))
                    [:project [(:name field)]]))
    :ref (let [fragment (peek (get-in context [:list-at path :fragments]))
               child (get-in context [:inline-at path])
               ref-name (get id->name (:fn-id expression))]
           (cond
             fragment (do
                        (when-not (= (:builder-id fragment) (:fn-id expression)) (reject! :list-reference-mismatch path))
                        (builder/emit-fragment fragment id->name
                                               (into {} (map (juxt :id :name)) (get-in context [:root-contract :fields]))
                                               (get-in context [:list-inline-at path])))
             child (if (= (:fn-id child) (:fn-id expression))
                     [:ref (:inline-body child)]
                     (reject! :inline-reference-mismatch path))
             (keyword? ref-name) [:ref ref-name]
             :else (reject! :unresolved-ref path)))
    (reject! :unsupported-expression path)))


(defn emit-expression
  "Render an AST using public field/ref names from the same frozen context.
   Binding identities remain in the migration mapping, not literal payloads.
   Unsupported expressions fail rather than disappearing during export."
  [contract expression {:keys [id->name] :as context}]
  (when-not (map? id->name)
    (reject! :invalid-context []))
  (let [root (input/input-contract contract)]
    (emit-node root [] expression (assoc context :root-contract root))))
