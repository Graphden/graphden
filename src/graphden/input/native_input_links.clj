(ns graphden.input.native-input-links
  "Recover native port aliases from authorized immutable V2 row identities."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]
    [graphden.input.type-expression-abi :as type-expression]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(defn- owned-field?
  [ctx owner field]
  (let [input-id (get-in ctx [:fns owner :input-type-fn-id])
        [member & others] (filter #(= (:id field) (:slot-id %)) (get-in ctx [:members input-id]))]
    (and (= input-id (migration/derived-id :input-type owner))
         (= (:id field) (ids/slot-id owner (:name field)))
         (= (:id member) (migration/derived-id :membership owner (ids/fn-slot-id owner (:id field))))
         (= input-id (:fn-id member)) (empty? others))))


(defn- original-member?
  [ctx owner field]
  (let [[member & others] (filter #(= (:id field) (:slot-id %)) (get-in ctx [:members owner]))
        local (get-in ctx [:members (get-in ctx [:fns owner :input-type-fn-id])])]
    (and (owned-field? ctx owner field) (empty? others)
         (= [owner (ids/fn-slot-id owner (:id field))] ((juxt :fn-id :id) member))
         (some #(and (= (:id field) (:slot-id %)) (= (:position member) (:position %))) local))))


(defn- accepts-absent-value?
  [type]
  (let [domain (types/resolve-alias type)]
    (or (contains? #{:null :any :jsonb} domain)
        (and (types/union-type? domain) (some #{:null} (types/union-members domain))))))


(defn optional-port-rename?
  "An omitted, originally optional alias completes to nil only at a native
   port which admits nil. Supplying the alias still checks its own field."
  [ctx implementations node {:keys [binding-id origin-fn-id address]} [from path] field port]
  (when (and (= from (first address)) (= path [(:id field)]) (= (second address) [(:id port)])
             (false? (:required field)) (true? (:required port))
             (= (:id port) (get-in ctx [:fields (:id field) :source-slot-id])))
    (let [{:keys [base-fn-id root-entry argument-paths] :as implementation} (get implementations (:fn-id node))
          argument (:name port)
          raw (get-in ctx [:bindings binding-id])
          stored (when raw (rows/normalize raw))
          ;; Native equality accepts nil for a pair of aliases sharing
          ;; the same open binder. Other generic arguments remain required.
          equality? (and (= base-fn-id (ids/fn-id "core.logic" :equal?))
                         (= [:equal? '{:a a :b a} :bool #{}] (mapv root-entry [:name :args :return :effects]))
                         (= (:type field) (:type port)) (types/type-var? (:type port)))
          encoder? (and (= :data argument) (type-expression/encoder-source? implementation)
                        (= (:type-id field) (:type-override-fn-id stored))
                        (= (:type field) (:type port))
                        (type-expression/type-expression-field? field))]
      (and (uuid? base-fn-id) (= base-fn-id (:fn-id root-entry))
           (= (:id port) (ids/slot-id base-fn-id argument))
           (= [(:id port)] (get argument-paths argument))
           (or equality? (accepts-absent-value? (get-in root-entry [:args argument])))
           (some #{origin-fn-id} (:declaration-order node))
           (some #{base-fn-id} (:declaration-order node))
           (false? (get-in ctx [:fields (:id field) :required]))
           (true? (get-in ctx [:fields (:id port) :required]))
           (original-member? ctx origin-fn-id field) (original-member? ctx base-fn-id port)
           (= binding-id (ids/binding-id origin-fn-id (:id port)))
           (= [origin-fn-id "projection" [] [(:id port)] [] [(:id field)]]
              ((juxt :fn-id :expression-kind :scope-path :target-path :projection-scope-path :projection-path) stored))
           (not-any? some? (map stored [:required :terminal]))
           (or encoder? (and (nil? (:type-override-fn-id stored)) (or equality? (accepts-absent-value? (:type port)))))))))


(defn projection-links
  "Recover canonical equal-domain FKs only for actual projection addresses.
   Membership lookup includes external field owners without resolving dormant
   contracts. Each needed owner's descriptor is resolved once. The IR still
   requires its unique explicit chain and optional native leaf."
  [ctx analysis]
  (let [needed (into #{} (keep (fn [[_ path]] (when (= 1 (count path)) (first path))))
                     (mapcat (juxt :from :source) (concat (:projections analysis) (:input-routes analysis))))
        owners (when (seq needed)
                 (into {}
                       (mapcat (fn [[owner row]]
                                 (keep (fn [{:keys [slot-id]}]
                                         (when (needed slot-id)
                                           (let [field (get-in ctx [:fields slot-id])]
                                             (when (owned-field? ctx owner field) [slot-id owner]))))
                                       (get-in ctx [:members (:input-type-fn-id row)]))))
                       (:fns ctx)))
        contracts (into {} (map (fn [owner]
                                  [owner (into {} (map (juxt :id identity))
                                               (:fields (descriptor/resolve-contract ctx owner)))]))
                        (set (vals owners)))
        fields (into {} (map (fn [[field owner]] [field (get-in contracts [owner field])])) owners)]
    (into {} (keep (fn [[id field]]
                     (when-let [source (get-in ctx [:fields id :source-slot-id])]
                       (let [target (get fields source)]
                         (when (and field target (= (:type-id field) (:type-id target)) (= (:type field) (:type target)))
                           [id source]))))) fields)))


(defn- same-physical-domain?
  [native field rich]
  (and (= (:type-id native) (:type-id field))
       (or (= (:type native) (:type field))
           (and (= :sequence (:type field))
                (false? (:required field))
                (= (ids/primitive-fn-id :sequence) (:type-id field))
                (= (:type native) rich)))))


(defn- predicate-alias-domain?
  [native field rich]
  (when-let [predicate (types/set-predicate-signature rich)]
    (and (= (:type-id native) (:type-id field))
         (= rich (:type native))
         (= predicate (:type field)))))


(defn- projected-generic-alias?
  "The same use-scope binds the native parameter to its local alias.
   This V2 row ties their binders, including binder occurrences in the return."
  [ctx owner native field {:keys [base-fn-id root-entry argument-paths native-schema]}]
  (let [slot (:id native)
        local (:id field)
        argument (:name native)
        schema (get-in native-schema [:fields slot])
        id (ids/binding-id owner slot)
        row (some-> (get-in ctx [:bindings id]) rows/normalize)]
    (and (= [base-fn-id] (get-in ctx [:fns owner :parent-ids]))
         (= base-fn-id (:fn-id root-entry)) (= slot (ids/slot-id base-fn-id argument))
         (= [slot] (argument-paths argument)) (not= local slot)
         (= slot (get-in ctx [:fields local :source-slot-id]))
         (= (:type-id schema) (:type-id native))
         (= (:physical schema) (:type native))
         (or (same-physical-domain? native field (:rich schema))
             (predicate-alias-domain? native field (:rich schema)))
         (= (:rich schema) (types/resolve-alias (get-in root-entry [:args argument])))
         (= [id owner "projection" [] [slot] [] [local]]
            ((juxt :id :fn-id :expression-kind :scope-path :target-path :projection-scope-path :projection-path) row))
         (not-any? some? (map row [:type-override-fn-id :required :description :terminal])))))


(defn- aliases
  [ctx order base fields signature]
  (let [by-id (into {} (map (juxt :id identity)) fields)]
    (into []
          (mapcat (fn [owner]
                    (when (and (not= owner base) (get-in ctx [:fns owner :input-type-fn-id]))
                      (keep (fn [field]
                              (let [source (get-in ctx [:fields (:id field) :source-slot-id])
                                    native (get by-id source)
                                    rich (when native (types/resolve-alias (get-in signature [:args (:name native)])))]
                                (when (and native rich (owned-field? ctx base native) (owned-field? ctx owner field))
                                  {:owner owner :field field :native native :rich rich
                                   :restore? (and (same-physical-domain? native field rich)
                                                  (not= rich (:type field)))})))
                            (:fields (descriptor/resolve-contract ctx owner)))))) order)))


(defn- occupied-port?
  [ctx order field]
  (let [visible (set order)]
    (some (fn [stored]
            (let [row (rows/normalize stored)]
              (and (visible (:fn-id row)) (empty? (:scope-path row))
                   (or (empty? (:target-path row)) (= [field] (:target-path row))))))
          (vals (:bindings ctx)))))


(defn- optional-narrowing?
  [native field rich actual]
  (and (false? (:required native)) (true? (:required field))
       (types/union-type? rich) (some #{:null} (types/union-members rich))
       (not (types/subtype? :null actual))
       (= rich (types/make-union [:null actual]))))


(defn- replacement?
  [ctx order base {:keys [owner field native rich restore?]}]
  (let [actual (if restore? rich (:type field))]
    (and (= [base] (get-in ctx [:fns owner :parent-ids]))
         (= (:name field) (:name native))
         (not (contains? native :default)) (nil? (:default-source native))
         (not (occupied-port? ctx order (:id native)))
         (or (= actual rich) (types/subtype? actual rich))
         (or (= (:required field) (:required native))
             (optional-narrowing? native field rich actual)))))


(defn implementation
  "Called only after the base implementation and its frozen ABI matched.
   Source FKs and canonical memberships preserve port identity and binders;
   unrelated same-name fields never participate. No persistent row changes."
  [ctx owner order {:keys [base-fn-id root-entry argument-paths native-schema] :as abi}]
  (if (or (:record-constructor? abi) (:generated-list abi)
          (not (get-in ctx [:fns base-fn-id :input-type-fn-id])))
    abi
    (let [fields (:fields (descriptor/resolve-contract ctx base-fn-id))
          candidates (mapv (fn [{:keys [owner field native rich restore?] :as candidate}]
                             (assoc candidate :restore?
                                    (or (and restore? (not (types/type-any? types/type-var? rich)))
                                        (and (or restore? (predicate-alias-domain? native field rich))
                                             (projected-generic-alias? ctx owner native field abi))
                                        (and restore? (replacement? ctx order base-fn-id candidate)))))
                           (aliases ctx order base-fn-id fields root-entry))
          replacements (filterv (partial replacement? ctx order base-fn-id) candidates)
          groups (group-by (comp :id :native) replacements)
          replacements (filterv #(= 1 (count (get groups (get-in % [:native :id])))) replacements)
          links (into {} (map (fn [{:keys [field native]}] [(:id field) (:id native)])) replacements)
          inverse (into {} (map (fn [[local native]] [native local])) links)
          restored (into {} (keep (fn [{:keys [owner field rich restore?]}]
                                    (when restore?
                                      [(:id field) {:type-id (:type-id field) :physical (:type field)
                                                    :rich rich :binder-owner owner}]))) candidates)]
      (if (and (empty? links) (empty? restored)) abi
          (assoc abi
                 :argument-paths (update-vals argument-paths #(if (= 1 (count %)) [(get inverse (first %) (first %))] %))
                 :argument-declarations (into {} (map (fn [field]
                                                        [(:name field) (assoc field :id (get inverse (:id field) (:id field))
                                                                              :type (types/resolve-alias (get-in root-entry [:args (:name field)])))])) fields)
                 :optional-native-readers (into (set (:optional-native-readers abi))
                                                (keep (fn [{:keys [field native rich restore?]}]
                                                        (when (optional-narrowing? native field rich (if restore? rich (:type field))) (:id field)))) replacements)
                 :native-schema (-> native-schema
                                    (update :fields merge restored)
                                    (assoc-in [:input-links owner] links)))))))


(defn stored-replacement?
  "Storage has no runtime ABI. Recognize only an equal-domain canonical
   child port replacing an unoccupied, default-free parent port."
  [{:keys [fields fns] :as ctx} order local source]
  (let [field (fields local)
        native (fields source)]
    (and (= source (:source-slot-id field))
         (uuid? (:type-fn-id native))
         (= (mapv field [:name :type-fn-id :required]) (mapv native [:name :type-fn-id :required]))
         (nil? (:default native)) (nil? (:default-source native))
         (some (fn [owner]
                 (let [[base & more] (:parent-ids (fns owner))]
                   (and base (empty? more) (owned-field? ctx owner field) (owned-field? ctx base native))))
               order)
         (not (occupied-port? ctx order source)))))
