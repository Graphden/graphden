(ns graphden.input.source-callback-instances
  "Install an original private unary callable domain at its positional allocation."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.conditional-reads :as conditional]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]
    [graphden.input.source-env-routes :as env]
    [graphden.input.source-legacy-readers :as readers]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(defn- private-argument
  [graph owner argument roots]
  (let [{native :base-fn-id root :root-entry} (get-in graph [:scopes [] :signature-source])
        port (get-in root [:args argument])
        variable (when (types/fn-type? port) (some-> port types/fn-args first val))]
    (when (and (= owner (:fn-id graph)) (= root (get roots native)) (= (meta root) (meta (get roots native)))
               (= 1 (count (types/fn-args port))) (types/type-var? variable)
               (= variable (types/fn-ret port)) (not-any? root [:return-type-rule :slot-types-rule :nav-types-rule])
               (not-any? #(types/type-any? #{variable} %)
                         (conj (vec (vals (dissoc (:args root) argument))) (:return root))))
      {:binder variable :port port})))


(defn instance
  [prepared roots context graph call argument {:keys [primary witness]}]
  (let [owner (:fn-id call) target (:ref-fn-id call)
        [[_ path] [slot :as fields]] (:target primary)
        declaration (descriptor/find-node (get-in graph [:scopes path :declared-contract]) fields)
        [reader & others] (filter #(= [target [] [] slot (:parameter primary)] ((juxt :fn-id :uses :callbacks :slot-id :name) %)) witness)]
    (when (and (= [(:id call)] path) (= [slot] fields) reader (empty? others) (types/type-var? (:type declaration))
               (= (:parameter primary) (:name declaration)) (= (ids/primitive-fn-id :any) (:type-id declaration)))
      (when-let [{:keys [binder port]} (private-argument graph owner argument roots)]
        (let [original (readers/owner-index prepared owner)
              physical (get-in original [:slot-map slot])
              [native & alternatives] (env/native-reader-slots original reader)
              target-base (:id (lookups/root-fn target (:fn-map original) original))
              abi (get roots target-base)
              names (filter #(= native (ids/slot-id target-base %)) (keys (:args abi)))
              [name & other-names] names
              facts (when name
                      (readers/original-reader-type original prepared
                                                    (into {} (map (juxt :fn-id identity)) (vals (:defs-by-name prepared)))
                                                    roots reader))
              field-id (migration/derived-id :forwarded-field owner path slot)
              native-address [[owner path] [native]]]
          (when (and (= physical (get-in context [:fields slot])) (= slot (:id physical))
                     (= native (:source-slot-id physical)) (= (:type-id declaration) (:type-fn-id physical))
                     (empty? alternatives) name (empty? other-names) (= target-base (:fn-id abi) (ids/fn-id (:namespace abi) (:name abi)))
                     (= (:type declaration) (:type facts) (get-in abi [:args name]))
                     (= (:target primary) (get-in graph [:scopes path :bindings native-address :reference :source]))
                     (= :projection (get-in graph [:scopes path :bindings native-address :reference :mode]))
                     (empty? (get-in graph [:scopes path :metadata-proofs])) (not (contains? (:bindings context) field-id)))
            {:binder binder :port port :native-address native-address
             :row (rows/normalize {:kind :input-binding :id field-id :fn-id owner :org-id (get-in context [:fns owner :org-id])
                                   :scope-path path :target-path [slot] :type-override-fn-id (:type-id declaration) :value-present false})}))))))


(defn- source-types
  [before after address {:keys [binder port native-address]}]
  (let [old (get-in before [:scopes [] :bindings address :expected-type])
        new (get-in after [:scopes [] :bindings address :expected-type])
        domain (val (first (types/fn-args old)))]
    (when (and (not (types/type-any? types/marker-type? domain))
               (= old (types/resolve {binder domain} port)) (= new (types/resolve {binder :any} port)))
      {native-address [domain :any] address [old new]})))


(defn- selected-domains
  [after]
  (let [first-id (ids/fn-id "core.collections" :first)]
    (into {}
          (for [[path node] (:scopes after) [_ {:keys [binding-id selected-read-type] :as selection}] (:bindings node)
                :when (and selected-read-type (= selected-read-type (conditional/selected-read-type after nil path selection)))
                :let [t (or (first (remove #{:null} (types/union-members selected-read-type))) selected-read-type)
                      child (conj path binding-id) at [[(:fn-id after) child] [(ids/slot-id first-id :coll)]]
                      expected (get-in after [:scopes child :bindings at :expected-type])
                      member (first (remove #{:null} (types/union-members expected)))]
                :when (and (types/list-type? member) (types/type-var? (types/list-elem member))
                           (= expected (types/make-union [:null member])))]
            [at [(types/make-union [:null [:list t]]) expected]]))))


(defn checks-retained?
  [before after address evidence]
  (when-let [types (source-types before after address evidence)]
    (let [changed (merge types (selected-domains after))
          checks (set (:obligations after))]
      (every? (fn [{:keys [address expected-type kind trigger] :as old}]
                (or (checks old)
                    (let [[prior now] (get changed address)]
                      (and (= [:value-type :field-read] [kind trigger]) prior (= expected-type prior)
                           (checks (assoc old :expected-type now)))))) (:obligations before)))))
