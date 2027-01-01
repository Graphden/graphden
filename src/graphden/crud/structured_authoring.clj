(ns graphden.crud.structured-authoring
  "Server authorization for authoring structured graph inputs."
  (:require
    [graphden.crud.structured-run :as run]
    [graphden.input.access :as access]
    [graphden.input.authoring-principal :as principal]
    [graphden.input.inheritance :as inheritance]
    [graphden.input.migration :as migration]
    [graphden.input.read-view :as view]
    [graphden.input.signatures :as signatures]
    [graphden.input.stock-source :as stock]
    [graphden.input.storage :as input-storage]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as records]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tenancy]
    [graphden.versioning.storage.core :as vs]))


(defn- deny!
  []
  (throw (ex-info "Structured input editing is unavailable" {:type :authz/forbidden})))


(defn- same-fields?
  [{:keys [fields members]} base input]
  (let [original (get members base)
        projected (get members input)
        keys-of (juxt :id :slot-id :position)
        expected (map (fn [{:keys [id slot-id position]}]
                        [(migration/derived-id :membership base id) slot-id position]) original)]
    (and (seq original) (= (count original) (count projected))
         (every? (fn [{:keys [id slot-id]}]
                   (let [field (get fields slot-id)]
                     (and (string? (:name field)) (nil? (:source-slot-id field))
                          (= slot-id (records/slot-id base (:name field)))
                          (= id (records/fn-slot-id base slot-id)))))
                 original)
         (= (set expected) (set (map keys-of projected))))))


