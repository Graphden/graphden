(ns graphden.input.source-rename
  "Source identities and directional type checks for inherited field renames."
  (:require
    [graphden.input.context :as context]
    [graphden.input.field-default :as field-default]
    [graphden.input.format :as format]
    [graphden.input.migration :as migration]
    [graphden.input.nullable-operands :as nullable]
    [graphden.input.source-lexical-rename :as lexical]
    [graphden.input.source-mapping :as mapping]
    [graphden.input.source-positional-type :as positional-type]
    [graphden.input.source-rich-types :as rich]
    [graphden.input.variables :as variables]
    [graphden.packages.records.field-history :as history]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.slot-resolution :as slots]
    [graphden.packages.records.types :as records]
    [graphden.packages.type-declaration :as type-declaration]
    [graphden.types.check.markers :as markers]
    [graphden.types.core :as types]
    [graphden.types.core.shapes :as shapes]
    [graphden.types.expansion :as expansion]))


(defn- type-declarations
  [definitions]
  (into {} (filter (fn [[_ definition]] (some definition [:type :list :map :union :refine]))) definitions))


(defn with-type-declaration-index
  "Keep the candidate type declarations for repeated source replay in one package."
  [{:keys [defs-by-name fn-defs] :as context}]
  (let [[source] (::type-declaration-index context)]
    (if (identical? defs-by-name source)
      context
      (assoc context ::type-declaration-index
             [defs-by-name (delay (type-declarations defs-by-name)) (frequencies (map :fn-id fn-defs))]))))


(defn- visible-aliases
  [{:keys [defs-by-name name->id fn-defs ::ambiguous-type-ids ::type-declaration-index]}]
  (let [[source declarations original-occurrences] type-declaration-index
        candidates (if (and declarations (identical? defs-by-name source))
                     @declarations
                     (type-declarations defs-by-name))
        occurrences (if (and original-occurrences (identical? defs-by-name source))
                      original-occurrences
                      (frequencies (map :fn-id fn-defs)))]
    (into {} (keep (fn [[ref d]]
                     ;; Variants normalize their alternatives at declaration time.
                     ;; Only retain bodies that can be frozen before expansion.
                     (when-not (types/primitive? ref)
                       (let [id (ids/fn-id (:namespace d) (:name d))]
                         (when (and (= id (get name->id ref) (:fn-id d id)) (< (get occurrences id 0) 2)
                                    (not (contains? ambiguous-type-ids id)))
                           (when-let [body (type-declaration/type-row-alias-body d)] [ref body]))))))
          candidates)))


(defn- known-type?
  "Check nested references before union normalization can absorb an unknown arm.
   Call only after bounded expansion has established acyclicity."
  [aliases t]
  (and (types/well-formed? t)
       (if-let [body (when (and (keyword? t) (not (types/primitive? t))) (get aliases t))]
         (known-type? aliases body)
         (every? (partial known-type? aliases) (types/child-types t)))))


(defn- closed-instance?
  [target actual]
  (some? (variables/explicit-type-instance target actual)))


