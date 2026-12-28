(ns graphden.input.metadata
  "Monotonic field policy overlays over the shared resolved descriptor."
  (:require
    [graphden.input.binding-domains :as domains]
    [graphden.input.context :as context]
    [graphden.input.core :as input]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.inheritance :as inheritance]
    [graphden.input.lookup-abi :as lookup-abi]
    [graphden.input.rows :as rows]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.types.check.markers :as markers]
    [graphden.types.core :as types]
    [graphden.types.expansion :as expansion]
    [graphden.types.field-receipt :as receipt]
    [graphden.types.validator :as validator]))


(defn- open-text-dictionary?
  [type]
  (and (types/map-type? type)
       (every? (fn [operand]
                 (and (types/union-type? operand)
                      (some #{:text} (types/union-members operand))
                      (every? #(or (= :text %) (types/type-var? %)) (types/union-members operand))))
               [(types/map-key type) (types/map-val type)])))


(defn- data-domain?
  [type]
  (when-not (types/type-any? #(or (types/fn-type? %) (#{:fn :fn-ref} %)) type)
    (try
      (validator/build type)
      true
      (catch clojure.lang.ExceptionInfo e
        (when-not (= :types/unsupported-validator (:type (ex-data e))) (throw e))
        false))))


(defn asserted-read-type
  "Return a physical pin's data domain for inference, retaining its read guard.
   Metadata policy acceptance does not prove that the producer's value fits."
  [node {:keys [address binding-id expected-type expression reference]} actual]
  (let [proof (get-in node [:metadata-proofs binding-id])
        field (descriptor/find-node (:configured-contract node) (second address))]
    (when (and (= :ref (:kind expression)) (= :value (:mode reference))
               (uuid? binding-id) (= binding-id (:binding-id proof))
               (= address (:address proof))
               (not (types/contains-marker? actual))
               (or (and (= :accepted (:type-policy proof))
                        (or (= :checked (:status proof))
                            (and (= :deferred (:status proof)) (= :runtime-type-obligation (:reason proof))))
                        (uuid? (:type-override-fn-id proof))
                        (= (:type-override-fn-id proof) (:type-id field))
                        (= expected-type (:asserted-type proof) (:type field))
                        (or (types/subtype? expected-type actual)
                            (and (types/map-type? actual) (types/map-type? expected-type)
                                 (types/subtype? actual expected-type))
                            ;; A guarded lookup may return nil. A pin on
                            ;; the selected branch checks the dictionary
                            ;; when the consumer demands it.
                            (and (= [:map :keyword :any] expected-type)
                                 (= :deferred (:status proof))
                                 (or (= :null actual)
                                     (and (types/union-type? actual)
                                          (= #{:null (types/strip-null actual)} (set (types/union-members actual)))
                                          (types/record-type? (types/strip-null actual))
                                          (types/subtype? (types/strip-null actual) expected-type)))))
                        (data-domain? expected-type))
                   (and (= :checked (:status proof))
                        (or (and (= :any actual) (types/refine-type? expected-type) (= :int (types/refine-base expected-type)))
                            (and (= [:map :text :text] expected-type)
                                 (types/union-type? actual) (every? open-text-dictionary? (types/union-members actual)))))))
      expected-type)))


(defn native-pin-instance
  "Prove a physical data pin's closed TYPE instance at one native argument.
   References retain their read assertion; supplied/projected inputs retain
   their own schema guards. Neither source mode nor value inference changes."
  [node scope path target]
  (let [address [scope path]
        field (descriptor/find-node (:configured-contract node) path)
        [proof & more] (filter #(= address (:address %)) (vals (:metadata-proofs node)))
        entry (get-in node [:bindings address])
        type (:type field)
        policy-row (:policy-row proof)
        reference (:reference entry)
        expression (:expression entry)]
    (when (and (empty? more) (= :accepted (:type-policy proof)) (uuid? (:binding-id proof))
               (= (:binding-id proof) (:id policy-row)) (= (:fn-id node) (:fn-id policy-row))
               (= path (:target-path policy-row)) (= [] (:scope-path policy-row))
               (= (:type-override-fn-id proof) (:type-override-fn-id policy-row))
               (or (nil? entry) (= (:binding-id entry) (:binding-id proof)))
               (or (= :checked (:status proof))
                   (and (= :deferred (:status proof)) (= :runtime-type-obligation (:reason proof))))
               (uuid? (:type-override-fn-id proof)) (= (:type-override-fn-id proof) (:type-id field))
               (= type (:asserted-type proof)) (data-domain? type)
               (or (nil? entry)
                   (= type (asserted-read-type node entry (:actual-type reference)))
                   (and (= :projection (:kind expression) (:mode reference))
                        (= scope (:scope expression) (first (:source reference)))
                        (= (:path expression) (second (:source reference)))
                        (= type (:actual-type reference)
                           (:type (descriptor/find-node (:configured-contract node) (:path expression)))))))
      (variables/explicit-type-instance target type))))


(defn- prefix?
  [a b]
  (and (<= (count a) (count b)) (= a (subvec b 0 (count a)))))


(defn- validate-seals!
  [ctx rows]
  (let [lineage (memoize #(set (inheritance/declaration-order ctx %)))]
    (doseq [seal (filter #(true? (:terminal %)) rows)
            row rows
            :let [seal-use (or (:origin-use-path seal) [])
                  row-use (or (:origin-use-path row) [])
                  later? (if (= seal-use row-use)
                           (and (not= (:origin-fn-id seal) (:origin-fn-id row))
                                (contains? (lineage (:origin-fn-id row)) (:origin-fn-id seal)))
                           (prefix? row-use seal-use))]
            :when (and later?
                       (input/paths-overlap? (:target-path seal) (:target-path row)))]
      (context/reject! :terminal-seal {:binding-id (:id row) :seal-id (:id seal)}))))


(defn- declared-jsonb-lookup?
  [ctx scope node row expected actual witness]
  (when (and (= :jsonb actual witness) (= (:type-override-fn-id row) (ids/primitive-fn-id :jsonb))
             (= "projection" (:expression-kind row)) (= [(:id node)] (:target-path row))
             (lookup-abi/jsonb-get-collection-type? expected))
    (let [signature (get-in ctx [:signatures (or (:origin-fn-id row) (first scope))])]
      (and (= :key (:lookup-mode signature))
           (= (:target-path row) (:path (lookup-abi/collection-argument signature 'a)))))))


(defn- narrow-type
  [ctx node row scope check-expression substitution]
  (if-let [type-id (:type-override-fn-id row)]
    (let [source-key [(:id row) type-id]
          stored (when-let [domain (domains/stored-type ctx source-key)]
                   (types/resolve-alias (receipt/decode domain #(:type (descriptor/resolve-descriptor ctx %)) (constantly nil))))
          source (get (:source-binding-types ctx) source-key)
          _ (when (and stored source (not= stored (types/resolve-alias source)))
              (context/reject! :source-annotation-type-mismatch {:binding-id (:id row)}))
          witness (or stored source)
          override (if witness
                     (do
                       (expansion/assert-finite! witness)
                       (let [unchanged? (and (= type-id (:type-id node)) (= (:type node) (types/resolve-alias witness)))]
                         (when-not (or unchanged? (descriptor/stored-source-type? witness type-id (:alias-ids ctx)))
                           (context/reject! :source-annotation-type-mismatch {:binding-id (:id row)}))
                         (if unchanged?
                           node
                           (variables/descriptor-in-scope
                             scope (descriptor/resolve-descriptor (assoc-in ctx [:type-bodies type-id] witness) type-id)))))
                     (variables/descriptor-in-scope scope (descriptor/resolve-descriptor ctx type-id)))
          expected (types/resolve substitution (:type node))
          actual (:type override)
          address [scope (:target-path row)]
          variables? (or (types/type-any? types/type-var? expected)
                         (types/type-any? types/type-var? actual))]
      (when-not (markers/preserved? expected actual)
        (context/reject! :marker-stripping {:address address}))
      (when (and (not variables?) (not (types/subtype? actual expected)))
        (context/reject! :type-widening {:address address}))
      {:node (merge (dissoc node :fields :alternatives) override)
       :proof (cond
                (declared-jsonb-lookup? ctx scope node row expected actual witness)
                {:status :checked :substitution substitution}
                check-expression
                (check-expression {:address address :expected expected :actual actual
                                   :expression {:kind :type} :substitution substitution})
                :else {:status :deferred :reason :type-checker-required :substitution substitution})})
    {:node node :proof {:status :checked :substitution substitution}}))


(defn- with-default-source
  [node row [owner :as scope]]
  (if (rows/default-source? row)
    (let [source [[owner (into (or (:origin-use-path row) []) (:projection-scope-path row))]
                  (:projection-path row)]
          previous (:default-source node)]
      (when (or (and (:fields node) (not (and (types/record-type? (:type node))
                                              (not-any? :fields (:fields node)))))
                (and (contains? node :default)
                     (not (and (nil? (:default node)) (false? (:required node)) (not= :any (:type node))
                               (not (types/type-any? types/type-var? (:type node)))
                               (types/subtype? :null (:type node)))))
                (and previous (not= previous source)))
        (context/reject! :conflicting-field-default {:address [scope (:target-path row)]}))
      (assoc (dissoc node :default) :default-source source))
    node))


(defn- check-public-names!
  [contract]
  (doseq [{:keys [fields]} (tree-seq :fields :fields contract)
          :let [names (map #(or (some-> (:public-name %) keyword) (:name %)) fields)]
          :when (not= (count names) (count (set names)))]
    (context/reject! :ambiguous-public-input {})))


(defn apply-overlays
  "Apply declared and inherited metadata before checking occupancy. Required
   flags only strengthen; type overrides use existing subtype/unification
   primitives. Terminal rows lock overlapping paths against other origins."
  [ctx contract rows {:keys [scope declaration-order check-expression]}]
  (validate-seals! ctx rows)
  (let [rows (remove #(and (:public-root %)
                           (or (not= (first scope) (:origin-fn-id %))
                               (seq (:origin-use-path %)))) rows)
        rank (zipmap declaration-order (range))
        ordered (sort-by (juxt #(get rank (:origin-fn-id %) Long/MAX_VALUE)
                               #(count (:target-path %)) (comp str :id)) rows)
        result (reduce
                 (fn [{:keys [contract substitution] :as result} row]
                   (doseq [flag [:required :terminal]]
                     (when-not (or (nil? (get row flag)) (boolean? (get row flag)))
                       (context/reject! :invalid-field-policy {:binding-id (:id row) :policy flag})))
                   (let [path (:target-path row)
                         node (descriptor/node-at contract path {:scope scope :binding-id (:id row)})
                         _ (when (and (:required node) (false? (:required row)))
                             (context/reject! :required-widening {:address [scope path]}))
                         {:keys [node proof]} (narrow-type ctx node row scope check-expression substitution)
                         _ (when-not (contains? #{:checked :deferred} (:status proof))
                             (context/reject! :invalid-checker-result {:address [scope path]}))
                         updated (with-default-source
                                   (merge node (into {} (filter (comp some? val))
                                                     (select-keys row [:required :terminal :description :public-name :public-root])))
                                   row scope)]
                     (-> result
                         (assoc :contract (descriptor/update-node contract path (constantly updated))
                                :substitution (:substitution proof))
                         (cond-> (:type-override-fn-id row) (assoc-in [:proofs (:id row)] (cond-> (assoc proof :address [scope path] :binding-id (:id row)
                                                                                                         :type-override-fn-id (:type-override-fn-id row)
                                                                                                         :asserted-type (:type node)
                                                                                                         :policy-row (select-keys row [:id :fn-id :origin-fn-id :scope-path :target-path :type-override-fn-id]))
                                                                                            (or (= :checked (:status proof))
                                                                                                (and (= :deferred (:status proof)) (= :runtime-type-obligation (:reason proof))))
                                                                                            (assoc :type-policy :accepted)))))))
                 {:contract contract :substitution {} :proofs {}} ordered)]
    (when (some :public-name rows) (check-public-names! (:contract result)))
    result))
