(ns graphden.input.binding-domains
  "Persist closed structural field overrides whose original primitive FK erases
   their domain. The local input type owns the receipt and the physical binding
   row remains authoritative for its identity, address and FK."
  (:require
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as records]
    [graphden.types.core :as types]
    [graphden.types.field-receipt :as receipt]))


(def ^:private primitive-ids (set (vals (ids/primitive-fn-ids))))


(defn- reject!
  [code id]
  (throw (ex-info "Persisted binding domain disagrees with its declaration"
                  {:type :input/binding-domain :code code :id id})))


(defn- digest
  [address]
  (ids/digest-hex "SHA-256" (migration/canonical-edn address)))


(defn- entry
  [{:keys [fn-id id scope-path target-path type-override-fn-id]} domain]
  (let [data [(str fn-id) (str id) (mapv str scope-path) (mapv str target-path) (str type-override-fn-id) domain]]
    (conj data (digest data))))


(defn- erased-configuration?
  [{:keys [type type-override-fn-id]}]
  (and (or (= :never type)
           (and (vector? type) (contains? #{:list :map :union :tuple :refine} (first type))))
       (contains? primitive-ids type-override-fn-id)
       (not (types/type-any? (some-fn types/fn-type? types/type-var?) type))))


(defn authored
  [owner bindings configurations encode-type]
  (when-let [policies (seq (filter erased-configuration? (vals configurations)))]
    (let [by-address (into {} (map #(vector [(:scope-path %) (:target-path %)] %)) bindings)]
      (mapv (fn [{:keys [type type-override-fn-id row address target-path]}]
              (let [scope (if address (second (first address)) [])
                    bound (get by-address [scope target-path])]
                (when-not (and (= owner (:fn-id bound)) (= type-override-fn-id (:type-override-fn-id bound))
                               (or (nil? row) (= row bound)))
                  (reject! :binding-type-address-mismatch (:id row)))
                (entry bound (encode-type type))))
            (sort-by (juxt (comp str :address) (comp str :target-path)) policies)))))


(defn storage-declarations
  "Materialize physical rows from the verified declaration and its parsed policies."
  [{:keys [input-type-id declaration-records binding-domains]}]
  (if (seq binding-domains)
    (let [owner (some #(when (= input-type-id (:id %)) %) declaration-records)
          prior (:constraint owner)]
      (when-not (and (= :fn (:kind owner)) (not-any? owner [:base-fn-id :element-fn-id :input-type-fn-id :return-type-fn-id])
                     (empty? (:parent-ids owner))
                     (or (nil? prior) (= {} prior) (and (receipt/receipt? prior) (not (receipt/binding-domains? prior)))))
        (reject! :binding-type-owner-required input-type-id))
      (mapv #(if (= input-type-id (:id %))
               (assoc % :constraint [receipt/binding-tag (vec (second prior)) binding-domains]) %) declaration-records))
    declaration-records))


(defn- index
  "Validate every persisted domain against its owner and frozen binding row,
   including domains on bindings with no executable readers."
  [{:keys [fns fields bindings]}]
  (reduce-kv
    (fn [by-binding input-id input]
      (reduce (fn [result {:keys [owner id scope target fk domain] :as proof}]
                (let [row (some-> (get bindings id) rows/normalize)
                      physical (when row (entry row domain))]
                  (when-not (and (= input-id (:id input) (get-in fns [owner :input-type-fn-id]))
                                 (= owner (get-in fns [owner :id]))
                                 (not-any? input [:base-fn-id :element-fn-id :input-type-fn-id :return-type-fn-id])
                                 (empty? (:parent-ids input))
                                 (= [owner scope target fk] ((juxt :fn-id :scope-path :target-path :type-override-fn-id) row))
                                 (= (:digest proof) (peek physical))
                                 (contains? primitive-ids fk) (= fk (records/resolve-type-ref domain {}))
                                 (every? #(= % (get-in fields [% :id])) target) (not (contains? result [id fk])))
                    (reject! :binding-type-receipt-mismatch id))
                  (assoc result [id fk] domain)))
              by-binding (receipt/bindings (:constraint input)))) {} fns))


(defn with-index
  [ctx]
  (assoc ctx ::source (select-keys ctx [:fns :bindings :fields]) ::types (index ctx)))


(defn stored-type
  "An updated editor/replay snapshot must validate against its own rows."
  [ctx key]
  (let [source (::source ctx)]
    (get (if (and source (every? #(identical? (get ctx %) (get source %)) [:fns :bindings :fields]))
           (::types ctx)
           (index ctx)) key)))