(defn- source-pin?
  [snapshot target pin]
  (context/call-with-types
    snapshot
    (fn []
      (try
        (expansion/assert-finite! target)
        (expansion/assert-finite! pin)
        (let [expected (types/resolve-alias target)
              actual (types/resolve-alias pin)
              vars (filter types/type-var? (tree-seq #(seq (types/child-types %)) types/child-types expected))]
          (and (every? (partial known-type? (:aliases snapshot)) [target pin])
               (not (types/type-any? types/type-var? actual))
               (markers/preserved? expected actual)
               (or (and (= (count vars) (count (distinct vars)))
                        (types/subtype? actual expected))
                   (and (= :any actual) (nullable/admits-any? expected))
                   (closed-instance? expected actual))))
        (catch clojure.lang.ExceptionInfo _ false)))))


(defn with-original-definitions
  "Anchor authored declarations once. Checked helper additions may extend a
   later context, but no original name may acquire another declaration."
  [prepared]
  (if (::original-definitions prepared)
    prepared
    (let [original (:defs-by-name prepared)
          compatible? (memoize (fn [current]
                                 (reduce-kv (fn [ok name definition]
                                              (if (= definition (get current name)) ok (reduced false)))
                                            true original)))]
      (assoc prepared ::original-definitions original ::original-definitions? compatible?))))


(defn original-definition-view?
  [context original current]
  (or (identical? original current)
      (when-let [compatible? (::original-definitions? context)]
        (and (compatible? original) (compatible? current)))))


(defn prepare-context
  "Cache directional pin checks within one immutable prepared package."
  [prepared]
  (let [policy (shapes/markers-snapshot)
        frozen (delay {:aliases (visible-aliases prepared) :markers policy})]
    (assoc prepared ::source-pin? (memoize #(source-pin? @frozen %1 %2))
           ::public-alias-receipt (memoize (fn [owner field roots]
                                             ((requiring-resolve 'graphden.input.source-legacy-readers/public-input-receipt)
                                              prepared owner roots field)))
           ::named-type-id (fn [type] (when (contains? (:aliases @frozen) type) (get (:name->id prepared) type))))))


(defn compatible-pin?
  "Check a source pin using the prepared module's frozen type declarations."
  [context target alias-type]
  (or (= target alias-type) (= :any target) (types/type-var? target)
      ((::source-pin? context) target alias-type)))


(defn- nil-pin?
  [context type]
  (let [aliases (visible-aliases context)]
    (context/call-with-types
      {:aliases aliases :markers (shapes/markers-snapshot)}
      #(try (expansion/assert-finite! type)
            (and (known-type? aliases type) (field-default/supported? false (types/resolve-alias type) nil))
            (catch clojure.lang.ExceptionInfo _ false)))))


(defn nil-default-supported?
  "Prove nil admission from this prepared source's bounded, authenticated
   aliases. Process-wide alias registration supplies no proof."
  [prepared type]
  (nil-pin? prepared type))


(defn- inherited-callable-pin?
  [{:keys [name->id defs-by-name] :as context} author target field alias-type]
  (let [target-id (get name->id target)
        definition (get defs-by-name author)
        parents (concat (when-let [parent (:parent definition)] [parent]) (:parents definition))
        target-implementation? (fn [parent]
                                 (some #(= target-id (get name->id %))
                                       (slots/chain-of parent defs-by-name)))
        branch-refs (remove #(= target-id (get name->id %)) (rest (slots/chain-of author defs-by-name)))
        [pin & more] (filter #(contains? (:args %) field) (map defs-by-name branch-refs))]
    (when (and (uuid? target-id) (seq parents) (every? target-implementation? parents)
               (= :any (slots/slot-type-of target field defs-by-name))
               (vector? alias-type) (= :fn (first alias-type))
               (:fn-id pin) (empty? more) (= alias-type (get-in pin [:args field :type])))
      (let [rows (parse/parse-prepared-module (assoc context :fn-defs [pin]))
            binding-id (ids/binding-id (:fn-id pin) (ids/slot-id target-id field))
            [binding & extra] (filter #(and (= :binding (:kind %)) (= binding-id (:id %))) rows)]
        (and binding (empty? extra)
             (= alias-type (:type (rich/self-pin pin field rows binding :any))))))))


(defn- public-alias-readers?
  [context owner {:keys [origin receipt roots]}]
  (let [{exposed :alias :keys [alias-id field-id declaration lexical-certificate public-copies]} origin
        actual (when-let [readers (::public-alias-receipt context)] (readers owner exposed roots))
        certificates (into [lexical-certificate] public-copies)
        addresses (if-let [prove (get-in context [::public-alias-address-provers [owner exposed]])]
                    (prove (:defs-by-name context) actual)
                    (into #{} (map #(vector [owner (:uses %)] [(:slot-id %)])) (:readers actual)))]
    (and actual (= receipt actual) (:omitted-nil? actual)
         (= declaration {:type (:type actual) :required false :default nil})
         (field-default/supported? false (:type actual) nil)
         (= alias-id (ids/slot-id owner exposed))
         (= (count certificates) (count addresses)) (= addresses (set (map :address certificates)))
         (every? #(= field-id (:slot-id %)) (:readers actual))
         (every? true? (map-indexed (fn [index {:keys [address row] :as certificate}]
                                      (let [[[_ uses] fields] address]
                                        (and (= actual (:public-input-receipt certificate))
                                             (= (:id row) (if (zero? index) (ids/binding-id owner field-id)
                                                              (migration/derived-id :forwarded-field owner uses field-id)))
                                             (= "projection" (:expression-kind row)) (= owner (:fn-id row))
                                             (= uses (:scope-path row)) (= fields (:target-path row))
                                             (= [] (:projection-scope-path row)) (= [alias-id] (:projection-path row)))))
                                    certificates)))))


(defn public-alias-origin
  "Read an offline checked public alias only in its exact immutable source view.
   The compact parser may omit independently certified named reference rows."
  [context candidate owner records field spec]
  (when-let [{:keys [definition definitions original-records origin omittable] :as witness}
             (get-in context [::public-aliases (:id owner) field])]
    (let [missing (remove #(contains? (:args candidate) %) (keys (:args definition)))
          ids (into #{} (keep omittable) missing)
          expected (update definition :args #(apply dissoc % missing))
          expected-records (update original-records :binding #(vec (remove (comp ids :id) %)))]
      (when (and (original-definition-view? context definitions (:defs-by-name context)) (public-alias-readers? context (:id owner) witness)
                 (every? omittable missing)
                 (= (dissoc candidate :fn-id) (dissoc expected :fn-id))
                 (= definition (get-in context [:defs-by-name (slots/own-ref definition (:defs-by-name context))]))
                 (= spec (get-in definition [:args field])) (= expected-records records))
        origin))))


(defn- captured-public-alias-origin
  [context candidate owner records field spec]
  (when (contains? (::proven-captured-owners context) (:id owner))
    (when-let [{:keys [definition original-records]} (get-in context [::public-aliases (:id owner) field])]
      (when-let [origin (public-alias-origin context definition owner original-records field spec)]
        (let [field-ids #{(:alias-id origin)}
              bindings #{(ids/binding-id (:id owner) (:field-id origin))}
              select (fn [grouped]
                       {:slot (filterv (comp field-ids :id) (:slot grouped))
                        :fn-slot (mapv #(dissoc % :position) (filter (comp field-ids :slot-id) (:fn-slot grouped)))
                        :binding (filterv (comp bindings :id) (:binding grouped))})]
          (when (and (= spec (get-in candidate [:args field])) (= (select original-records) (select records))) origin))))))


(defn origin
  "Match the true inherited field, alias, membership and authored rich type.
   A shared storage primitive alone cannot justify a rich field projection."
  [{:keys [name->id defs-by-name] :as context} definition owner records field spec]
  (or (public-alias-origin context definition owner records field spec)
      (captured-public-alias-origin context definition owner records field spec)
      (when (and (seq (:parent-ids owner)) (map? spec) (contains? spec :as)
                 (every? #{:as :type :description} (keys spec))
                 (or (not (contains? spec :description)) (string? (:description spec)))
                 (simple-keyword? (:as spec)) (not= field (:as spec)))
        (let [author (slots/own-ref definition defs-by-name)
              prepared (get-in definition [:args field])
              [target key] (slots/resolve-slot-owner author field defs-by-name prepared)
              target-type (or (slots/slot-type-of target key defs-by-name)
                              (when (positional-type/declared-origin context (get defs-by-name target) key) :any))
              exposed (:as spec)
              alias-id (ids/slot-id (:id owner) exposed)
              target-id (get name->id target)
              field-id (when (uuid? target-id) (ids/slot-id target-id key))
              slot (some #(when (= alias-id (:id %)) %) (:slot records))
              logical-id (history/declared-field-id slot #(records/resolve-type-ref % name->id))
              alias-type (or (:type prepared) (slots/ancestor-type-pin author field defs-by-name) :any)
              pin? (contains? spec :type)
              lexical (when (and target slot pin? (= #{:as :type} (set (keys spec)))
                                 (= lexical/nullable-text (:type-fn-id slot)) (not-any? #{target} (rest (slots/chain-of author defs-by-name))))
                        (lexical/certificate context definition owner records field spec target alias-id slot alias-type))
              inherited? (and (not pin?) (not= target-type alias-type)
                              (inherited-callable-pin? context author target key alias-type))]
          (when (and field-id (= field key) (or lexical (some #{target} (rest (slots/chain-of author defs-by-name))))
                     (format/projection-input-type? alias-type)
                     (or (= 1 (count (:parent-ids owner))) inherited?)
                     (if pin? (and (or (format/configuration-type? (:type spec))
                                       (and (rich/closed-callable-shape? alias-type)
                                            (rich/callable-field? (group-by :id (:fn records)) (:type-fn-id slot) alias-type (::named-type-id context))))
                                   (or (compatible-pin? context target-type alias-type)
                                       (and (= :jsonb alias-type) (= :coll key)
                                            (= (ids/fn-id "core.collections" :get) target-id)
                                            (contains? '#{#{:null [:list :any] [:map a :any]}
                                                          #{:null [:list :any] [:map a :any] [:set :any]}}
                                                       (set (types/union-members target-type))))))
                         (or (= (history/alias-declaration-type field-id target-type) alias-type) (= target-type alias-type) inherited?))
                     (= field-id (:source-slot-id slot))
                     (= logical-id (records/resolve-type-ref alias-type name->id))
                     (= (name exposed) (:name slot)) (false? (:required slot)) (nil? (:description slot))
                     (some #(and (= alias-id (:slot-id %)) (= (:id owner) (:fn-id %))
                                 (= (ids/fn-slot-id (:id owner) alias-id) (:id %))) (:fn-slot records)))
            (cond-> {:alias exposed :alias-id alias-id :field-id field-id
                     :declaration {:type (if pin? (:type spec) alias-type) :required false}}
              (and pin? (= #{:as :type} (set (keys spec))) (nil-pin? context alias-type))
              (assoc-in [:declaration :default] nil)
              lexical (assoc :lexical-certificate lexical :declaration {:type (:type spec) :required false :default nil})
              pin? (assoc :pin-id logical-id)
              (contains? spec :description) (assoc :description (:description spec))))))))


(defn- projection-of-slot?
  [row slot]
  (let [[field] (:target-path row)
        owner (:fn-id row)
        exposed (:id slot)]
    (and (= :slot (:kind slot)) (= "projection" (:expression-kind row))
         (= [] (:scope-path row) (:projection-scope-path row))
         (= [exposed] (:projection-path row)) (= [field] (:target-path row))
         (= field (:source-slot-id slot)) (= exposed (ids/slot-id owner (:name slot)))
         (= (:id row) (ids/binding-id owner field)))))


(defn legacy-binding
  "Invert a verified projection only through the authored alias-slot FK.
   All other rows use the existing shallow storage inverse."
  [declarations row]
  (if (= "projection" (:expression-kind row))
    (let [[exposed-name] (:projection-path row)
          slot (some #(when (and (= :slot (:kind %)) (= exposed-name (:id %))) %) declarations)]
      (when-not (projection-of-slot? row slot)
        (throw (ex-info "Projection differs from the legacy rename" {:code :rename-origin-mismatch})))
      (mapping/legacy-binding (-> row (assoc :expression-kind nil) (dissoc :projection-path :projection-scope-path))))
    (mapping/legacy-binding row)))


(defn preserved-pin?
  "Verify the unchanged pinned rename next to a different scoped binding."
  [snapshot owner {binding-origin :origin :keys [rename policy expression]}]
  (let [{exposed :alias :keys [field-id alias-id pin-id]} rename
        {:keys [binding-id]} binding-origin
        slot (get-in snapshot [:fields alias-id])
        row (get-in snapshot [:bindings binding-id])]
    (and (uuid? pin-id) (uuid? field-id) (simple-keyword? exposed)
         (= owner (:fn-id binding-origin) (:fn-id row))
         (= alias-id (:id slot)) (= (name exposed) (:name slot))
         (= field-id (:source-slot-id slot) (:slot-id binding-origin)) (= binding-id (:id row))
         (= pin-id (:type-fn-id slot) (:type-override-fn-id row))
         (= policy (cond-> {:type-override-fn-id pin-id}
                     (contains? rename :description) (assoc :description (:description rename))))
         (= (:description policy) (:description row))
         (= [:project [exposed]] expression) (projection-of-slot? row slot))))
