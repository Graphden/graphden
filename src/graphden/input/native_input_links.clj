(ns graphden.input.native-input-links
  "Recover native port aliases from authorized immutable V2 row identities."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]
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
         (= (:type-id schema) (:type-id native) (:type-id field))
         (= (:physical schema) (:type native) (:type field))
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
                                   :restore? (and (= (:type-id native) (:type-id field))
                                                  (= (:type native) (:type field)) (not= rich (:type field)))})))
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
                                    (and restore?
                                         (or (not (types/type-any? types/type-var? rich))
                                             (projected-generic-alias? ctx owner native field abi)
                                             (replacement? ctx order base-fn-id candidate)))))
                           (aliases ctx order base-fn-id fields root-entry))
          replacements (filterv (partial replacement? ctx order base-fn-id) candidates)
          groups (group-by (comp :id :native) replacements)
          replacements (filterv #(= 1 (count (get groups (get-in % [:native :id])))) replacements)
          links (into {} (map (fn [{:keys [field native]}] [(:id field) (:id native)])) replacements)
          inverse (into {} (map (fn [[local native]] [native local])) links)
          restored (into {} (keep (fn [{:keys [field rich restore?]}]
                                    (when restore? [(:id field) {:type-id (:type-id field) :physical (:type field) :rich rich}]))) candidates)]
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
