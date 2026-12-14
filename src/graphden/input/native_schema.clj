(ns graphden.input.native-schema
  "Recover a trusted native ABI's rich types from exact physical erasures.
   These execution views never change persisted rows or nominal field IDs."
  (:require
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as records]
    [graphden.types.core :as types]
    [graphden.types.field-receipt :as receipt]
    [graphden.types.nominal :as nominal]))


(defn- body
  [type]
  (cond
    (types/marker-type? type) (recur (types/marker-inner type))
    (types/refine-type? type) (recur (types/refine-base type))
    :else type))


(defn- canonical-type-id?
  [ctx type-id rich]
  (or (= type-id (records/resolve-type-ref rich (:alias-ids ctx)))
      (when (and (types/fn-type? rich) (= 5 (count rich)) (= :unknown (types/fn-execution rich)))
        ;; Derive abbreviated spellings from the trusted full ABI, never by
        ;; normalizing an untrusted row's arbitrary aliases or nested types.
        (let [candidates (cond-> [(subvec rich 0 4)]
                           (= :any (types/fn-effects rich)) (conj (subvec rich 0 3)))
              stored (some-> (get-in ctx [:fns type-id :constraint]) nominal/decode-variables)]
          (some (fn [candidate]
                  (and (= stored candidate)
                       (= type-id (records/resolve-type-ref candidate (:alias-ids ctx)))))
                candidates)))))


(defn compatible?
  "Require the parser's canonical physical FK for every reconstructed type.
   Equal rich bodies do not authorize a different nominal physical alias."
  [ctx node rich]
  (try
    (let [type-id (:type-id node)
          physical (descriptor/resolve-descriptor ctx type-id)
          structural (body rich)]
      (and (canonical-type-id? ctx type-id rich)
           (= (:type node) (:type physical))
           (if (types/record-type? structural)
             (and (= (set (keys structural)) (set (map :name (:fields physical))))
                  (every? (fn [field]
                            (and (= (:id field) (ids/slot-id type-id (:name field)))
                                 (compatible? ctx field (get structural (:name field)))))
                          (:fields physical)))
             true)))
    (catch clojure.lang.ExceptionInfo _ false)))


(defn schema
  [base fields args return-id return-type]
  {:fields (into {} (map (fn [field]
                           [(:id field) {:type-id (:type-id field) :physical (:type field)
                                         :rich (get args (:name field)) :binder-owner base}])) fields)
   :returns {[base return-id] return-type}})


(defn execution-context
  "Install only schema receipts produced by native implementation validation."
  [ctx implementations]
  (reduce (fn [ctx {:keys [native-schema]}]
            (if native-schema
              (-> ctx (update ::fields merge (:fields native-schema))
                  (update ::returns merge (:returns native-schema))
                  (update ::input-links merge (:input-links native-schema)))
              ctx)) ctx (vals implementations)))


(defn- rich-node
  [node rich]
  (let [structural (body rich)
        node (assoc (dissoc node :alternatives) :type rich)]
    (cond-> node
      (:fields node) (update :fields #(mapv (fn [field] (rich-node field (get structural (:name field)))) %))
      (types/union-type? structural) (assoc :alternatives (vec (types/union-members structural))))))


(defn- borrowed-nullable-id?
  [ctx contract field {:keys [type-id physical rich binder-owner]}]
  (let [declaration (:type-id contract)
        domain [:union :null :uuid]]
    (and (uuid? declaration) (types/type-var? rich) (= :any physical)
         (= type-id (ids/primitive-fn-id :any) (:type-id field))
         (= domain (:type field))
         (not= declaration (get-in ctx [:fns binder-owner :input-type-fn-id]))
         (some #(= [(:id field) type-id domain] ((juxt :field-id :type-id :type) %))
               (receipt/entries (get-in ctx [:fns declaration :constraint]))))))


(defn input-contract
  "Apply the validated ABI field view to base and unchanged inherited fields."
  [ctx contract]
  (reduce (fn [contract field]
            (if-let [{:keys [type-id physical rich] :as abi} (get-in ctx [::fields (:id field)])]
              (cond
                (borrowed-nullable-id? ctx contract field abi)
                contract

                (and (= type-id (:type-id field))
                     (or (= physical (:type field))
                         ;; An inherited member can retain the original physical view of a revised native field.
                         (and (= physical rich)
                              (= (:type (descriptor/resolve-descriptor ctx type-id)) (:type field)))))
                (descriptor/update-node contract [(:id field)] #(rich-node % rich))

                :else (context/reject! :native-field-schema-mismatch {:field-id (:id field)}))
              contract)) contract (:fields contract)))


(defn separate-borrowed-binders
  "Keep native binders shared within their declaration. A borrowed field's
   type variables are independent of variables declared in the receiving
   function's inheritance chain."
  [ctx declaration-order fields]
  (let [local (set declaration-order)]
    (mapv (fn [field]
            (let [{:keys [binder-owner rich]} (get-in ctx [::fields (:id field)])]
              (if (and binder-owner (not (local binder-owner)) (types/type-any? types/type-var? rich))
                (variables/descriptor-in-scope [binder-owner []] field)
                field)))
          fields)))


(defn return-type
  [ctx {:keys [id return-type-fn-id]}]
  (get-in ctx [::returns [id return-type-fn-id]]))


(defn hidden-input-fields
  "Native fields replaced by an identity-checked local port declaration."
  [ctx owner]
  (set (vals (get-in ctx [::input-links owner]))))
