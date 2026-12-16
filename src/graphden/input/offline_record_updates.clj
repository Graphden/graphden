(ns graphden.input.offline-record-updates
  "Recover the nullable keyword row passed to the package write guard."
  (:require
    [graphden.input.offline-reference-type :as reference-type]
    [graphden.packages.records.ids :as ids]))


(def ^:private crud (partial ids/fn-id "web.crud"))
(def ^:private versioned (partial ids/fn-id "storage.versioned"))
(def ^:private storage (partial ids/fn-id "storage.pg"))
(def ^:private guard (crud :pkg-write-guard-reason))
(def ^:private reader (crud :_update-record-type-pkg-reason))
(def ^:private port (ids/slot-id guard :row))
(def ^:private result-type (ids/fn-id "core.refinements" :nullable-keyword-map))


(defn- same-query?
  [graph row]
  (let [rows (crud :_update-record-type-fn-rows)
        identities (crud :_update-record-type-fn-identities)
        resolve-rows (versioned :resolve-fn-rows)
        input (versioned :ResolveVersionedRowsInput)
        first-id (ids/fn-id "core.collections" :first)
        parents #(get-in graph [:fn-map % :parent-ids])
        binding (fn [id op field] (get-in graph [:binding-by-fn-slot [id (ids/slot-id op field)]]))]
    (and (= [guard] (parents reader))
         (= "fn" (:value (binding reader guard :entity-type)))
         (= row (crud :_update-record-type-fn-row) (:ref-fn-id (binding reader guard :row)))
         (= [first-id] (parents row))
         (= rows (:ref-fn-id (binding row first-id :coll)))
         (= [resolve-rows] (parents rows))
         (= [(versioned :resolve-versioned-rows)] (parents resolve-rows))
         (= identities (:ref-fn-id (binding rows input :identities)))
         (= [(storage :storage-query-identities)] (parents identities))
         (= "fn" (:value (binding identities (storage :storage-query-identities) :entity-type)))
         (= :fn-id (:value (binding resolve-rows input :version-id-field)))
         (= (versioned :_resolve-fn-versions) (:ref-fn-id (binding resolve-rows input :version-rows)))
         (let [fields (:value (binding resolve-rows input :version-data-fields))]
           (and (vector? fields) (seq fields) (every? keyword? fields))))))


(defn replay
  "Preserve the missing-row case as well as the guard's physical row type."
  [source plan history trusted]
  (let [signature (get-in trusted [guard :signature])]
    (if (and (= [:union :null [:map :keyword :any]] (get-in signature [:args :row]))
             (= result-type (get-in signature [:physical-abi :arguments :row :type-id]))
             (= [:list [:map :keyword :any]] (get-in trusted [(storage :storage-query-identities) :signature :return])))
      (reference-type/replay source plan history trusted
                             {:reader reader :port port :writer (ids/binding-id reader port)
                              :result-type result-type :route (ids/fn-id "app.routes" :api-types-record-update)
                              :valid-type? #(contains? (:fns %) result-type)
                              :matches? same-query?})
      plan)))
