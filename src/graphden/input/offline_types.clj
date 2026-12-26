(ns graphden.input.offline-types
  "Recover erased field domains from exact published declarations."
  (:require
    [graphden.input.binding-domains :as domains]
    [graphden.input.migration :as migration]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.persisted-type :as persisted]
    [graphden.input.precise-storage :as precise]
    [graphden.input.type-values :as type-values]
    [graphden.packages.records.field-history :as history]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.slot-resolution :as slots]
    [graphden.packages.records.types :as record-types]
    [graphden.packages.sync :as sync]
    [graphden.types.core :as types]
    [graphden.types.field-receipt :as receipt]
    [graphden.types.nominal :as nominal]
    [graphden.types.validator :as validator]
    [graphden.util.ns-path :as ns-path]))


(defn package-fields
  [packages source]
  (let [base-defs (into {} (map (fn [[name definition]] [name (assoc (dissoc definition :impl) :name name)]))
                        (:base-fn-defs packages))
        {:keys [fn-defs defs-by-name name->id] :as prepared}
        (parse/prepare-module (:fn-defs packages) (sync/compute-all-fn-name-ids packages) base-defs)
        definitions (into {} (map (juxt :fn-id identity)) fn-defs)
        definitions (into definitions (map (fn [[name definition]]
                                             [(ids/fn-id (:namespace definition) name) definition])) base-defs)
        fields (into {} (map (juxt :id identity)) (:slot source))]
    {:fields (into {}
                   (keep (fn [{:keys [fn-id slot-id] :as membership}]
                           (when-let [{:keys [name type-fn-id] :as row} (fields slot-id)]
                             (when-let [definition (definitions fn-id)]
                               (let [field (keyword name)
                                     owner (slots/own-ref definition defs-by-name)
                                     spec (get-in definition [:args field])
                                     type (or (when (some? spec) (if (vector? spec) spec (slots/arg-spec-type spec)))
                                              (slots/slot-type-of owner field defs-by-name)
                                              (when-let [source-slot (:source-slot-id row)]
                                                (let [inherited (slots/rename-source-type owner field defs-by-name)
                                                      revision (history/revision row)]
                                                  (if (and (:restore-from-original? revision)
                                                           (nil? (:migration-stage revision)))
                                                    (history/alias-declaration-type source-slot inherited)
                                                    inherited))))
                                     prior (history/prior-declaration-type slot-id type)]
                                 (when (and (= slot-id (ids/slot-id fn-id name)) type)
                                   (try
                                     (let [canonical? (= type-fn-id (record-types/resolve-type-ref type name->id))
                                           prior? (and prior (= type-fn-id (record-types/resolve-type-ref prior name->id)))]
                                       (when (or canonical? prior?)
                                         [slot-id {:id slot-id :type type :type-id type-fn-id :canonical? canonical? :prior? prior?
                                                   :module (:namespace definition) :row row :membership membership}]))
                                     (catch clojure.lang.ExceptionInfo _ nil))))))))
                   (:fn-slot source))
     :names name->id
     :declarations fn-defs :prepared prepared
     :native-definitions (vals base-defs)
     :native-ids (into #{} (map (fn [[name definition]] (ids/fn-id (:namespace definition) name))) base-defs)}))


(defn- nominal-names
  [rows paths]
  (reduce (fn [index {:keys [id name namespace-id parent-ids return-type-fn-id]}]
            (if (and (string? name) (empty? parent-ids) (nil? return-type-fn-id))
              (cond-> (update index (keyword name) (fnil conj #{}) id)
                (paths namespace-id) (update (keyword (paths namespace-id) name) (fnil conj #{}) id))
              index))
          {} rows))


(defn- attest-nominals
  [aliases body]
  (let [origins (volatile! #{})]
    (nominal/walk-type body
                       (fn [leaf]
                         (when-let [id (nominal/nominal-id leaf)]
                           (vswap! origins conj id))
                         (when (and (keyword? leaf) (not (types/primitive? leaf)) (not= :never leaf))
                           (let [[id & more] (aliases leaf)]
                             (when-not (and id (empty? more))
                               (throw (ex-info "Published type name has no unique storage identity"
                                               {:type :input/ambiguous-published-type})))
                             (vswap! origins conj id)))
                         leaf)
                       (constantly nil) 0)
    @origins))


(defn- published-callables
  "Inline callable returns and record members also carry named type leaves.
   Require a physical link from the published owner to the anonymous row."
  [source fns published]
  (let [slots (into {} (map (juxt :id identity)) (:slot source))
        members (into {} (map (juxt :id identity)) (:fn-slot source))]
    (for [{:keys [fn-id type return-type] ns-label :namespace} published
          [field form] (cons [nil return-type] (when (map? type) type))
          :when (types/fn-type? form)
          :let [slot (when field (ids/slot-id fn-id field))
                member (when field (members (ids/fn-slot-id fn-id slot)))
                target (if field
                         (when (and (= [fn-id slot] ((juxt :fn-id :slot-id) member))
                                    (= (name field) (:name (slots slot))))
                           (:type-fn-id (slots slot)))
                         (:return-type-fn-id (fns fn-id)))]
          inline (record-types/inline-fn-type-rows-from-form form)
          :when (= target (:id inline))]
      [inline ns-label])))


(defn- inherited-callables
  "A pure alias may inherit its callable type from a parent narrowing
   the source field. Check both declarations and the stored alias IDs."
  [source fns published]
  (let [slots (into {} (map (juxt :id identity)) (:slot source))]
    (for [{:keys [id fn-id slot-id]} (:fn-slot source)
          :let [{:keys [source-slot-id type-fn-id name]} (slots slot-id)]
          :when (and source-slot-id name (= id (ids/fn-slot-id fn-id slot-id))
                     (= slot-id (ids/slot-id fn-id name)))
          :let [owner (published fn-id)
                field (keyword (:name (slots source-slot-id)))]
          :when (and field (= {:as (keyword name)} (get-in owner [:args field])))
          parent (:parent-ids (fns fn-id))
          :let [declaration (published parent)
                spec (get-in declaration [:args field])
                type (when (map? spec) (:type spec))]
          :when (and (= field (:as spec)) (types/fn-type? type))
          inline (record-types/inline-fn-type-rows-from-form type)
          :when (= type-fn-id (:id inline))]
      [inline (:namespace declaration)])))


(defn- published-nominal-rows
  [{:keys [declarations fields names native-ids]} paths fns source]
  (let [published (into {} (map (juxt :fn-id identity))
                        (filter #(= (:namespace %) (paths (:namespace-id (fns (:fn-id %))))) declarations))]
    (concat
      (published-callables source fns (vals published))
      (inherited-callables source fns published)
      (keep (fn [{ns-label :namespace :as declaration}]
              (when (some declaration [:union :map :tuple :variant :fn-type])
                [(first (parse/parse-fn-def declaration names)) ns-label]))
            (vals published))
      (mapcat (fn [{:keys [id type type-id canonical? module row membership]}]
                (let [owner (:fn-id membership)
                      field (keyword (:name row))
                      declaration (published owner)]
                  (when (and canonical? (types/fn-type? type)
                             (= (:id membership) (ids/fn-slot-id owner id))
                             (or (native-ids owner)
                                 (some (fn [[arg spec]]
                                         (and (map? spec) (= field (get spec :as arg))
                                              (migration/same-edn? type (:type spec))))
                                       (:args declaration))))
                    (keep (fn [inline] (when (= type-id (:id inline)) [inline module]))
                          (record-types/inline-fn-type-rows-from-form type)))))
              (vals fields)))))


(defn- published-record-field
  [{:keys [fields fns versions]} {:keys [id kind type-fn-id] :as row}]
  (let [stored (fields id)
        {:keys [before after published-id]} (when (and stored (= :slot kind)) (history/revision stored))
        named (fns published-id)
        lineage (versions published-id)]
    (if (and published-id (= type-fn-id published-id) (seq lineage)
             (= after (:constraint named)) (empty? (:parent-ids named)) (nil? (:org-id named))
             (every? #(and (nil? (:deleted-at %)) (= after (:constraint %))) lineage)
             (= (ids/primitive-fn-id before) (:type-fn-id stored)))
      (with-meta (assoc row :type-fn-id (:type-fn-id stored)) {::history/logical-type after})
      row)))


(defn- record-receipts
  [{:keys [aliases fields fns members member-versions names birth historical] :as proof} definition original]
  (let [owner (first original)
        original (mapv (partial published-record-field proof) original)
        staged (precise/record-declaration definition original names (:id owner))
        row (first (:declaration-records staged))
        slot-shape [:id :name :type-fn-id :required :source-slot-id :org-id]
        member-shape [:fn-id :slot-id :position :input-default]
        entries (second (:constraint row))]
    (into []
          (filter
            (fn [[field-id _ member-id _ :as entry]]
              (let [field (parse-uuid field-id)
                    member (parse-uuid member-id)
                    versions (member-versions member)
                    {:keys [type original-row original-membership]} (get-in staged [:precise-fields field])]
                (when (and (migration/same-edn? (mapv original-row slot-shape) (mapv (fields field) slot-shape))
                           (if historical
                             (when-let [event (revisions/historical-event (:branch-id historical) versions)]
                               (and (not (pos? (compare (:created-at historical) (:created-at event))))
                                    (not-any? #(or (:author-id %) (:author-label %)) [historical event])))
                             (some #(= birth (select-keys % [:branch-id :change-id :change-revision])) versions))
                           (every? #(and (nil? (:deleted-at %))
                                         (migration/same-edn? (mapv original-membership member-shape)
                                                              (mapv % member-shape))) versions))
                  (try
                    (let [row (assoc owner :constraint [receipt/tag [entry]])
                          references (receipt/references row)]
                      (and (= references (attest-nominals aliases type))
                           (every? fns references)
                           (seq (receipt/checked row members fields #(record-types/resolve-type-ref % {})))))
                    (catch clojure.lang.ExceptionInfo _ nil))))))
          entries)))


(defn- published-record-rows
  [{:keys [declarations names native-definitions]} fns paths]
  (concat
    (keep (fn [{:keys [fn-id type] ns-label :namespace :as definition}]
            (when (and (map? type) (seq type) (not-any? definition [:parent :parents :return-type])
                       (= ns-label (paths (:namespace-id (fns fn-id)))))
              [definition (parse/parse-fn-def definition names)]))
          declarations)
    (keep (fn [{:keys [name return-type] ns-label :namespace :as native}]
            (when (and (map? return-type) (seq return-type))
              (let [[base & rows] (parse/parse-fn-def native names)
                    return-id (:return-type-fn-id base)
                    stored-base (fns (ids/fn-id ns-label name))
                    return-row (some #(when (and (= :fn (:kind %)) (= return-id (:id %))) %) rows)]
                (when (and return-row (= return-id (:return-type-fn-id stored-base))
                           (= ns-label (paths (:namespace-id stored-base))))
                  [{:namespace ns-label :type return-type} (into [return-row] (remove #(= return-row %)) rows)]))))
          native-definitions)))


(defn function-row-additions
  "Extend the published storage record alongside the new input type FK.
   Require a single untouched installation of every predecessor field.
   A partial record or an edited membership cannot establish the schema."
  [{:keys [declarations names]} source]
  (let [[definition & others] (filter #(= (:fn-id %) (:fn-row-shape names)) declarations)
        owner (:fn-id definition)
        [root & branches] (remove :base-branch-id (:branch source))]
    (when (and owner (empty? others) root (empty? branches) (empty? (:branch-merge source))
               (= owner (ids/fn-id (:namespace definition) :fn-row-shape))
               (map? (:type definition))
               (= {:id :uuid :input-type-fn-id :nullable-uuid :return-type-fn-id :nullable-uuid :parent-ids [:list :uuid]}
                  (select-keys (:type definition) [:id :input-type-fn-id :return-type-fn-id :parent-ids])))
      (let [rows (group-by :kind (parse/parse-fn-def definition names))
            field (ids/slot-id owner :input-type-fn-id)
            slot (some #(when (= field (:id %)) (dissoc % :kind)) (:slot rows))
            member (some #(when (= field (:slot-id %)) (dissoc % :kind)) (:fn-slot rows))
            fields (into {} (map (juxt :id identity)) (:slot source))
            fns (into {} (map (juxt :id identity)) (:fn source))
            record (fns owner)
            nullable (fns (:type-fn-id slot))
            versions (group-by :fn-id (:fn-version source))
            birth #(revisions/historical-event (:id root) (versions %))
            stored (filterv #(= owner (:fn-id %)) (:fn-slot source))
            prior (remove #(= field (:slot-id %)) (:fn-slot rows))
            member-shape (juxt :fn-id :slot-id :position :input-default)
            slot-shape (juxt :id :name :type-fn-id :required :source-slot-id :org-id)
            lineage (group-by :fn-slot-id (:fn-slot-version source))
            events (mapv #(revisions/historical-event (:id root) (lineage (:id %))) stored)
            stamp (first (sort-by :id events))
            unmodified? (fn [row]
                          (let [event (birth (:id row))
                                body (juxt :name :base-fn-id :return-type-fn-id :input-type-fn-id :constraint :element-fn-id)]
                            (and event (empty? (:parent-ids row)) (nil? (:org-id row))
                                 (not-any? row [:base-fn-id :return-type-fn-id :input-type-fn-id :element-fn-id])
                                 (= (body row) (body event)) (not-any? event [:author-id :author-label])
                                 (not (pos? (compare (:created-at event) (:created-at stamp)))))))]
        (when (and slot member stamp (every? some? events)
                   (unmodified? record) (unmodified? nullable)
                   (= [:union :null :uuid] (:constraint nullable)) (nil? (:constraint record))
                   (= (:namespace definition) (get (ns-path/path-map (:ns source)) (:namespace-id record)))
                   (= (:name record) (name (:name definition)))
                   (= (count prior) (count stored) (:position member))
                   (not (fields field)) (empty? (lineage (:id member)))
                   (not-any? #(or (= field (:slot-id %)) (= owner (:fn-id %)))
                             (concat (:binding source) (:binding-version source)))
                   (not-any? #(some #{owner} (:parent-ids %)) (:fn source))
                   (not-any? #(= field (:slot-id %)) (:fn-slot-version source))
                   (not-any? #(or (= (:id member) (:id %)) (= field (:slot-id %))) (:fn-slot source))
                   (= (set (map (juxt :id member-shape) prior)) (set (map (juxt :id member-shape) stored)))
                   (every? #(= (slot-shape %) (slot-shape (fields (:id %)))) (remove #(= field (:id %)) (:slot rows)))
                   (every? (fn [[row event]]
                             (and (not-any? event [:author-id :author-label])
                                  (nil? (:org-id row)) (= (:created-at stamp) (:created-at event))
                                  (= (member-shape row) (member-shape event)))) (map vector stored events)))
          {:slot [slot] :fn-slot [member]
           :fn-slot-version [(assoc member :id (migration/derived-id :storage-input-field (:id member) (:id stamp))
                                    :fn-slot-id (:id member) :branch-id (:id root) :created-at (:created-at stamp))]})))))


(defn canonical-record-domains
  "Restore published structural field domains on unchanged record identities."
  [{:keys [names] :as domains} source]
  (let [fns (into {} (map (juxt :id identity)) (:fn source))
        fields (into {} (map (juxt :id identity)) (:slot source))
        members (group-by :fn-id (:fn-slot source))
        versions (group-by :fn-id (:fn-version source))
        member-versions (group-by :fn-slot-id (:fn-slot-version source))
        paths (ns-path/path-map (:ns source))
        [root & more] (remove :base-branch-id (:branch source))
        branch (when (and (empty? more) (empty? (:branch-merge source))) (:id root))
        proof {:fields fields :fns fns :versions versions :member-versions member-versions :names names
               :aliases (nominal-names (:fn source) paths)}
        shape [:name :anonymous-hash :base-fn-id :element-fn-id :return-type-fn-id :input-type-fn-id :constraint]
        member-shape [:id :fn-id :slot-id :position :input-default]
        rewrites
        (keep (fn [[definition original]]
                (let [fn-id (:id (first original))
                      row (fns fn-id)
                      lineage (versions fn-id)
                      historical (when (and row (nil? (:org-id row)))
                                   (revisions/historical-event branch lineage))]
                  (when (and row (nil? (:constraint row)) (empty? (:parent-ids row)) (seq lineage)
                             (or (:name row) (not-any? row [:namespace-id :org-id]))
                             (every? #(and (nil? (:deleted-at %))
                                           (or historical (pos-int? (:change-revision %)))
                                           (migration/same-edn? (mapv row shape) (mapv % shape))) lineage))
                    (try
                      (let [own-members (filter #(and (= :fn-slot (:kind %)) (= fn-id (:fn-id %))) original)
                            stored-members (members fn-id)
                            birth (select-keys (or historical (apply min-key :change-revision lineage)) [:branch-id :change-id :change-revision])]
                        (when (and (migration/same-edn? (mapv row shape) (mapv (first original) shape))
                                   (= (set (map #(mapv % member-shape) own-members))
                                      (set (map #(mapv % member-shape) stored-members))))
                          (when-let [entries (seq (record-receipts (assoc proof :members stored-members :birth birth :historical historical)
                                                                   definition original))]
                            (let [constraint [receipt/tag (vec entries)]]
                              [(assoc row :constraint constraint)
                               (mapv #(assoc % :constraint constraint) lineage)]))))
                      (catch clojure.lang.ExceptionInfo _ nil)))))
              (published-record-rows domains fns paths))
        unambiguous (into []
                          (keep (fn [[_ results]]
                                  (let [[expected & alternatives] results]
                                    (when (every? #(migration/same-edn? expected %) alternatives) expected))))
                          (group-by (comp :id first) rewrites))]
    {:fn (mapv first unambiguous)
     :fn-version (into [] (mapcat second) unambiguous)}))


(defn- stored-type-body?
  "Old JSON storage stringified variables. Compare against the authored
   type in structural positions only. Never infer variables from literals."
  [original row shape]
  (or (migration/same-edn? (mapv original shape) (mapv row shape))
      (and (types/fn-type? (:constraint original))
           (= (:id row) (record-types/resolve-type-ref (:constraint original) {}))
           (let [stored (update original :constraint nominal/walk-type
                                #(if (types/type-var? %) (str %) %) (constantly nil) 0)]
             (migration/same-edn? (mapv stored shape) (mapv row shape))))))


(def ^:private host-domain-history
  ;; The host renderer already accepted pre-rendered values before this
  ;; JVM-only leaf had a name in the published union.
  (let [tree [:union :null :text :int :float :bool [:list :any]]]
    {(ids/fn-id "web.html" :hiccup-node) {:before tree :after (conj tree :hiccup-raw-string)}}))


(defn- historical-host-domain?
  [branch original row shape history]
  (when-let [{:keys [before after]} (host-domain-history (:id row))]
    (and (uuid? branch) (nil? (:org-id row))
         (revisions/historical-event branch history)
         (= (:id row) (:fn-id (first history)))
         (= after (:constraint original))
         (migration/same-edn? (mapv (assoc original :constraint before) shape) (mapv row shape)))))


(defn- revised-nominal
  "Some installations kept the original type in the base row and
   published a replacement in the journal. Encode only that event."
  [branch versions fns row history original shape references]
  (when (and (uuid? branch) (string? (:name row)) (nil? (:org-id row))
             (nil? (:anonymous-hash row)) (seq references)
             (= 2 (count history)) (every? #(revisions/historical-event branch [%]) history))
    (let [[before after] (sort-by :created-at history)
          identity-fields (remove #{:constraint} shape)
          available? (fn [id]
                       (when-let [event (revisions/historical-event branch (versions id))]
                         (and (= (:name (fns id)) (:name event))
                              (neg? (compare (:created-at event) (:created-at after))))))]
      (when (and (not= (:id before) (:id after))
                 (neg? (compare (:created-at before) (:created-at after)))
                 (migration/same-edn? (mapv row shape) (mapv before shape))
                 (migration/same-edn? (mapv row identity-fields) (mapv after identity-fields))
                 (stored-type-body? original after shape)
                 (every? available? references))
        after))))


(defn- unchanged-nominal?
  [branch original row shape history]
  (and (or (stored-type-body? original row shape)
           (historical-host-domain? branch original row shape history))
       (every? #(and (nil? (:deleted-at %))
                     (migration/same-edn? (mapv row shape) (mapv % shape)))
               history)))


(defn- published-aliases
  "A copied component may introduce a second spelling of a local type.
   Require both published identities and an unambiguous module-qualified
   declaration. The encoded references must still agree with these IDs."
  [aliases module row]
  (fn [leaf]
    (let [matches (aliases leaf)]
      (if (and (next matches) (simple-keyword? leaf) (string? module) (string? (:name row))
               (nil? (:org-id row)) (= (:id row) (ids/fn-id module (keyword (:name row)))))
        (let [local (ids/fn-id module leaf)]
          (when (and (matches local) (= #{local} (aliases (keyword module (name leaf)))))
            #{local}))
        matches))))


(defn canonical-nominals
  "Resolve published legacy structural types and callable fields to
   exact stored type IDs. Require an authored body or its published host predecessor."
  [{:keys [names] :as domains} source]
  (let [fns (into {} (map (juxt :id identity)) (:fn source))
        memberships (set (map :fn-id (:fn-slot source)))
        versions (group-by :fn-id (:fn-version source))
        paths (ns-path/path-map (:ns source))
        aliases (nominal-names (:fn source) paths)
        [root & more] (remove :base-branch-id (:branch source))
        branch (when (and (empty? more) (empty? (:branch-merge source))) (:id root))
        shape [:name :anonymous-hash :base-fn-id :element-fn-id :return-type-fn-id :input-type-fn-id :constraint]
        rewrite (fn [[original ns-label]]
                  (let [id (:id original)
                        row (fns id)
                        history (versions id)
                        shape (cond-> shape (:anonymous-hash original) (into [:namespace-id :org-id]))]
                    (when (and row (empty? (:parent-ids row)) (not (memberships id))
                               (seq history))
                      (try
                        (let [encoded (first (persisted/encode-rows [original] names ns-label))
                              body (:constraint encoded)
                              references (persisted/references encoded)]
                          (when (and (not (migration/same-edn? (:constraint row) body))
                                     (= (attest-nominals (published-aliases aliases ns-label row) (:constraint original)) references)
                                     (every? fns references))
                            (if (unchanged-nominal? branch original row shape history)
                              [(assoc row :constraint body)
                               (mapv #(assoc % :constraint body) history)]
                              (when-let [event (revised-nominal branch versions fns row history original shape references)]
                                [nil [(assoc event :constraint body)]]))))
                        (catch clojure.lang.ExceptionInfo _ nil)))))
        changed (keep (fn [[_ candidates]]
                        (let [results (mapv rewrite candidates)
                              result (first results)]
                          (when (and result (every? #(migration/same-edn? result %) (rest results))) result)))
                      (group-by (comp :id first) (published-nominal-rows domains paths fns source)))]
    {:fn (into [] (keep first) changed)
     :fn-version (into [] (mapcat second) changed)}))


(defn- immutable-born-row?
  [row versions branch cutoff field-keys]
  (and row (seq versions) (pos-int? cutoff) (uuid? branch)
       (every? #(and (= branch (:branch-id %)) (uuid? (:change-id %))
                     (pos-int? (:change-revision %)) (nil? (:deleted-at %))
                     (migration/same-edn? (mapv row field-keys) (mapv % field-keys))) versions)
       (some #(<= (:change-revision %) cutoff) versions)))


(defn- installed-record?
  "On a branched snapshot the owner and field must have one root event
   each. The physical field event supplies the declaration's actual stamp."
  [branch membership birth owner-events]
  (let [owner (revisions/single-root-event branch owner-events)
        stamp (juxt :branch-id :change-id :change-revision :author-id :author-label)
        fields [:fn-id :slot-id :position :input-default]]
    (and owner (revisions/single-root-event branch [birth])
         (= (:fn-id owner) (:fn-id membership))
         (= (:id membership) (:fn-slot-id birth))
         (= (stamp owner) (stamp birth))
         (= (class (:created-at owner)) (class (:created-at birth)))
         (not (pos? (compare (:created-at owner) (:created-at birth))))
         (migration/same-edn? (mapv membership fields) (mapv birth fields)))))


(defn missing-inline-records
  "Materialize an omitted anonymous record only from its published field shape
   and original physical type ID. Never replace an existing declaration."
  [{:keys [fields names]} source]
  (let [[root & more] (remove :base-branch-id (:branch source))
        branch (:id root)
        branched? (next (:branch source))]
    (when (and (uuid? branch) (empty? more) (empty? (:branch-merge source))
               (or (not branched?) (revisions/live-root source)))
      (let [fns (into {} (map (juxt :id identity)) (:fn source))
            fn-versions (group-by :fn-id (:fn-version source))
            member-versions (group-by :fn-slot-id (:fn-slot-version source))
            stored (into {} (map (fn [kind] [kind (into #{} (map :id) (get source kind))])) [:fn :slot :fn-slot])
            paths (ns-path/path-map (:ns source))
            candidates
            (keep (fn [{:keys [type type-id module canonical? row membership]}]
                    (let [owner (:fn-id membership)
                          [birth & other] (member-versions (:id membership))
                          cutoff (:change-revision birth)]
                      (when (and canonical? (map? type) (seq type) (= type-id (:type-fn-id row))
                                 (not (fns type-id)) (not (fn-versions type-id))
                                 (= module (paths (:namespace-id (fns owner))))
                                 (not-any? :org-id [row membership (fns owner)])
                                 (= (:id membership) (ids/fn-slot-id owner (:id row))) (empty? other)
                                 (if branched?
                                   (installed-record? branch membership birth (fn-versions owner))
                                   (and (immutable-born-row? membership [birth] branch cutoff [:fn-id :slot-id :position :input-default])
                                        (some #(= (select-keys birth [:branch-id :change-id :change-revision])
                                                  (select-keys % [:branch-id :change-id :change-revision])) (fn-versions owner)))))
                        (try
                          (let [original (parse/inline-record-rows-for-return-type type names)
                                declaration (precise/record-declaration {:namespace module :type type} original names type-id)
                                rows (:declaration-records declaration)
                                owner-row (first rows)
                                references (into (into (persisted/references owner-row) (receipt/references owner-row))
                                                 (keep :type-fn-id) rows)]
                            (when (and (= type-id (:id owner-row)) (= 1 (count (filter #(= :fn (:kind %)) rows)))
                                       (not-any? (fn [{:keys [kind id]}]
                                                   (or ((stored kind) id)
                                                       (and (= :fn-slot kind) (member-versions id)))) rows)
                                       (every? fns references))
                              {:type-id type-id :birth birth :rows rows}))
                          (catch clojure.lang.ExceptionInfo _ nil)))))
                  (vals fields))
            witnessed (keep (fn [[_ candidates]]
                              (let [expected (:rows (first candidates))]
                                (when (every? #(migration/same-edn? expected (:rows %)) candidates)
                                  (first (sort-by (comp (juxt (if branched? :created-at :change-revision) :id) :birth) candidates)))))
                            (group-by :type-id candidates))
            stamp (fn [row id-key birth]
                    (merge (dissoc row :namespace-id :parent-ids)
                           (select-keys birth [:branch-id :change-id :change-revision :created-at :author-id :author-label])
                           {id-key (:id row) :id (migration/derived-id :inline-record-version (:id row) (:id birth))}))]
        (reduce (fn [result {:keys [birth rows]}]
                  (reduce (fn [result {:keys [kind] :as record}]
                            (let [row (dissoc record :kind)]
                              (cond-> (update result kind (fnil conj []) row)
                                (= :fn kind) (update :fn-version (fnil conj []) (stamp row :fn-id birth))
                                (= :fn-slot kind) (update :fn-slot-version (fnil conj []) (stamp row :fn-slot-id birth)))))
                          result rows))
                {} witnessed)))))


(defn- callable-binder?
  [{:keys [type type-id canonical? membership]} base alias-birth ctx]
  (let [{:keys [fns fn-versions member-versions native-ids]} ctx
        row (fns type-id)
        branch (:branch-id alias-birth)
        cutoff (:change-revision alias-birth)
        shape [:name :return-type-fn-id :base-fn-id :element-fn-id :constraint :lambda-params :expects-effects]]
    (and canonical? (native-ids base) (types/fn-type? type) (types/well-formed? type)
         (map? (types/fn-args type))
         (= (:id membership) (ids/fn-slot-id base (:slot-id membership)))
         (empty? (:parent-ids row)) (nil? (:name row)) (nil? (:return-type-fn-id row))
         (migration/same-edn? type (:constraint row))
         (immutable-born-row? row (fn-versions type-id) branch cutoff shape)
         (immutable-born-row? (fns base) (fn-versions base) branch cutoff shape)
         (immutable-born-row? membership (member-versions (:id membership)) branch cutoff
                              [:fn-id :slot-id :position :input-default]))))


(defn- installed-validator-type?
  "Accept an immutable boot type that predates a single versioned literal
   on the same root. Never assign a revision to the earlier definition."
  [branch row versions history shape]
  (let [birth (revisions/historical-event branch versions)
        writer (revisions/single-root-event branch history)]
    (and birth (pos-int? (:change-revision writer))
         (nil? (:org-id row)) (= (:id row) (:fn-id birth))
         (migration/same-edn? (mapv row shape) (mapv birth shape))
         (= (class (:created-at birth)) (class (:created-at writer)))
         (neg? (compare (:created-at birth) (:created-at writer))))))


(defn attach-type-values
  "Lower a literal named type to an exact dependency of the native validator.
   The original binding IDs and snapshots remain available for rollback."
  [plan {:keys [native-ids fields] :as domains} source]
  (let [[root & other-branches] (remove :base-branch-id (:branch source))
        branch (:id root)]
    (if (and (uuid? branch) (empty? other-branches) (nil? (:base-branch-id root)) (empty? (:branch-merge source))
             (contains? native-ids type-values/validator-id)
             (get-in fields [type-values/validator-field :canonical?]))
      (let [fns (into {} (map (juxt :id identity)) (:fn source))
            paths (ns-path/path-map (:ns source))
            named (nominal-names (:fn source) paths)
            published (into {} (map (juxt (comp :id first) first)) (published-nominal-rows domains paths fns source))
            fn-versions (group-by :fn-id (:fn-version source))
            originals (into {} (map (juxt :id identity)) (:binding source))
            versions (group-by :binding-id (:binding-version source))
            shape [:name :constraint :base-fn-id :element-fn-id :return-type-fn-id :input-type-fn-id]
            binding-shape [:fn-id :slot-id :value :value-present :ref-fn-id :resolver-fn-id]
            policies
            (into {}
                  (keep (fn [{:keys [id value] :as row}]
                          (when (and (keyword? value) (not (types/primitive? value))
                                     (type-values/validator-literal? row))
                            (let [[type-id & ambiguous] (named value)
                                  type-row (fns type-id)
                                  original (originals id)
                                  history (versions id)
                                  birth (some->> history (map :change-revision) (filter pos-int?) seq (apply min))]
                              (when (and (empty? ambiguous) (published type-id) birth (empty? (:parent-ids type-row))
                                         (= value (:value original)) (= type-values/validator-field (:slot-id original))
                                         (immutable-born-row? original history branch birth binding-shape)
                                         (or (immutable-born-row? type-row (fn-versions type-id) branch birth shape)
                                             (installed-validator-type? branch type-row (fn-versions type-id) history shape))
                                         (migration/same-edn? (mapv type-row shape) (mapv (published type-id) shape))
                                         (binding [types/*type-aliases-override* (atom {})]
                                           (try (validator/checked-type (:constraint type-row)) true
                                                (catch clojure.lang.ExceptionInfo _ false))))
                                [id [nominal/tag (str type-id)]])))))
                  (get-in plan [:additions :input-binding]))
            revise (fn [id-key rows]
                     (mapv (fn [row]
                             (if-let [value (policies (id-key row))] (assoc row :value value) row)) rows))]
        (-> plan
            (update-in [:additions :input-binding] (partial revise :id))
            (update-in [:additions :input-binding-version] (partial revise :input-binding-id))))
      plan)))


(defn- generic-native-aliases
  "Preserve a native generic binder when the child only renames the port.
   A sequence can be erased; a callable retains its exact stored type row."
  [{:keys [fields declarations native-ids]} source]
  (let [definitions (into {} (map (juxt :fn-id identity)) declarations)
        stored-fields (into {} (map (juxt :id identity)) (:slot source))
        fns (into {} (map (juxt :id identity)) (:fn source))
        bindings (group-by (juxt :fn-id :slot-id) (:binding source))
        sequence-id (ids/primitive-fn-id :sequence)
        member-versions (group-by :fn-slot-id (:fn-slot-version source))
        ctx {:fns fns :native-ids native-ids :member-versions member-versions
             :fn-versions (group-by :fn-id (:fn-version source))}]
    (into {}
          (keep (fn [{:keys [fn-id slot-id id]}]
                  (let [{source-id :source-slot-id :keys [name type-fn-id]} (stored-fields slot-id)
                        {:keys [type] :as native} (fields source-id)
                        base (get-in native [:membership :fn-id])
                        original-arg (keyword (get-in native [:row :name]))
                        [binding & extra] (bindings [fn-id source-id])]
                    (when (and (uuid? base) (= [base] (:parent-ids (fns fn-id)))
                               (empty? (:parent-ids (fns base)))
                               (nil? (get-in native [:row :source-slot-id]))
                               (= type-fn-id (:type-id native))
                               (types/type-any? types/type-var? type)
                               (= {:as (keyword name)} (get-in definitions [fn-id :args original-arg]))
                               binding (empty? extra) (= (:id binding) (ids/binding-id fn-id source-id))
                               (not-any? some? (map binding [:type-override-fn-id :required :description :terminal]))
                               (or (and (= sequence-id type-fn-id) (not (types/type-any? types/fn-type? type)))
                                   (let [[birth & more] (member-versions id)]
                                     (and (empty? more) (callable-binder? native base birth ctx)))))
                      [slot-id {}]))))
          (:fn-slot source))))


(defn- pinned-callable-aliases
  [{:keys [fields declarations native-ids]} source]
  (let [[root & siblings] (:branch source)]
    (when (and (uuid? (:id root)) (empty? siblings) (nil? (:base-branch-id root)) (empty? (:branch-merge source)))
      (let [definitions (into {} (map (juxt :fn-id identity)) declarations)
            stored (into {} (map (juxt :id identity)) (:fn source))
            members (group-by :fn-slot-id (:fn-slot-version source))
            versions (group-by :fn-id (:fn-version source))
            paths (ns-path/path-map (:ns source))
            bindings (group-by (juxt :fn-id :slot-id) (:binding source))
            function-shape [:name :anonymous-hash :return-type-fn-id :base-fn-id :element-fn-id :constraint
                            :lambda-params :expects-effects :input-type-fn-id]
            member-shape [:fn-id :slot-id :position :input-default]
            ctx {:fns stored :native-ids native-ids :member-versions members :fn-versions versions}]
        (into {}
              (keep (fn [[slot-id {:keys [type type-id module row membership canonical?]}]]
                      (when (and canonical? (types/fn-type? type) (:source-slot-id row))
                        (let [owner (:fn-id membership)
                              source-id (:source-slot-id row)
                              native (fields source-id)
                              native-member (:membership native)
                              base (:fn-id native-member)
                              spec (get-in definitions [owner :args (keyword (get-in native [:row :name]))])
                              [origin & others] (bindings [owner source-id])
                              [birth & tail] (members (:id membership))
                              {:keys [branch-id change-revision]} birth
                              constraint (stored type-id)]
                          (when (and (native-ids base) (= [base] (:parent-ids (stored owner))) (empty? (:parent-ids (stored base)))
                                     (= module (paths (:namespace-id (stored owner))))
                                     (not-any? :org-id [(stored owner) (stored base) row (:row native) constraint])
                                     (:canonical? native) (nil? (get-in native [:row :source-slot-id]))
                                     (= (keyword (:name row)) (:as spec)) (migration/same-edn? type (:type spec))
                                     (= (:id origin) (ids/binding-id owner source-id)) (empty? others)
                                     (= type-id (:type-override-fn-id origin))
                                     (= (:id membership) (ids/fn-slot-id owner slot-id))
                                     (= (:id root) branch-id) (empty? tail)
                                     (immutable-born-row? membership [birth] branch-id change-revision member-shape)
                                     (immutable-born-row? (stored owner) (versions owner) branch-id change-revision function-shape)
                                     (empty? (:parent-ids constraint)) (nil? (:namespace-id constraint))
                                     (some #(and (= type-id (:id %))
                                                 (migration/same-edn? (mapv % function-shape) (mapv constraint function-shape)))
                                           (record-types/inline-fn-type-rows-from-form type))
                                     (immutable-born-row? constraint (versions type-id) branch-id change-revision function-shape)
                                     (if (= :any (:type native))
                                       (and (= (:id native-member) (ids/fn-slot-id base source-id))
                                            (immutable-born-row? native-member (members (:id native-member))
                                                                 branch-id change-revision member-shape)
                                            (immutable-born-row? (stored base) (versions base) branch-id change-revision function-shape))
                                       (callable-binder? native base birth ctx)))
                            [slot-id {:callable-pin type-id}])))))
              fields)))))


(defn- historical-native-field?
  "Before change IDs, boot wrote functions and memberships in separate batches.
   A later description edit preserves the original implementation contract."
  [{:keys [historical-root fns versions fn-versions]} {:keys [row membership module]} revision]
  (let [{:keys [fn-id slot-id id]} membership
        owner (fns fn-id)
        born (revisions/historical-function historical-root (fn-versions fn-id))
        joined (revisions/historical-event historical-root (versions id))
        shape [:name :anonymous-hash :return-type-fn-id :base-fn-id :element-fn-id :constraint
               :lambda-params :expects-effects :input-type-fn-id]]
    (and born joined (nil? (:migration-stage revision))
         (nil? (:source-slot-id row)) (= slot-id (:id row) (:id revision))
         (= id (ids/fn-slot-id fn-id slot-id)) (= slot-id (ids/slot-id fn-id (keyword (:name row))))
         (= fn-id (ids/fn-id module (keyword (:name owner))))
         (empty? (:parent-ids owner)) (empty? (:parent-ids born))
         (not-any? :org-id [owner row membership])
         (not-any? #(or (:author-id %) (:author-label %)) [born joined])
         (or (empty? (:descriptions revision)) (= (:description row) (first (:descriptions revision))))
         (not (pos? (compare (:created-at born) (:created-at joined))))
         (migration/same-edn? (mapv owner shape) (mapv born shape)))))


(defn- historical-rename?
  "An original typed rename has three separate births. Require the exact
   published parent port and the unmodified annotation on that port."
  [{:keys [historical-root fn-versions versions fns bindings binding-versions native-ids]}
   {:keys [row membership module]} revision]
  (let [{:keys [fn-id slot-id id]} membership
        owner (fns fn-id)
        port (:source-slot-id row)
        [parent & others] (:parent-ids owner)
        binding-id (ids/binding-id fn-id port)
        annotation (bindings binding-id)
        event #(revisions/single-root-event historical-root %)
        born (event (fn-versions fn-id))
        joined (event (versions id))
        native (when parent (event (versions (ids/fn-slot-id parent port))))
        bound (event (binding-versions binding-id))
        stamp #(mapv % [:change-id :change-revision :author-id :author-label])
        flags [:value-present :value :ref-fn-id :resolver-fn-id :list-append :list-closed :terminal]]
    (and (uuid? historical-root) born joined bound annotation (nil? (:migration-stage revision))
         (= slot-id (:id row) (:id revision) (ids/slot-id fn-id (keyword (:name row))))
         (= id (ids/fn-slot-id fn-id slot-id))
         (= fn-id (ids/fn-id module (keyword (:name owner))) (:fn-id born))
         (= port (:source revision)) (empty? others) (contains? native-ids parent)
         (= [parent port] ((juxt :fn-id :slot-id) native))
         (not (pos? (compare (:created-at native) (:created-at bound))))
         (migration/same-edn? (mapv owner [:name :base-fn-id :return-type-fn-id :lambda-params :constraint])
                              (mapv born [:name :base-fn-id :return-type-fn-id :lambda-params :constraint]))
         (not-any? :org-id [owner row membership annotation])
         (= (stamp born) (stamp joined) (stamp bound))
         (if (:change-id born)
           (and (:restore-from-original? revision)
                (every? (comp nil? :required) [annotation bound])
                (or (nil? (:change-id native))
                    (< (:change-revision native) (:change-revision born))
                    (= (stamp born) (stamp native))))
           (not-any? identity [(:change-id native) (:author-id born) (:author-label born)]))
         (not (pos? (compare (:created-at born) (:created-at joined))))
         (not (pos? (compare (:created-at joined) (:created-at bound))))
         (= binding-id (:binding-id bound))
         (every? #(and (= fn-id (:fn-id %)) (= port (:slot-id %))
                       (= (:before-id revision) (:type-override-fn-id %))
                       (not-any? % flags)) [annotation bound]))))


(defn- published-field-revision
  [{:keys [fn-versions fns names paths root versions migration-stage] :as context}
   {:keys [type type-id module row membership] :as field}]
  (let [token (when (history/revision-id row)
                (history/token (with-meta row {::history/logical-type type})))
        revision (history/resolve-token token)
        owner (:fn-id membership)
        stamps [:branch-id :change-id :change-revision]
        [birth & more] (versions (:id membership))
        lineage (fn-versions owner)]
    (when (and revision (= migration-stage (:migration-stage revision))
               (or (migration/same-edn? type (:after revision))
                   (and (:restore-from-original? revision)
                        (migration/same-edn? type (:before revision))))
               (= type-id (or (:before-id revision) (record-types/resolve-type-ref (:before revision) names)))
               (or (not (contains? revision :before-required)) (= (:before-required revision) (:required row)))
               (= module (paths (:namespace-id (fns owner))))
               birth (empty? more) (seq lineage)
               (= (select-keys birth [:fn-id :slot-id :position :input-default])
                  (select-keys membership [:fn-id :slot-id :position :input-default]))
               (or (and root
                        (every? #(and (= root (:branch-id %)) (nil? (:deleted-at %))
                                      (uuid? (:change-id %)) (pos-int? (:change-revision %)))
                                (cons birth lineage))
                        (= (select-keys birth stamps)
                           (select-keys (apply min-key :change-revision lineage) stamps)))
                   (and (contains? (:native-ids context) owner)
                        (historical-native-field? context field revision))
                   (and (:source-slot-id row) (:before-id revision)
                        (historical-rename? context field revision))))
      {:type token :physical type-id :revision revision})))


(defn- revised-alias
  [{:keys [names] :as context} {:keys [module row membership] :as field}]
  (when-let [{:keys [revision] :as policy} (published-field-revision context field)]
    (when (:before-id revision)
      (cond-> (assoc (dissoc policy :revision)
                     :default-nil? (and (:default-nil? revision)
                                        (false? (get revision :after-required (:required row)))
                                        (nil? (:input-default membership))))
        (:declared-input? revision) (assoc :declared-input? true)
        (not (contains? revision :after-required))
        (assoc :binding-id (ids/binding-id (:fn-id membership) (:source-slot-id row))
               :binding-type (precise/schema (:after revision) names module)
               :binding-physical (record-types/resolve-type-ref (:after revision) names))))))


(defn- field-history-context
  [names source]
  (let [[branch & other-branches] (:branch source)
        [base & others] (remove :base-branch-id (:branch source))
        topology (when (and (empty? other-branches) (nil? (:base-branch-id branch)) (empty? (:branch-merge source)))
                   (:id branch))]
    {:historical-root (when (and (empty? others) (empty? (:branch-merge source))) (:id base))
     :bindings (into {} (map (juxt :id identity)) (:binding source))
     :binding-versions (group-by :binding-id (:binding-version source))
     :root topology :names names :versions (group-by :fn-slot-id (:fn-slot-version source))
     :fn-versions (group-by :fn-id (:fn-version source))
     :fns (into {} (map (juxt :id identity)) (:fn source))
     :paths (ns-path/path-map (:ns source))}))


(defn staged-field-aliases
  "Prove the published field revisions reserved for a specific replay stage."
  [{:keys [fields names native-ids]} source migration-stage]
  (let [ctx (assoc (field-history-context names source) :migration-stage migration-stage)]
    (into {}
          (keep (fn [[id {:keys [row membership] :as field}]]
                  (when (= migration-stage (:migration-stage (history/revision row)))
                    (when-let [policy (if (and (nil? (:source-slot-id row)) (native-ids (:fn-id membership)))
                                        (some-> (published-field-revision ctx field) (dissoc :revision) (assoc :native? true))
                                        (revised-alias ctx field))]
                      [id policy]))))
          fields)))


(defn archived-native-packages
  "Use the archived native declarations while proving the original reader graph.
   The installed declarations still drive the staged V2 contract checks."
  [packages {:keys [fields native-ids] :as domains} source]
  (let [stages (into #{} (keep (fn [{:keys [row membership]}]
                                 (when (native-ids (:fn-id membership))
                                   (:migration-stage (history/revision row)))))
                     (vals fields))
        verified (into {} (mapcat #(staged-field-aliases domains source %)) stages)]
    (reduce-kv (fn [current name definition]
                 (let [owner (ids/fn-id (:namespace definition) name)]
                   (reduce-kv (fn [out field spec]
                                (if-let [revision (some-> (get-in verified [(ids/slot-id owner field) :type])
                                                          history/resolve-token)]
                                  (if (and (map? spec) (= (:type spec) (:after revision)))
                                    (assoc-in out [:base-fn-defs name :args field :type] (:before revision))
                                    out)
                                  out))
                              current (:args definition))))
               packages (:base-fn-defs packages))))


(defn structural-aliases
  [{:keys [fields names native-ids] :as domains} source]
  (let [{:keys [versions] :as history-context} (assoc (field-history-context names source) :native-ids native-ids)]
    (into (merge (generic-native-aliases domains source) (pinned-callable-aliases domains source))
          (keep (fn [[id {:keys [type type-id module row membership canonical?] :as field}]]
                  (cond
                    (and (nil? (:source-slot-id row)) (native-ids (:fn-id membership)))
                    (when-let [policy (published-field-revision history-context field)]
                      [id (assoc (dissoc policy :revision) :native? true)])

                    (and (:source-slot-id row)
                         (let [revision (history/revision row)]
                           (and (nil? (:migration-stage revision))
                                (or (contains? revision :after-required) (:restore-from-original? revision)))))
                    (when-let [policy (revised-alias history-context field)] [id policy])

                    (and (:source-slot-id row)
                         (vector? type) (#{:list :map :tuple :union :refine} (first type))
                         (not (types/type-any? #(or (types/type-var? %) (types/fn-type? %)) type))
                         (every? #(= (:position membership) (:position %)) (versions (:id membership))))
                    (when-let [policy (if canonical?
                                        (if (precise/erased-primitive? type type-id)
                                          {:type (precise/schema type names module) :physical type-id}
                                          {})
                                        (revised-alias history-context field))]
                      [id policy]))))
          fields)))


(defn- revise-projection-type
  [aliases {:keys [id input-binding-id expression-kind projection-path projection-scope-path type-override-fn-id] :as row}]
  (let [{:keys [physical binding-id binding-physical]} (aliases (first projection-path))]
    (if (and binding-physical (= binding-id (or input-binding-id id))
             (= type-override-fn-id physical) (= "projection" expression-kind)
             (= [] projection-scope-path) (= 1 (count projection-path)))
      (assoc row :type-override-fn-id binding-physical)
      row)))


(defn- binding-receipts
  [bindings aliases]
  (into {}
        (keep (fn [[owner rows]]
                (let [policies (into {}
                                     (keep (fn [{:keys [id expression-kind projection-path type-override-fn-id target-path]}]
                                             (when-let [{:keys [type physical binding-type binding-physical]} (aliases (first projection-path))]
                                               (when (and (= "projection" expression-kind)
                                                          (= (or binding-physical physical) type-override-fn-id))
                                                 [id {:type (or binding-type type)
                                                      :type-override-fn-id type-override-fn-id :target-path target-path}]))))
                                     rows)]
                  (when-let [entries (seq (domains/authored owner rows policies identity))]
                    [(:id (migration/input-type-record {:id owner})) (vec entries)]))))
        (group-by :fn-id bindings)))


(defn- merge-field-receipts
  [existing [_ added :as constraint]]
  (if (receipt/receipt? existing)
    (let [field-ids (into #{} (map first) added)
          unchanged (remove (comp field-ids first) (second existing))]
      (assoc existing 1 (vec (sort-by #(nth % 3) (into (vec unchanged) added)))))
    constraint))


(defn- merge-type-receipts
  [existing constraint]
  (let [fields (merge-field-receipts existing constraint)
        bindings (nth constraint 2 [])]
    (if (seq bindings)
      (let [replaced (into #{} (map second) bindings)
            retained (remove (comp replaced second) (nth existing 2 []))]
        [receipt/binding-tag (second fields) (vec (sort-by second (into (vec retained) bindings)))])
      fields)))


(defn attach-aliases
  [plan aliases & [{:keys [fields-only? field-member? merge-receipts?]
                    :or {field-member? (constantly true)}}]]
  (if-let [aliases (seq (filter (comp :type val) aliases))]
    (let [aliases (into {} aliases)
          revise (partial revise-projection-type aliases)
          plan (cond-> plan
                 (not fields-only?) (update-in [:additions :input-binding] #(mapv revise %))
                 (not fields-only?) (update-in [:additions :input-binding-version] #(mapv revise %)))
          bindings (get-in plan [:additions :input-binding])
          projected (into #{} (keep (fn [{:keys [id expression-kind projection-path]}]
                                      (let [slot (first projection-path)
                                            expected (get-in aliases [slot :binding-id] id)]
                                        (when (and (= "projection" expression-kind) (= id expected)) slot))))
                          bindings)
          retained (into projected (keep (fn [[slot policy]] (when (:declared-input? policy) slot))) aliases)
          defaults (into #{} (filter #(get-in aliases [% :default-nil?])) retained)
          defaulted (fn [rows]
                      (mapv #(cond-> %
                               (and (defaults (:slot-id %)) (field-member? %) (nil? (:input-default %)))
                               (assoc :input-default {:value nil}))
                            rows))
          entries (->> (get-in plan [:additions :fn-slot])
                       (keep (fn [{:keys [slot-id id fn-id position] :as member}]
                               (let [{:keys [type physical native?]} (aliases slot-id)]
                                 (when (and type (or native? (retained slot-id)) (field-member? member))
                                   [fn-id [(str slot-id) (str physical) (str id) position type]]))))
                       (group-by first))
          receipts (reduce-kv (fn [result owner domains]
                                (update result owner (fn [[_ fields]] [receipt/binding-tag (or fields []) domains])))
                              (update-vals entries #(vector receipt/tag (mapv second %)))
                              (if fields-only? {} (binding-receipts bindings aliases)))
          attach (fn [id-key rows]
                   (mapv (fn [row]
                           (if-let [constraint (receipts (id-key row))]
                             (assoc row :constraint
                                    (cond
                                      fields-only? (merge-field-receipts (:constraint row) constraint)
                                      merge-receipts? (merge-type-receipts (:constraint row) constraint)
                                      :else constraint))
                             row)) rows))]
      (-> plan
          (update-in [:additions :fn-slot] defaulted)
          (update-in [:additions :fn-slot-version] defaulted)
          (update-in [:additions :fn] (partial attach :id))
          (update-in [:additions :fn-version] (partial attach :fn-id))))
    plan))


(defn attach-record-field-copies
  "Carry a published record field's precise domain through its original
   versioned membership copies in callable input descriptors."
  [source {:keys [mapping changes additions] :as plan}]
  (let [[root & siblings] (:branch source)
        branch (:id root)]
    (if (and (uuid? branch) (empty? siblings) (nil? (:base-branch-id root)) (empty? (:branch-merge source)))
      (let [source-members (into {} (map (juxt :id identity)) (:fn-slot source))
            physical-types (into {} (map (juxt :id :type-fn-id)) (:slot source))
            source-versions (group-by :fn-slot-id (:fn-slot-version source))
            copy-versions (group-by :fn-slot-id (:fn-slot-version additions))
            record-versions (group-by :fn-id (:fn-version changes))
            descriptor-versions (group-by :fn-id (:fn-version additions))
            descriptor-receipts (into {} (map (juxt :id :constraint)) (:fn additions))
            member-shape [:fn-id :slot-id :position :input-default]
            verified (into {}
                           (mapcat (fn [{:keys [id constraint] :as row}]
                                     (when (and (receipt/receipt? constraint)
                                                (= receipt/tag (first constraint))
                                                (empty? (:parent-ids row))
                                                (not-any? row [:base-fn-id :element-fn-id :input-type-fn-id :return-type-fn-id :org-id])
                                                (seq (record-versions id))
                                                (every? #(= constraint (:constraint %)) (record-versions id)))
                                       (for [item (receipt/entries constraint)]
                                         [(:membership-id item) (assoc item :record id)]))))
                           (:fn changes))
            candidates
            (into {}
                  (keep (fn [{:keys [id fn-id slot-id] :as member}]
                          (let [{origin :id record :fn-id} (get-in mapping [:memberships id])
                                {:keys [field-id type-id type position] record-id :record} (verified origin)
                                original (source-members origin)
                                owner (get-in mapping [:input-types fn-id])
                                versions (descriptor-versions fn-id)
                                existing (descriptor-receipts fn-id)]
                            (when (and original (= record record-id (:fn-id original))
                                       (= field-id slot-id (:slot-id original))
                                       (= type-id (physical-types field-id)) (uuid? owner)
                                       (= id (migration/derived-id :membership owner origin))
                                       (= position (:position original) (:position member))
                                       (= (:input-default original) (:input-default member))
                                       (or (nil? existing) (receipt/receipt? existing))
                                       (not-any? #(= slot-id (:field-id %)) (receipt/entries existing))
                                       (seq versions)
                                       (every? #(and (= branch (:branch-id %)) (pos-int? (:change-revision %))
                                                     (= existing (:constraint %))) versions)
                                       (let [cutoff (apply min (map :change-revision versions))]
                                         (and (immutable-born-row? original (source-versions origin) branch cutoff member-shape)
                                              (immutable-born-row? member (copy-versions id) branch cutoff member-shape)
                                              (let [stamp (juxt :branch-id :change-id :change-revision :created-at
                                                                :author-id :author-label)
                                                    old (source-versions origin)
                                                    copies (copy-versions id)]
                                                (and (= (count old) (count copies))
                                                     (= (into {} (map (fn [version]
                                                                        [(migration/derived-id :membership-version owner (:id version))
                                                                         (stamp version)])) old)
                                                        (into {} (map (juxt :id stamp)) copies))))))
                                       (not (history/resolve-token type)))
                              [id [slot-id {:type type :physical type-id :declared-input? true}]]))))
                  (:fn-slot additions))]
        (attach-aliases plan (into {} (vals candidates))
                        {:fields-only? true :field-member? #(contains? candidates (:id %))}))
      plan)))