(defn- package-contract?
  [ctx frozen base]
  (let [root (get-in frozen [:fns base])
        input (:input-type-fn-id root)
        type-row (get-in frozen [:fns input])]
    (and input (= input (get (::owned/primitive-input-types (meta (:base-fns ctx))) base))
         (every? owned/owned-fn-id? (conj (map :type-fn-id (vals (:fields frozen))) base input))
         (empty? (:parent-ids root)) (:return-type-fn-id root)
         (= input (:id type-row)) (empty? (:parent-ids type-row))
         (not-any? #(some? (get type-row %)) [:return-type-fn-id :base-fn-id :element-fn-id :constraint])
         (same-fields? frozen base input))))


(defn- extension-contract?
  "Check the inherited declaration independently of the saved values.
   Walk only the authorized snapshot and verify the original donor.
   Return declarations and callback parameters do not change the inherited
   input identity. The compiler checks the signature before extension."
  [ctx frozen parent]
  (let [input (get-in frozen [:fns parent :input-type-fn-id])
        [base & derived] (try
                           (inheritance/declaration-order frozen parent)
                           (catch clojure.lang.ExceptionInfo error
                             (when-not (= :input/unresolved-contract (:type (ex-data error)))
                               (throw error))))]
    (and input base (package-contract? ctx frozen base)
         (every? (fn [id]
                   (let [{:keys [parent-ids input-type-fn-id] :as row} (get-in frozen [:fns id])]
                     (and (seq parent-ids) (= input input-type-fn-id)
                          (not (owned/owned-fn-id? id))
                          (not-any? #(some? (get row %)) [:base-fn-id :constraint])
                          (empty? (get-in frozen [:members id])))))
                 derived)
         (= input (get-in frozen [:fns base :input-type-fn-id]))
         (do
           (when-let [guard (:execute-guard ctx)]
             (doseq [id (cons base derived) :when (not= parent id)]
               (guard ctx id)))
           true))))


(defn- extendable?
  "Accept a composed template only from the verified installation. The
   caller's snapshot and execution guard still govern every dependency."
  [ctx frozen parent {:keys [analysis runnable] :as inspection}]
  (let [row (get-in frozen [:fns parent])
        catalog (or (:stock-source ctx) (:stock-application-source ctx))]
    (if (and catalog (seq (:parent-ids row)) (owned/owned-fn-id? parent))
      (try
        (stock/verify-authorized! catalog frozen)
        (and (uuid? (:input-type-fn-id row))
             (if inspection
               (and (:compiled-input? analysis) (= :checked (:status analysis)))
               (= :checked (:status (run/compiled-analysis ctx frozen parent)))))
        (catch clojure.lang.ExceptionInfo error
          (if (= :authz/forbidden (:type (ex-data error))) false (throw error))))
      (and (extension-contract? ctx frozen parent)
           (if (seq (:bindings frozen))
             (let [checked (or inspection (run/editor-input ctx frozen parent))]
               (or (some? (:runnable checked)) (run/authorable-partial? frozen (:analysis checked))))
             (or runnable (run/authorable-package-root? ctx frozen parent)))))))


(defn- child-call
  [storage phase child f]
  (input-storage/authorized-call storage {:operation :extend :phase phase :child child} f))


(defn root-extend-offer
  "An authenticated creation offer in the root namespace of this branch.
   Reuse only the authorized editor inspection of this frozen snapshot.
   The actual Extend rechecks the selected namespace and compiles inside its writer."
  [ctx storage frozen parent inspection]
  (when (and (:authenticated? (principal/current)) (vs/versioned-storage? storage)
             (extendable? ctx frozen parent inspection))
    (try
      (binding [vs/*enforce-require-merge?* true]
        (let [child {:id (random-uuid) :namespace-id nil :parent-ids [parent]
                     :input-type-fn-id (get-in frozen [:fns parent :input-type-fn-id])}]
          (child-call storage :check child #(writer/assert-creation-authorized! storage child (vs/current-branch-id storage)))))
      {:extend-available true :extend-namespace-id nil}
      (catch clojure.lang.ExceptionInfo error
        (case (:type (ex-data error))
          (:authz/forbidden :authz/branch-protected :branch/merge-required) nil
          (throw error))))))


(defn editable-input?
  "Admit a stored structured function to the checked input commands."
  [storage frozen owner]
  (let [{:keys [parent-ids return-type-fn-id input-type-fn-id]} (get-in frozen [:fns owner])]
    (and (:authenticated? (principal/current)) (vs/versioned-storage? storage)
         (not (owned/owned-fn-id? owner)) (or return-type-fn-id (seq parent-ids))
         (uuid? input-type-fn-id) (contains? (:fns frozen) input-type-fn-id))))


(defn first-parent-input
  "Derive an empty graph's first input with the same donor checks as Extend.
   Existing declarations, configured graphs and package identities are ineligible."
  [ctx storage frozen {:keys [id parent-ids] :as target} parents]
  (let [[parent & more] parents]
    (when (and parent (empty? more) (empty? parent-ids)
               (:authenticated? (principal/current)) (vs/versioned-storage? storage)
               (not (owned/owned-fn-id? id))
               (not-any? target [:input-type-fn-id :return-type-fn-id :base-fn-id :element-fn-id
                                 :constraint :anonymous-hash])
               (empty? (get-in frozen [:members id]))
               (not-any? #(= id (:fn-id %)) (vals (:bindings frozen)))
               (extendable? ctx frozen parent nil))
      (get-in frozen [:fns parent :input-type-fn-id]))))


(defn inherited-input-change
  "Only a plain extension borrows its contract from the parent. Removing
   the final edge restores an empty declaration. Never replace local types."
  [ctx storage frozen {:keys [id parent-ids input-type-fn-id] :as target} parents]
  (if-let [initial (first-parent-input ctx storage frozen target parents)]
    {:input-type-fn-id initial}
    (when (and (seq parent-ids) (not (next parents))
               (editable-input? storage frozen id)
               (not-any? target [:return-type-fn-id :base-fn-id :element-fn-id :constraint :anonymous-hash])
               (not= input-type-fn-id (get-in frozen [:fns (first parents) :input-type-fn-id]))
               (extension-contract? ctx frozen id)
               (or (empty? parents) (extendable? ctx frozen (first parents) nil)))
      {:input-type-fn-id (get-in frozen [:fns (first parents) :input-type-fn-id])})))


(defn structured-parents?
  [storage parents]
  (when (seq parents)
    (some :input-type-fn-id (vals (sp/read-entities storage :fn parents)))))


(defn assert-public-input!
  [entity data]
  (when (or (and (#{:fn :fn-version} entity) (contains? data :input-type-fn-id))
            (and (= :branch-merge entity) (contains? data :input-versions-materialized?))
            (and (#{:fn-slot :fn-slot-version} entity) (contains? data :input-default)))
    (deny!)))


(defn assert-parent-update!
  [storage entity id data]
  (when (and (= :fn entity) (contains? data :parent-ids)
             (or (:input-type-fn-id (sp/read-entity storage entity id))
                 (structured-parents? storage (:parent-ids data))))
    (deny!)))


(defn vault-native?
  "Vault operations require an installed implementation and its trusted declaration.
   Function rows and user-chosen labels alone cannot confer this capability."
  [{:keys [base-fns]} id]
  (let [{:keys [tags name effects return args]} (get (::owned/native-signatures (meta base-fns)) id)]
    (and (contains? tags :admin-only-vault)
         (= #{:network} effects)
         (= [:secret :text] return)
         (= 1 (count args))
         (owned/owned-impl? id (get base-fns name)))))


(defn vault-resolver
  "Resolve the unique trusted Vault reader from this boot's native declarations."
  [ctx]
  (let [signatures (::owned/native-signatures (meta (:base-fns ctx)))
        [id & others] (keep (fn [[id {:keys [tags]}]]
                              (when (and (contains? tags :admin-only-vault)
                                         (not (contains? tags :secret-shape))
                                         (vault-native? ctx id))
                                id))
                            signatures)]
    (when (and (uuid? id) (empty? others)) id)))


(defn inline-secret?
  "Only a single direct, resolver-backed Vault value is an inline secret."
  [ctx owner row]
  (and (= owner (:fn-id row)) (= "value" (:expression-kind row))
       (empty? (:scope-path row)) (= 1 (count (:target-path row)))
       (:value-present row) (string? (:value row))
       (not-any? #(some? (get row %)) [:type-override-fn-id :required :terminal :description])
       (uuid? (:resolver-fn-id row)) (= (:resolver-fn-id row) (vault-resolver ctx))))


(defn secret-field
  "The single secret input declared by an installed Vault leaf."
  [ctx parent]
  (let [{:keys [tags args physical-abi]} (get (::owned/native-signatures (meta (:base-fns ctx))) parent)
        [field type] (first args)]
    (when (and (contains? tags :secret-shape) (= [:secret :text] type)
               (vault-native? ctx parent))
      (get-in physical-abi [:arguments field :field-id]))))


(defn- secret-leaf-contract?
  [ctx frozen parent]
  (when-let [field (secret-field ctx parent)]
    (let [graph (run/compiled-analysis ctx frozen parent)
          routes (get-in graph [:public-input :routes])
          [[path route] & more] (seq (dissoc routes []))
          signature (get-in graph [:scopes [] :signature])]
      (and (= :checked (:status graph))
           (empty? (:bindings frozen))
           (contains? routes []) (empty? more) (= 1 (count path))
           (= [[parent []] [field]] (:address route))
           (= [:secret :text] (:type route) (:return signature))
           (= #{:network} (:effects signature))))))


(defn- child-declaration?
  [{:keys [expects-effects] :as data}]
  (and (every? #{:id :name :parent-ids :namespace-id :description :expects-effects} (keys data))
       (or (nil? expects-effects) (signatures/valid-declared-effects? expects-effects))))


(defn- shared-extension?
  "A diamond inherits one declaration and one implementation. Check the
   combined graph as well as each donor before writing the new edges."
  [ctx frozen {:keys [id parent-ids] :as child}]
  (let [proposed (assoc-in frozen [:fns id] child)]
    (and (extension-contract? ctx proposed id)
         (every? #(extendable? ctx frozen % nil) parent-ids)
         (if (seq (:bindings frozen))
           (= :checked (:status (run/compiled-analysis ctx proposed id)))
           (run/authorable-package-root? ctx proposed id)))))


(defn create!
  "Derive the child input inside the ordinary authorized writer."
  [ctx storage {:keys [parent-ids] :as data}]
  (assert-public-input! :fn data)
  (let [admin-secret? (true? (:_admin-secret-create data))
        data (dissoc data :_admin-secret-create)]
    (if (or admin-secret? (structured-parents? storage parent-ids))
      (let [[parent & more] parent-ids]
        (when-not (and (:authenticated? (principal/current)) (vs/versioned-storage? storage)
                       (or (empty? more) (and (not admin-secret?) (apply distinct? parent-ids)))
                       (child-declaration? data))
          (deny!))
        (let [frozen (view/collect-roots storage parent-ids (tenancy/browser-source-policy storage))
              input (get-in frozen [:fns parent :input-type-fn-id])
              id (or (:id data) (random-uuid))
              child (assoc data :id id :input-type-fn-id input)]
          (when-not (and (not (owned/owned-fn-id? id)) (not (contains? (:fns frozen) id))
                         (nil? (sp/read-entity (vs/unwrap storage) :fn id))
                         (cond
                           admin-secret? (secret-leaf-contract? ctx frozen parent)
                           (seq more) (shared-extension? ctx frozen child)
                           :else (extendable? ctx frozen parent nil)))
            (deny!))
          (binding [vs/*enforce-require-merge?* true access/*package-input-types* {id input}]
            (child-call storage :write child
                        #(do (writer/assert-creation-authorized! storage child (vs/current-branch-id storage))
                             (sp/create-entity storage :fn child))))))
      (sp/create-entity storage :fn data))))
