(ns graphden.input.stored-implementations
  "Match branch-resolved stored callables with explicit trusted native ABIs."
  (:require
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.inheritance :as inheritance]
    [graphden.input.list-constructor :as lists]
    [graphden.input.native-input-links :as native-inputs]
    [graphden.input.native-schema :as native]
    [graphden.input.record-constructor :as constructor]
    [graphden.input.signatures :as signatures]
    [graphden.packages.native-abi :as native-abi]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.field-history :as history]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.field-receipt :as receipt]))


(defn boot-native-roots
  "Resolve the native implementations owned by this boot and visible in the frozen graph."
  [base-implementations frozen]
  (let [signatures (::owned/native-signatures (meta base-implementations))
        builders (::owned/list-implementations (meta base-implementations))]
    (into (into {} (filter (fn [[id _]] (and (get-in frozen [:fns id]) (owned/owned-fn-id? id)))) builders)
          (keep (fn [[id {:keys [name]}]]
                  (when-let [signature (get signatures id)]
                    (let [impl (get base-implementations (keyword name))]
                      (when (owned/owned-impl? id impl)
                        [id {:impl impl :signature signature}])))))
          (:fns frozen))))


(defn- root-id
  [ctx owner]
  (let [roots (filterv #(empty? (get-in ctx [:fns % :parent-ids]))
                       (inheritance/declaration-order ctx owner))
        executable (remove #(constructor/record-row? ctx %) roots)]
    (cond
      (= 1 (count roots)) (first roots)
      (= 1 (count executable)) (first executable)
      :else (context/reject! :multiple-implementation-roots {:fn-id owner}))))


(defn- revised-native-field?
  "resolve-contract has verified the field's membership and physical FK.
   Recover the ABI only from the branch-local revision of this native port."
  [ctx base input-type field expected]
  (when (= expected (:type field))
    (some (fn [{:keys [field-id type-id type]}]
            (when (and (= (:id field) field-id (ids/slot-id base (:name field)))
                       (= type-id (:type-id field)))
              (let [revision (history/resolve-token type)]
                (and (= field-id (:id revision)) (= expected (types/resolve-alias (:after revision)))))))
          (receipt/entries (get-in ctx [:fns input-type :constraint])))))


(defn- matching-record-storage?
  [{:keys [type-id fields] actual :type} expected]
  (or (= expected actual)
      (and (= [:list :any] expected) (= :sequence actual)
           (= (ids/primitive-fn-id :sequence) type-id))
      (and (types/record-type? expected) (types/record-type? actual)
           (= (set (keys expected)) (set (map :name fields)))
           (every? (fn [field]
                     (and (= (:id field) (ids/slot-id type-id (:name field)))
                          (matching-record-storage? field (get expected (:name field)))))
                   fields))))


(defn- abbreviated-callback-list?
  "Before normalization a four-part callback in a list stored the
   sequence FK. Require the exact boot argument and its erased shape."
  [ctx physical node rich]
  (when (and (types/list-type? rich) (= :sequence (:type node))
             (= (:id node) (get-in physical [:arguments (:name node) :field-id]))
             (uuid? (:id node)))
    (let [elem (types/list-elem rich)]
      (and (types/fn-type? elem) (= 5 (count elem)) (= :unknown (types/fn-execution elem))
           (native/compatible? ctx node [:list (subvec elem 0 4)])))))


(defn- compatible-abi-node?
  [ctx physical node rich]
  (or (native/compatible? ctx node rich)
      (and physical
           (or (matching-record-storage? node rich)
               (abbreviated-callback-list? ctx physical node rich)
               (when-let [receipt (get-in physical [:nested-fields (:type-id node)])]
                 (let [fields (:fields node)]
                   (and (types/record-type? rich)
                        (= (set (keys rich)) (set (keys receipt)))
                        (native-abi/matches-fields? receipt fields)
                        (every? (fn [field] (compatible-abi-node? ctx physical field (get rich (:name field)))) fields))))
               ;; Boot can retain the original physical FK of a union member,
               ;; for example :sequence for a nullable list. The receipt pins
               ;; that FK and the member still proves the stored body. Use the
               ;; whole trusted union for checking and execution.
               (and (types/union-type? rich)
                    (some #(native/compatible? ctx node %) (types/union-members rich)))))))


(defn- implementation
  [ctx trusted base]
  (let [{:keys [input-type-fn-id return-type-fn-id name]} (get-in ctx [:fns base])
        {:keys [signature impl ordered-fields input-id return-id memberships]} (get trusted base)]
    (when-not (and (uuid? input-type-fn-id) (uuid? return-type-fn-id)
                   (= base (:fn-id signature))
                   (if ordered-fields
                     (and (= input-id input-type-fn-id) (= return-id return-type-fn-id)
                          (= memberships (into #{} (map (juxt :id :slot-id :position)) (get-in ctx [:members input-id]))))
                     (and (string? name) (= (keyword name) (:name signature))))
                   (map? (:args signature)) (set? (:effects signature)) (fn? impl))
      (context/reject! :implementation-signature-required {:fn-id base}))
    (when-not (signatures/local-type-rules? signature)
      (context/reject! :rule-signature-view-required {:fn-id base}))
    (let [fields (:fields (descriptor/resolve-contract ctx base))
          args (into {} (map (juxt :name :type)) fields)
          expected (update-vals (:args signature) types/resolve-alias)
          return-node (descriptor/resolve-descriptor ctx return-type-fn-id)
          expected-return (types/resolve-alias (:return signature))
          physical (:physical-abi signature)
          physical? (and physical (native-abi/matches? physical fields return-type-fn-id))
          compatible? (partial compatible-abi-node? ctx (when physical? physical))
          exact? (and (= args expected) (= (:type return-node) expected-return))
          reconstruct? (and (not exact?)
                            (or ordered-fields physical?
                                (every? #(= (:id %) (ids/slot-id base (:name %))) fields))
                            (= (set (keys args)) (set (keys expected)))
                            (every? (fn [field]
                                      (let [required-type (get expected (:name field))]
                                        (or (compatible? field required-type)
                                            (revised-native-field? ctx base input-type-fn-id field required-type)))) fields)
                            (compatible? return-node expected-return))]
      (when-not (and (or (nil? physical) physical?)
                     (or (nil? ordered-fields) (= ordered-fields (mapv (juxt :id :name :required) fields)))
                     (or exact? reconstruct?))
        (context/reject! :implementation-signature-mismatch {:fn-id base}))
      (cond-> {:base-fn-id base :root-entry signature :impl impl
               :argument-paths (into {} (map (fn [{:keys [name id]}] [name [id]])) fields)}
        (or reconstruct? (and exact? physical? (some #(types/type-any? types/type-var? %) (vals expected))))
        (assoc :argument-declarations (into {} (map (fn [field] [(:name field) (assoc field :type (get expected (:name field)))])) fields)
               :native-schema (native/schema base fields expected return-type-fn-id expected-return))))))


(defn- implementation-owners
  [{:keys [fns bindings] :as ctx} owner]
  (let [;; An input schema can carry defaults valid only on its owning
        ;; declaration. Resolve a record constructor only at a callable use.
        targets (into (into #{owner} (mapcat :parent-ids) (vals fns))
                      (keep (fn [{:keys [expression-kind ref-fn-id resolver-fn-id value-present]}]
                              (case expression-kind
                                "ref" ref-fn-id
                                "value" (when value-present resolver-fn-id)
                                nil)))
                      (vals bindings))]
    (keep (fn [[id row]]
            (when (or (:input-type-fn-id row) (and (targets id) (constructor/record-row? ctx id))) id))
          fns)))


(defn resolve-closure
  "Resolve all stored callable IDs in a frozen input closure. The caller
   supplies implementations and signatures by trusted base UUID. Definitions
   and row identities come from the same authorized snapshot as its bindings."
  [ctx owner trusted]
  (when-not (or (get-in ctx [:fns owner :input-type-fn-id]) (constructor/record-row? ctx owner))
    (context/reject! :missing-input-contract {:fn-id owner}))
  (context/call-with-types
    ctx
    (fn []
      (let [owners (implementation-owners ctx owner)
            resolve-base (memoize #(or (constructor/implementation ctx %) (lists/implementation ctx %) (implementation ctx trusted %)))]
        (into {} (map (fn [id]
                        [id (native-inputs/implementation ctx id (inheritance/declaration-order ctx id)
                                                          (resolve-base (root-id ctx id)))])) owners)))))
