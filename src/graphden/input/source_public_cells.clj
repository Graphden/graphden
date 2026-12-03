(ns graphden.input.source-public-cells
  "Ordinary graph cells preserving an original optional public value."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.input.format :as format]
    [graphden.input.lookup-abi :as lookup-abi]
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.types.core :as types]))


(defn plan
  "Derive the complete source recipe from an independently checked original
   receipt. Absence has a value only when the original reader walk proved it."
  [_source owner {:keys [field type required omitted-nil?] :as receipt}]
  (when (and (false? required) omitted-nil? (not (contains? receipt :default))
             (not (types/subtype? :null type)))
    (let [name (keyword (str "_public_value_" (ids/slot-id owner field)))
          body {:parent :core.collections/get
                :input {:raw {:type :any :required false}}
                :bind {:coll [:value {}] :key [:value nil] :default [:project [:raw]]}}]
      {:field name :type :any :present-type type :expression [:ref body]
       :raw-projection {:public-path [name :raw] :source-names [field]}})))


(defn proposal
  "Apply only independently recomputed cell plans to a capture proposal.
   Original reader addresses and bindings are retained; only their source cell
   changes. The raw public field and its exact original domain stay intact."
  [draft readers plans]
  (let [by-field (into {} (map #(vector (first (get-in % [:raw-projection :source-names])) %)) plans)]
    (reduce
      (fn [proposed {:keys [public-input? public-path source-names]}]
        (if-let [cell (when public-input? (by-field (first source-names)))]
          (assoc-in proposed [:bind public-path] [:project [(:field cell)]])
          proposed))
      (reduce (fn [proposed {:keys [field expression raw-projection]}]
                (when (or (contains? (:input proposed) field) (contains? (:bind proposed) field)
                          (contains? (:bind proposed) (:public-path raw-projection))
                          (contains? (:configure proposed) [field])
                          (contains? (:configure proposed) (:public-path raw-projection)))
                  (throw (ex-info "Existing public value cell" {:code :public-cell-already-declared})))
                (-> proposed
                    (assoc-in [:input field] {:type :any :required true})
                    (assoc-in [:bind field] expression)
                    (assoc-in [:bind (:public-path raw-projection)] [:project (:source-names raw-projection)])))
              draft plans)
      readers)))


(defn materialized-readers
  [owner readers plans]
  (let [by-field (into {} (map #(vector (first (get-in % [:raw-projection :source-names])) %)) plans)]
    (mapv (fn [{:keys [public-input? source-names] :as reader}]
            (if-let [cell (when public-input? (by-field (first source-names)))]
              (-> reader (assoc :source-public-names source-names :source-names [(:field cell)])
                  (assoc-in [:row :projection-path] [(ids/slot-id owner (:field cell))])) reader)) readers)))


(defn certificate
  [owner {:keys [field helper-id writer-row raw-projection]}]
  (let [edge {:from [[owner []] (:target-path writer-row)] :name field :origin-fn-id owner
              :binding-id (:id writer-row) :target-fn-id helper-id}]
    (assoc raw-projection :field-owner helper-id :edges [edge] :nested-reader? true
           :address [[owner (:scope-path (:row raw-projection))] (:target-path (:row raw-projection))])))


(defn resolved-plan
  "Resolve anonymous identity through the original prepared reference index,
   exactly as the normal module parser does. Public source recipes carry no
   authority to select a different native parent."
  [names source owner cell-plan]
  (let [body (second (:expression cell-plan))
        origin (format/inline-origin body)
        parent (parse/normalize-ref (:parent origin) names (:namespace source))
        _ (when-not (= (ids/fn-id "core.collections" :get) (get names parent))
            (throw (ex-info "Missing original GET declaration" {:code :public-cell-get-required})))
        helper (assoc (parse/inline-declaration (assoc origin :parent parent) [(:name source) (:field cell-plan)] (:namespace source))
                      :args {:raw {:type :any :required false} :coll {:value {}} :key {:value nil}})
        helper-id (ids/fn-id (:namespace source) (:name helper))
        writer (ids/binding-id owner (ids/slot-id owner (:field cell-plan)))
        raw (ids/slot-id helper-id :raw)]
    (-> cell-plan (assoc :helper-id helper-id :helper-source helper
                         :writer-row (rows/normalize {:kind :input-binding :id writer :fn-id owner :scope-path []
                                                      :target-path [(ids/slot-id owner (:field cell-plan))]
                                                      :expression-kind "ref" :ref-fn-id helper-id :value-present false}))
        (assoc-in [:raw-projection :row]
                  (rows/normalize {:kind :input-binding :id (migration/derived-id :forwarded-field owner [writer] raw)
                                   :fn-id owner :scope-path [writer] :target-path [raw]
                                   :expression-kind "projection" :value-present false
                                   :projection-scope-path []
                                   :projection-path [(ids/slot-id owner (first (get-in cell-plan [:raw-projection :source-names])))]})))))


(defn demanded-read?
  "The checked original native consumer may demand an optional alias. A proved
   optional value cell retains absence independently of that native demand."
  [receipt reader graph {:keys [address required]}]
  (let [[scope] address
        node (get-in graph [:scopes (second scope)])
        native (into #{} (map #(vector scope %)) (vals (get-in node [:signature-source :argument-paths])))
        consumers (filter (fn [[at entry]]
                            (and (native at) (= :projection (get-in entry [:reference :mode]))
                                 (= address (get-in entry [:reference :source])))) (:bindings node))]
    (and (:omitted-nil? receipt) (false? (:required reader)) (true? required)
         (seq consumers)
         (every? (fn [[[_ path] _]] (true? (:required (descriptor/find-node (:configured-contract node) path)))) consumers))))


(defn retained?
  "Validate the exact new ordinary GET cells from the checked stored graph.
   Type and presence are inferred from the retained public input projection."
  [after plans]
  (let [owner (:fn-id after)]
    (every?
      (fn [{:keys [present-type helper-id writer-row raw-projection]}]
        (let [at [[owner []] (:target-path writer-row)]
              scope [owner [(:id writer-row)]]
              node (get-in after [:scopes (second scope)])
              signature (:signature node)
              abi (:signature-source node)
              base (ids/fn-id "core.collections" :get)
              paths (:argument-paths abi)
              operand #(get-in node [:bindings [scope (% paths)]])
              raw [scope (:target-path (:row raw-projection))]
              projected (get-in node [:bindings raw])
              source [[owner []] (:projection-path (:row raw-projection))]
              source-field (descriptor/find-node (get-in after [:scopes [] :configured-contract]) (second source))]
          (and (= helper-id (:fn-id node))
               (= {:kind :ref :fn-id helper-id} (get-in after [:scopes [] :bindings at :expression]))
               (= (:id writer-row) (get-in after [:scopes [] :bindings at :binding-id]))
               (= :value (get-in after [:scopes [] :bindings at :reference :mode]))
               (= :any (:type (descriptor/find-node (get-in after [:scopes [] :configured-contract]) (second at))))
               (= base (:base-fn-id abi) (get-in abi [:root-entry :fn-id]))
               (lookup-abi/collection-argument (:root-entry abi) 'a) (= #{} (get-in abi [:root-entry :effects]))
               (= (into {} (map #(vector % [(ids/slot-id base %)])) [:coll :key :default]) paths)
               (= {:kind :value :value {}} (:expression (operand :coll)))
               (= {:kind :value :value nil} (:expression (operand :key)))
               (= {:kind :projection :scope scope :path (second raw)} (:expression (operand :default)))
               (= :projection (get-in projected [:reference :mode])) (= source (get-in projected [:reference :source]))
               (= (:id (:row raw-projection)) (:binding-id projected))
               (= present-type (:type source-field) (get-in projected [:reference :actual-type])
                  (get-in signature [:graphden.input.signatures/optional-identity :type]))
               (false? (:required source-field)) (not (contains? source-field :default)) (nil? (:default-source source-field))
               (= raw (get-in signature [:graphden.input.signatures/optional-identity :source]))
               (= (types/make-union [:null present-type]) (:return signature))))) plans)))
