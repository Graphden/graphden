(ns graphden.input.source-restored-input
  "Offline evidence for the original caller cell read by an environment initializer."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]
    [graphden.input.signatures :as-alias signatures]
    [graphden.input.source-read-checks :as reads]
    [graphden.packages.records.ids :as ids]))


(defn initializer-field
  [writer]
  (keyword (str "_initializer_" writer)))


(defn caller-input
  [owner field anchor binding row producer certificate]
  (let [slot (:slot-id binding)
        path [(:id row)]
        reader [[owner path] [slot]]
        raw [(ids/slot-id owner field)]
        edge {:name anchor :from [[owner []] (:target-path row)] :origin-fn-id owner
              :binding-id (:id row) :target-fn-id (:ref-fn-id row) :source-legacy-slot slot}
        declared (get-in producer [:public-input :routes [field]])
        signature (get-in producer [:scopes [] :signature])
        present (get signature ::signatures/optional-identity)]
    (when (and (= #{[] [field]} (set (keys (get-in producer [:public-input :routes]))))
               (= :input-field (:kind declared)) (= slot (:origin-field-id declared))
               (= [[(:fn-id producer) []] [slot]] (:address declared)) (true? (:whole-bindable? declared))
               (boolean? (:required-now? declared)) (= (:required-now? declared) (:required declared))
               (= (:type declared) (:completion-type declared) (or (:type present) (:return signature)))
               (or (nil? present) (= (:address declared) (:source present))))
      {:field field :type (:completion-type declared) :required false
       :reader (merge (select-keys certificate [:snapshot-id :source-path :owner-parents])
                      {:field-owner (:fn-id producer) :public-path [anchor field] :address reader
                       :nested-reader? true :restored? true :source-names [field] :edges [edge]
                       :row (rows/normalize {:kind :input-binding :id (migration/derived-id :forwarded-field owner path slot)
                                             :fn-id owner :scope-path path :target-path [slot] :expression-kind "projection"
                                             :value-present false :projection-scope-path [] :projection-path raw})})})))


(defn source-anchors?
  "Relate both generated declarations and the caller projection to the one
   original unary input. Private names derive from the original writer UUID."
  [owner source {:keys [caller row field source-field slot-id type]} anchors readers original-public]
  (if caller
    (let [[writer raw & more] anchors
          [projection & others] (filter :restored? readers)
          computed (initializer-field (:id row))]
      (and (= computed field (:field writer))
           (or (= [source-field] (:lambda-params source))
               (and (:public-identity caller) (= (:public-identity caller) original-public)
                    (= (:lambda-params source) (:lambda-params original-public))))
           (= source-field (:source-field writer) (:field caller) (:field raw)) (not (contains? raw :source-field))
           (= (:type caller) (:type raw)) (= type (:type writer))
           (boolean? (:required caller)) (= (:required raw) (:required caller)) (not (contains? writer :required))
           (= (:authored raw) (:authored writer)) (nil? (:expression raw)) (empty? more)
           (= [computed source-field] (:public-path projection)) (empty? others)
           (= [[owner [(:id row)]] [slot-id]] (:address projection))
           (= [source-field] (:source-names projection))))
    (and (nil? source-field) (not-any? #(or (:source-field %) (contains? % :required)) anchors))))


(defn verified-paths
  "Expose only the caller input. Every independently observed producer check
   remains, with at most its same declared guard at the new projection."
  [producer after {:keys [field caller row slot-id]} checks]
  (let [owner (:fn-id after)
        id (:id row)
        name (:field caller)
        scope [owner [id]]
        addr [scope [slot-id]]
        raw [[owner []] [(ids/slot-id owner name)]]
        bound (reads/binding-at after addr)
        route (get-in after [:public-input :routes [name]])
        original (get-in producer [:public-input :routes [name]])
        physical (descriptor/find-node (get-in producer [:scopes [] :configured-contract]) [slot-id])
        required (set checks)
        installed (set (filter #(= id (first (second (:scope %)))) (:obligations after)))]
    (when (and (every? installed required)
               (every? #(or (required %) (and (reads/field-read? %) (= addr (:address %))
                                              (= (:type caller) (:expected-type %)) (empty? (:additional-types %)))) installed)
               (= :projection (get-in bound [:reference :mode])) (= raw (get-in bound [:reference :source]))
               (= (:type caller) (:completion-type original) (:completion-type route))
               (= raw (:address route)) (= :input-field (:kind route)) (false? (:required-now? route)) (false? (:required physical))
               (or (true? (get-in bound [:reference :callback-only?]))
                   (let [public (:public-identity caller)]
                     (and public (= id (:binding-id public))
                          (= (:ref-fn-id row) (:target-fn-id public))
                          (= name (:field public)) (= (:type caller) (:type public))
                          (= #{(:address original)}
                             (into #{} (map #(vector [(:fn-id producer) []] [(:slot-id %)])) (:supplied public))))))
               (= (:fn-id producer) (:ref-fn-id row) (get-in after [:scopes [id] :fn-id]))
               (not (get-in after [:public-input :routes [field]])))
      #{[name]})))


(defn original-slot
  [graph snapshot [owner prefix :as callback] positional {:keys [target parameter]}]
  (let [[scope [field]] target
        callee (get-in graph [:scopes prefix :fn-id])
        [original & more] (keep (fn [[id label]] (when (= label parameter) id)) positional)]
    (cond
      (contains? positional field) field
      (and (= scope callback) (= 1 (count (second target))) (uuid? original) (empty? more)
           (= field (ids/slot-id callee parameter)))
      (let [writer (ids/binding-id callee original)
            row (get-in snapshot [:bindings writer])
            computed [callback (:target-path row)]
            read-at [owner (conj prefix writer)]
            projection [read-at [original]]
            bound (get-in graph [:public-input :bindings computed])
            installed (get-in graph [:public-input :bindings projection])
            source-id (migration/derived-id :forwarded-field callee [writer] original)]
        (when (and (= callee (:fn-id row)) (= [] (:scope-path row)) (uuid? (:ref-fn-id row))
                   (= computed [callback [(ids/slot-id callee (initializer-field writer))]])
                   (= :value (get-in bound [:reference :mode])) (= writer (:binding-id bound))
                   (= (:ref-fn-id row) (get-in graph [:scopes (second read-at) :fn-id]))
                   (= source-id (:binding-id installed)) (= :projection (get-in installed [:reference :mode]))
                   (= target (get-in installed [:reference :source])))
          original)))))
