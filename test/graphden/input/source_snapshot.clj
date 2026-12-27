(ns graphden.input.source-snapshot
  "Offline package-declaration adapter for certified legacy reference uses."
  (:require
    [graphden.input.analysis :as analysis]
    [graphden.input.binding-domains :as domains]
    [graphden.input.conditional-reads :as conditional-reads]
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.field-default :as field-default]
    [graphden.input.form-callback :as form-callback]
    [graphden.input.format :as format]
    [graphden.input.inheritance :as inheritance]
    [graphden.input.legacy-use :as legacy-use]
    [graphden.input.list-signature :as list-signature]
    [graphden.input.map-positional-projections :as positional]
    [graphden.input.migration :as migration]
    [graphden.input.module :as module]
    [graphden.input.nullable-operands :as nullable-operands]
    [graphden.input.precise-storage :as precise]
    [graphden.input.record-constructor :as constructor]
    [graphden.input.rows :as rows]
    [graphden.input.scoped-source :as scoped-source]
    [graphden.input.signatures :as signatures]
    [graphden.input.source :as source]
    [graphden.input.source-alias-shadow :as alias-shadow]
    [graphden.input.source-annotations :as annotations]
    [graphden.input.source-composed-readers :as composed]
    [graphden.input.source-context :as source-context]
    [graphden.input.source-format :as original]
    [graphden.input.source-joint :as joint]
    [graphden.input.source-legacy-readers :as readers]
    [graphden.input.source-list-ends :as list-ends]
    [graphden.input.source-named-types :as named-types]
    [graphden.input.source-origins :as origins]
    [graphden.input.source-positional-type :as positional-type]
    [graphden.input.source-primitive :as primitive]
    [graphden.input.source-public-cells :as public-cells]
    [graphden.input.source-query-parameters :as query-parameters]
    [graphden.input.source-reader-writers :as writers]
    [graphden.input.source-receipts :as receipts]
    [graphden.input.source-reference-alias :as reference-alias]
    [graphden.input.source-rename :as rename]
    [graphden.input.source-rich-types :as rich]
    [graphden.input.source-scope :as scope]
    [graphden.input.source-surface :as surface]
    [graphden.input.source-terminal-bindings :as terminals]
    [graphden.input.source-use-paths :as use-paths]
    [graphden.packages.records.ids :as ids]
    [graphden.types.check :as check]
    [graphden.types.check.literals :as literals]
    [graphden.types.core :as types]
    [graphden.types.core.shapes :as shapes]))


(defn- reject!
  [code id]
  (throw (ex-info "Cannot freeze source declaration closure"
                  {:type :input/source-snapshot :code code :fn-id id})))


(defn- definition-id
  [definition]
  (ids/fn-id (:namespace definition) (:name definition)))


(defn package-index
  "Index original source forms of the package and its visible dependencies.
   prepared is the existing package preparation, including imported names.
   Call in the marker policy scope of preparation. Duplicate originals are
   ambiguous. Unreachable source need not be lowered."
  [prepared originals]
  (let [by-id (group-by definition-id originals)
        ambiguous (into #{} (keep (fn [[id ds]] (when (next ds) id))) by-id)
        declarations (into {} (map (juxt definition-id identity)) (vals (:defs-by-name prepared)))]
    {:prepared (-> (assoc prepared ::rename/ambiguous-type-ids ambiguous
                          ::source-context/reference-alias-witness reference-alias/witness)
                   (source-context/with-declaration-index declarations)
                   rename/with-original-definitions
                   (source/with-reference-index))
     :markers (shapes/markers-snapshot)
     :declarations declarations
     :named-type-ids (delay (named-types/named-id-index (:name->id prepared) declarations))
     :originals by-id
     :inline-origins (delay (origins/index prepared originals))}))


(defn- plan-entry
  [{:keys [prepared declarations originals staged-proposals closure-baselines]} id]
  (let [[original & more] (get originals id)
        definition (get declarations id)]
    (when-not original (reject! :missing-original-declaration id))
    (when (seq more) (reject! :ambiguous-original-declaration id))
    (when-not (= id (:fn-id definition)) (reject! :missing-prepared-declaration id))
    (let [context (assoc prepared :fn-defs [definition] ::source/originals-by-id originals)
          certified (get closure-baselines id)
          staged (get staged-proposals id)]
      (if (and certified (nil? staged))
        certified
        (let [entry (or certified (first (:definitions (source/plan-module [original] context))))
              entry (cond-> entry staged
                            (update :proposed #(merge (select-keys % [:namespace :source-file]) staged)))]
          (first (:definitions (source/verify-module {:definitions [entry]} context))))))))


(defn with-staged-module
  "Replay all version-2 forms from one staged file against its original
   legacy module and visible preparer's package index. Compiling a root
   reuses these authored forms and verifies them in its usual closure."
  [{:keys [originals] :as package} legacy staged]
  (original/require-legacy! legacy "<original staged module>")
  (format/require-v2! staged)
  (let [module-ns (:namespace legacy)
        original (:fns legacy)
        proposed (:fns staged)
        expected-header (assoc (dissoc legacy :fns) :input-format 2)]
    (when-not (and (vector? original) (seq original) (every? map? original)
                   (vector? proposed) (every? map? proposed)
                   (migration/same-edn? expected-header (dissoc staged :fns)))
      (reject! :staged-module-ledger-mismatch nil))
    (let [names (mapv :name original)]
      (when-not (and (every? simple-keyword? names)
                     (= (count names) (count (set names)))
                     (= names (mapv :name proposed)))
        (reject! :staged-module-ledger-mismatch nil)))
    (let [by-id (into {} (map (fn [definition draft]
                                (let [source (assoc definition :namespace module-ns)
                                      id (definition-id source)
                                      [indexed & more] (get originals id)]
                                  (when-not (and indexed (empty? more)
                                                 (migration/same-edn? (dissoc source :source-file)
                                                                      (dissoc indexed :source-file)))
                                    (reject! :staged-original-mismatch id))
                                  [id draft]))
                              original proposed))
          package (assoc package :staged-proposals by-id)]
      (doseq [id (keys by-id)]
        (when-not (= :authored-source-equivalent (:verification (plan-entry package id)))
          (reject! :unverified-staged-declaration id)))
      package)))


(defn- omit-arguments
  "Replan the owner without the flat bindings under examination. The
   prepared package had already resolved names and assigned anonymous IDs.
   Update both lookup paths used by the legacy parser and v2 replay."
  [{:keys [declarations] :as package} owner fields]
  (let [omit #(update % :args (fn [args] (apply dissoc args fields)))
        baseline (omit (get declarations owner))
        declarations (assoc declarations owner baseline)]
    (-> package
        (update-in [:originals owner] #(mapv omit %))
        (assoc :declarations declarations)
        (update :prepared
                (fn [prepared]
                  (-> (update prepared :defs-by-name
                              #(update-vals % (fn [d] (if (= owner (:fn-id d)) baseline d))))
                      (source-context/with-declaration-index declarations)))))))


(defn- owned-declaration
  [{:keys [fn-id declaration-records] :as v2}]
  (assoc v2 :owner (some #(when (and (= :fn (:kind %)) (= fn-id (:id %))) %) declaration-records)))


(defn- exact-annotation?
  [owner contract {:keys [address target-path] :as config}]
  (if address
    (annotations/exact-scope? owner config)
    (annotations/exact? owner (some #(when (= [(:id %)] target-path) %) (:fields contract)) config)))


(defn- inline-binding?
  [{:keys [fn-id scoped-inputs]} field edge child]
  (let [{:keys [scope-path target-path ref-fn-id]} edge]
    (and (= [field] target-path) (= (:fn-id child) ref-fn-id)
         (or (empty? scope-path)
             (some (fn [{:keys [address row expression inline-body]}]
                     (and (= [[fn-id scope-path] target-path] address)
                          (= {:kind :ref :fn-id ref-fn-id} expression)
                          (migration/same-edn? edge row)
                          (migration/same-edn? (:inline-body child) inline-body)))
                   (vals scoped-inputs))))))


(defn- inline-use-evidence
  "Canonicalize binding row order while retaining row identities, paths and multiplicity."
  [entry]
  (-> (select-keys entry [:fn-id :input-type-id :declaration-records :contract
                          :binding-state :bindings :scoped-inputs :configurations :binding-domains])
      (update :bindings #(vec (sort-by :id %)))))


(defn- inline-entry
  "The verified parent's round trip compared the child's original body, use-site
   UUID and authored rows. Match its local or scoped field or stored list position."
  [package {:keys [fn-id] :as parent} edges fragments [path child]]
  (let [[field position] path
        id (:fn-id child)
        entry (owned-declaration child)
        ;; A certified lexical initializer keeps the binding UUID derived from
        ;; its stored slot while its V2 path addresses the actual reader.
        proof (get-in package [:closure-baselines fn-id])
        {:keys [slot-id row]} (some #(when (and (= path (get-in % [:row :target-path]))
                                                (= (:fn-id child) (get-in % [:row :ref-fn-id]))) %)
                                    (cons (:legacy-leaf proof) (get-in proof [:legacy-leaf :other-initializers])))
        public-cell (some #(when (= id (:helper-id %)) %) (get-in proof [:legacy-leaf :public-cells]))
        generated? (and (= :authored-source-equivalent (:verification proof)) public-cell
                        (= path [(ids/slot-id fn-id (:field public-cell))])
                        (migration/same-edn? (:inline-body child) (second (:expression public-cell))))
        lexical? (and (= :authored-source-equivalent (:verification proof))
                      (uuid? slot-id) (= path (:target-path row)) (= [] (:scope-path row))
                      (= (:fn-id child) (:ref-fn-id row)))
        binding-id (ids/binding-id fn-id (if lexical? slot-id field))
        edge (get edges binding-id)]
    (when-not (and (uuid? id) (= fn-id (:fn-id edge)) (= "ref" (:expression-kind edge))
                   (= binding-id (:id edge)) (or (not lexical?) (migration/same-edn? row edge))
                   (case (count path)
                     1 (inline-binding? parent field edge child)
                     2 (list-signature/inline-operand? (get fragments (:ref-fn-id edge)) edge position id)
                     false)
                   (= id (get-in entry [:owner :id]))
                   (or (= id (get-in package [:declarations id :fn-id]))
                       (and generated? (migration/same-edn? (:writer-row public-cell) edge)
                            (= [(ids/fn-id "core.collections" :get)] (get-in entry [:owner :parent-ids]))))
                   (uuid? (:input-type-id child)) (= (:input-type-id child) (get-in entry [:owner :input-type-fn-id]))
                   (= 1 (count (get-in entry [:owner :parent-ids])))
                   (or (and (empty? (:scoped-inputs child)) (not-any? :address (vals (:configurations child))))
                       (let [proof (get-in package [:closure-baselines id])]
                         (and (= :authored-source-equivalent (:verification proof))
                              (migration/same-edn? (inline-use-evidence (:v2 proof))
                                                   (inline-use-evidence child)))))
                   ;; Scoped configuration rows must also match the certified
                   ;; child above. Pins are checked by check-type-provenance!.
                   (every? (fn [config]
                             (or (nil? (:row config))
                                 (and (:address config)
                                      (or (= "ref" (get-in config [:row :expression-kind]))
                                          (rows/default-source? (:row config))))
                                 (exact-annotation? (:owner entry) (:contract child) config)))
                           (vals (:configurations child))))
      (reject! :unsupported-scope-declaration fn-id))
    (when (contains? (:originals package) id) (reject! :conflicting-inline-declaration id))
    child))


(defn- inline-entries
  [package {:keys [bindings inline-definitions] :as v2} generated]
  (let [edges (into {} (map (juxt :id identity)) bindings)
        fragments (into {} (map (juxt (comp :id :owner) :list-fragment)) generated)]
    (mapv (partial inline-entry package v2 edges fragments) inline-definitions)))


(defn- verified-record-parents
  "Freeze secondary record parents as named type declarations. The primary
   parent, separately referenced types and explicit roots require execution evidence."
  [package owner resolve-named]
  (into {} (keep (fn [id]
                   (let [declaration (get-in package [:declarations id])]
                     ;; A primary record is executable when it is the constructor
                     ;; root, not an alternative implementation of a native sibling.
                     (when (and (map? (:type declaration)) (= id (first (:parent-ids owner)))
                                (some #(not (map? (get-in package [:declarations % :type])))
                                      (rest (:parent-ids owner))))
                       (reject! :named-record-evidence-required id))
                     (when (and (map? (:type declaration)) (not= id (first (:parent-ids owner))))
                       (let [name (keyword (:namespace declaration) (name (:name declaration)))
                             evidence (resolve-named name)]
                         (when-not (and (= id (:id evidence)) (= :type (:kind evidence))
                                        (= (:type declaration) (:body evidence)))
                           (reject! :named-record-evidence-required id))
                         [id name])))))
        (:parent-ids owner)))


(defn- legacy-reference-slot
  [{:keys [legacy-graph closure-baselines prepared]} owner bindings]
  (let [{:keys [legacy-leaf verification]} (get closure-baselines owner)
        {:keys [row slot-id]} legacy-leaf]
    (when (and (= :authored-source-equivalent verification) (= "ref" (:expression-kind row))
               (= owner (:fn-id row)) (uuid? slot-id) (some #{row} bindings)
               legacy-graph (empty? (get-in legacy-graph [:children-by-fn owner])))
      (let [{:keys [stored-slot binding]} (readers/selected-binding legacy-graph (::readers/frozen-roots prepared) owner)]
        (when (and (= slot-id stored-slot) (= row binding))
          [(:id row) slot-id])))))


(defn- with-original-writer-pins
  [package {:keys [fn-id bindings] :as entry}]
  (let [{:keys [verification captured-inputs source]} (get-in package [:closure-baselines fn-id])
        graph (:legacy-graph package)]
    (if (and (= :authored-source-equivalent verification) (:joint-writers captured-inputs))
      (reduce (fn [entry {:keys [field source-field slot-id row]}]
                (if-let [pin (:type-override-fn-id row)]
                  (let [original (get-in graph [:binding-by-fn-slot [fn-id slot-id]])
                        spec (get-in source [:args source-field])
                        config (get-in entry [:configurations [field]])
                        actual (filter #(= (:id row) (:id %)) bindings)]
                    (when-not (and (= #{:ref :type} (set (keys spec))) (= (:type spec) (:type config))
                                   (= fn-id (:fn-id row) (:fn-id original))
                                   (uuid? slot-id) (= slot-id (:slot-id original))
                                   (= (ids/binding-id fn-id slot-id) (:id original) (:id row))
                                   (uuid? (:ref-fn-id row)) (= (:ref-fn-id original) (:ref-fn-id row))
                                   (= pin (:type-override-fn-id original) (:type-override-fn-id config) (get-in graph [:slot-map slot-id :type-fn-id]))
                                   (= [row] actual)
                                   (= [] (:scope-path row)) (= "ref" (:expression-kind row))
                                   (= [(ids/slot-id fn-id field)] (:target-path config) (:target-path row)))
                      (reject! :configuration-evidence-required fn-id))
                    (assoc-in entry [:configurations [field] ::original-writer-slot] slot-id))
                  entry))
              entry (:initializers captured-inputs))
      entry)))


(defn- verified-entry-tree
  [package {:keys [fn-id list-builders] :as v2} resolve-named]
  (let [generated (mapv (partial list-signature/entry fn-id (get-in package [:prepared :name->id]) resolve-named)
                        (vals list-builders))
        children (inline-entries package v2 generated)
        owner (with-original-writer-pins package (update (owned-declaration v2) :bindings into (mapcat :owner-bindings generated)))
        records (verified-record-parents package (:owner owner) resolve-named)
        lexical (legacy-reference-slot package fn-id (:bindings owner))]
    (into (conj generated (cond-> owner (seq records) (assoc :record-parents records) lexical (assoc :legacy-reference-slot lexical)))
          (mapcat #(verified-entry-tree package % resolve-named))
          children)))


(defn- original-projection-links
  [legacy entry]
  (let [owner (:id (:owner entry))
        rows (set (map :row (vals (:scoped-inputs entry))))]
    (into {} (keep (fn [{:keys [kind source-path source-slot-id scope-certificate]}]
                     (let [row (:row scope-certificate)
                           field (second source-path)]
                       (when (and (= :declaration kind) (simple-keyword? field) (= [:args field] source-path)
                                  (uuid? source-slot-id) (rows row) (= "projection" (:expression-kind row))
                                  (= owner (:fn-id row)) (= [(ids/slot-id owner field)] (:projection-path row)))
                         (when-not (= [source-slot-id] (:target-path row))
                           (reject! :unproved-optional-native-reader owner))
                         [(first (:projection-path row)) source-slot-id])))) (:arguments legacy))))


(defn- original-inherited-readers
  [legacy entry]
  (let [owner (get-in entry [:owner :id])
        origins (into {} (for [{:keys [kind source-path source-slot-id]} (:arguments legacy)
                               :let [[_ field] source-path]
                               :when (and (= :declaration kind) (= [:args field] source-path)
                                          (simple-keyword? field) (uuid? source-slot-id))]
                           [(ids/slot-id owner field) source-slot-id]))]
    (into {} (for [{:keys [address row named-leaf? inherited-reader-slot]} (vals (:scoped-inputs entry))
                   :let [[field] (:projection-path row)]
                   :when (and named-leaf? (uuid? inherited-reader-slot) (= inherited-reader-slot (get origins field))
                              (= owner (:fn-id row)) (= "projection" (:expression-kind row))
                              (= [field] (:projection-path row)) (= [] (:projection-scope-path row))
                              (= address [[owner (:scope-path row)] (:target-path row)]))]
               [(:id row) {:row row :reader inherited-reader-slot}]))))


(defn- original-callback-bindings
  [legacy entry]
  (into {} (for [{:keys [kind origin scope-certificate]} (:arguments legacy)
                 :let [{:keys [row public-path original-mapped-callback? original-parameters]} scope-certificate]
                 :when (and (= :binding kind) (or original-mapped-callback? original-parameters)
                            (= (:binding-id origin) (:id row)) (= (:id (:owner entry)) (:fn-id row))
                            (= row (get-in entry [:scoped-inputs public-path :row])))]
             [(:id row) (select-keys scope-certificate [:original-mapped-callback? :original-parameters])])))


(defn- record-source-context
  "Retain verified rich fields erased by the physical V1 type FK. Descriptor
   resolution still checks every source shape against its original field row."
  [ctx id body]
  (loop [ctx ctx pending [[id body]]]
    (if-let [[owner body] (peek pending)]
      (let [fields (mapv #(get-in ctx [:fields (:slot-id %)]) (get-in ctx [:members owner]))
            children (for [{:keys [name type-fn-id]} fields
                           :let [type (get body (keyword name))]
                           :when (map? type)] [type-fn-id type])
            witnesses (into {} (map (fn [{:keys [id name type-fn-id]}]
                                      [[id type-fn-id] (get body (keyword name))])) fields)]
        (recur (cond-> (-> ctx (assoc-in [:type-bodies owner] body)
                           (update :source-field-types merge witnesses))
                 (empty? body) (assoc-in [:members owner] []))
               (into (pop pending) children)))
      ctx)))


(defn- record-execution-entry
  [v2 resolve-named]
  (let [source (:source v2)
        id (:fn-id v2)
        evidence (named-types/evidence {} resolve-named {} [(:type source)])
        records (module/unique-records (vec (concat (:declaration-records v2)
                                                    (mapcat val (:type-rows evidence)))))
        grouped (group-by :kind records)
        ctx (context/build-context
              (assoc evidence
                     :fns (into {} (map (juxt :id identity)) (:fn grouped))
                     :fields (into {} (map (juxt :id identity)) (:slot grouped))
                     :members (group-by :fn-id (:fn-slot grouped))))
        ctx (record-source-context ctx id (:type source))]
    (when-not (and (map? (:type source)) (constructor/record-row? ctx id)
                   (= (:type (descriptor/resolve-descriptor ctx id))
                      (context/call-with-types ctx #(types/resolve-alias (:type source)))))
      (reject! :named-record-evidence-required id))
    (assoc (owned-declaration v2) :record-constructor? true
           :input-type-id id :contract (descriptor/resolve-descriptor ctx id)
           :declaration-records (vec records) :bindings [])))


(defn- closure-entries
  [package id resolve-named]
  (let [{:keys [verification blockers v2 legacy implicit-legacy]} (plan-entry package id)]
    (when-not (= :authored-source-equivalent verification)
      (throw (ex-info "Unverified dependency in source closure"
                      {:type :input/source-snapshot :code :unverified-source-declaration
                       :fn-id id :blockers (mapv :code blockers)})))
    (when-not (or (:input-type-id v2) (map? (get-in v2 [:source :type])))
      (reject! :unsupported-scope-declaration id))
    (mapv (fn [entry]
            (if (seq (:scoped-inputs entry))
              (assoc entry :original-projection-links (original-projection-links (or implicit-legacy legacy) entry)
                     :original-callback-bindings (original-callback-bindings (or implicit-legacy legacy) entry)
                     :original-inherited-readers (original-inherited-readers (or implicit-legacy legacy) entry))
              entry))
          (if (map? (get-in v2 [:source :type]))
            [(record-execution-entry v2 resolve-named)]
            (verified-entry-tree package v2 resolve-named)))))


(defn- declaration-evidence
  "Compare verified rows and rich declarations, not alternate spelling of bind.
   The round trip already checked inline-body against its enclosing source;
   expression, origins and child evidence retain its resolved meaning."
  [entry]
  (cond-> (dissoc entry :inline-body)
    (:source entry) (update :source dissoc :bind)
    (:inline-definitions entry) (update :inline-definitions #(update-vals % declaration-evidence))))


(defn- add-closure-entry
  [entries {:keys [owner] :as entry}]
  (let [id (:id owner)]
    (when (and (contains? entries id)
               (not (migration/same-edn? (declaration-evidence (get entries id))
                                         (declaration-evidence entry))))
      (reject! :conflicting-declaration-record id))
    (assoc entries id entry)))


(defn- declaration-package
  [package id]
  (if (contains? (:originals package) id)
    package
    (if-let [{:keys [declaration]} (when-let [index (:inline-origins package)]
                                     (origins/declaration @index id))]
      ;; The child keeps its parser UUID and exact enclosing source location.
      ;; Its own authored rows still need the ordinary complete round trip.
      (assoc-in package [:originals id] [declaration])
      (reject! :missing-original-declaration id))))


(defn- declaration-provider
  "Use the prepared V2 declarations of a proved dependency, including its
   private helpers, only under the original source and native signatures."
  [package inherited id roots]
  (if-let [{normalized :package frozen :roots :keys [original donors]} (get-in package [:query-lookups id])]
    (do
      (when-not (and (= [original] (get-in package [:originals id]))
                     (every? #(= (get roots %) (get frozen %)) donors))
        (reject! :normalized-declaration-mismatch id))
      normalized)
    inherited))


(defn- closure
  [package roots resolve-named signatures]
  (loop [pending (mapv #(vector % package true) roots) entries {}]
    (if-let [[id inherited root?] (peek pending)]
      (cond
        (and (not root?) (get-in package [:query-lookups id :terminal-proof?]))
        (reject! :closed-owner-proof-required id)

        (contains? entries id)
        (recur (pop pending) entries)

        :else
        (let [provider (declaration-provider package inherited id signatures)
              added (closure-entries (declaration-package provider id) id resolve-named)
              parents (mapcat (fn [{:keys [owner record-parents]}]
                                (remove (or record-parents {}) (:parent-ids owner))) added)
              refs (into [] (comp (mapcat :bindings) (keep :ref-fn-id)) added)
              dependencies (into [] (map #(vector % provider)) (concat parents refs))]
          (recur (into (pop pending) dependencies) (reduce add-closure-entry entries added))))
      entries)))


(defn- merge-record
  [records {:keys [kind id] :as row}]
  (let [prior (get-in records [kind id])]
    (when (and prior (not (migration/same-edn? prior row)))
      (reject! :conflicting-declaration-record id))
    (assoc-in records [kind id] row)))


(defn- contract-fields
  [entry]
  (rest (tree-seq :fields :fields (:contract entry))))


(defn- source-field-types
  [entries]
  (reduce (fn [witnesses {:keys [id type-id type]}]
            (let [key [id type-id]]
              (when (and (contains? witnesses key) (not= (get witnesses key) type))
                (reject! :conflicting-source-field-type id))
              (assoc witnesses key type)))
          {} (into [] (comp (mapcat contract-fields) (remove (comp keyword? :type))) (vals entries))))


(defn- exact-projection-pin?
  [type-ids contract row {:keys [target-path type type-override-fn-id]} type-rows]
  (let [field-by-id (into {} (map (juxt :id identity)) (:fields contract))
        target (get field-by-id (first target-path))
        source (get field-by-id (first (:projection-path row)))]
    (and (= "projection" (:expression-kind row)) (= [] (:scope-path row) (:projection-scope-path row))
         (= [(:id target)] target-path) (= [(:id source)] (:projection-path row))
         (uuid? type-override-fn-id) (= type-override-fn-id (:type-override-fn-id row) (or (precise/correction-type-id type-rows type-ids (:type-id contract) source) (:type-id source)))
         (= type (:type source))
         (or (descriptor/stored-source-type? type type-override-fn-id type-ids)
             (rich/inline-record-return? type-rows type-override-fn-id type type-ids)
             (and type-rows (= type-override-fn-id (rich/projected-callable-id (:fn-id row) target-path (:projection-path row)
                                                                               contract type-rows type type-ids)))))))


(defn- exact-reference-pin?
  [type-ids owner source contract {:keys [id fn-id scope-path target-path expression-kind ref-fn-id
                                          value-present type-override-fn-id]}
   {:keys [type] :as config} type-rows]
  (let [field (some #(when (= [(:id %)] target-path) %) (:fields contract))]
    (and field (= target-path (:target-path config)) (= "ref" expression-kind) (= [] scope-path)
         (uuid? fn-id) (= (:id owner) fn-id) (= id (ids/binding-id fn-id (or (::original-writer-slot config) (:id field))))
         (uuid? ref-fn-id) (false? value-present)
         (= {:type type} (get-in source [:configure [(:name field)]]))
         (= :ref (first (get-in source [:bind (:name field)])))
         (uuid? type-override-fn-id) (= type-override-fn-id (:type-override-fn-id config))
         (not (types/type-any? types/type-var? type))
         (or (descriptor/stored-source-type? type type-override-fn-id type-ids)
             (and (= id (:binding-id config)) (= ref-fn-id (:ref-fn-id config))
                  (rich/callable-field? type-rows type-override-fn-id type type-ids))))))


(defn- exact-literal-pin?
  [owner source contract binding {:keys [target-path type type-override-fn-id]}]
  (let [field (some #(when (= [(:id %)] target-path) %) (:fields contract))
        name (:name field)
        value (:value binding)]
    (and field (= "value" (:expression-kind binding)) (true? (:value-present binding))
         (nil? (:resolver-fn-id binding)) (= [] (:scope-path binding))
         (= (:id owner) (:fn-id binding)) (= (:id binding) (ids/binding-id (:id owner) (:id field)))
         (contains? #{:null :bool :int :float :text :keyword :uuid} type)
         (= type (literals/classify-literal value))
         (= (ids/primitive-fn-id type) type-override-fn-id (:type-override-fn-id binding))
         (= {:type type} (get-in source [:configure [name]]))
         (migration/same-edn? [:value value] (get-in source [:bind name])))))


(defn- original-type-pin
  [type-ids owner source contract bindings {:keys [target-path] :as config} & [type-rows]]
  (let [binding (some #(when (= target-path (:target-path %)) %) bindings)]
    (when (and binding (or (exact-projection-pin? type-ids contract binding config type-rows)
                           (exact-reference-pin? type-ids owner source contract binding config type-rows)
                           (exact-literal-pin? owner source contract binding config)))
      binding)))


(defn- exact-scoped-rename-pin?
  [type-ids {:keys [fn-id owner contract source scoped-inputs]} path {:keys [row type address type-override-fn-id]}]
  (let [parsed (get scoped-inputs path)
        [alias-name] (:lexical-source-names parsed)
        [field] (:projection-path row)
        slot (some #(when (= field (:id %)) %) (:fields contract))]
    (and (:lexical-rename parsed) (= row (:row parsed)) (= address (:address parsed))
         (= (or (:id owner) fn-id) (:fn-id row)) (= "projection" (:expression-kind row))
         (= (:id row) (ids/binding-id (:fn-id row) (first (:target-path row))))
         (= field (ids/slot-id (:fn-id row) alias-name)) (= [alias-name] (get-in source [:bind path 1]))
         (= {:type type} (get-in source [:configure path]))
         (= type-override-fn-id (:type-override-fn-id row) (:type-id slot))
         (descriptor/stored-source-type? type type-override-fn-id type-ids))))


(defn- exact-scoped-reference-pin?
  [type-ids {:keys [source scoped-inputs]} path {:keys [row type address type-override-fn-id]}]
  (let [binding (get scoped-inputs path)]
    (and (< 1 (count path)) (= :ref (get-in binding [:expression :kind]))
         (= row (:row binding)) (= address (:address binding))
         (= {:type type} (get-in source [:configure path]))
         (uuid? type-override-fn-id) (= type-override-fn-id (:type-override-fn-id row))
         (descriptor/stored-source-type? type type-override-fn-id type-ids))))


(defn- exact-scoped-default?
  [{:keys [source owner scoped-inputs bindings binding-state contract]} path {:keys [row default address]}]
  (let [from (second default)
        producer (if (= 1 (count from))
                   (let [id (:id owner)
                         field (first from)
                         slot (ids/slot-id id field)
                         address [[id []] [slot]]
                         state (get binding-state address)
                         [writer & more] (filter #(= (:id %) (:binding-id state)) bindings)]
                     (when (and (some #(= [slot field] ((juxt :id :name) %)) (:fields contract))
                                (empty? more)
                                (case (:expression-kind writer)
                                  "ref" (and (= :ref (first (get-in source [:bind field])))
                                             (= {:kind :ref :fn-id (:ref-fn-id writer)} (:expression state)))
                                  "value" (and (true? (:value-present writer))
                                               (migration/same-edn? [:value (:value writer)] (get-in source [:bind field]))
                                               (migration/same-edn? {:kind :value :value (:value writer)} (:expression state)))
                                  false)
                                (= [[] [slot]] ((juxt :scope-path :target-path) writer)))
                       {:address address :row writer}))
                   (get scoped-inputs from))
        producer-row (:row producer)
        [[id uses] [field]] address]
    (and (= {:default default} (get-in source [:configure path]))
         (scoped-source/projected-default? {:default default})
         (nil? (get scoped-inputs path))
         (= id (:id owner) (:fn-id row) (:fn-id producer-row))
         (contains? #{"value" "ref"} (:expression-kind producer-row))
         (some #{row} bindings) (some #{producer-row} bindings)
         (rows/default-source? row)
         (= address [[id (:scope-path row)] (:target-path row)])
         (if (seq uses)
           (= (:id row) (migration/derived-id :default-projection id uses field))
           (and (= path [(:name (descriptor/find-node contract [field]))])
                (= (:id row) (ids/binding-id id field))
                (not= field (first (:projection-path row)))
                (= [] (:projection-scope-path row))))
         (= (:address producer) [[id (:projection-scope-path row)] (:projection-path row)]))))


(defn- optional-rename-bindings
  [entries fields roots]
  (let [any-id (ids/primitive-fn-id :any)
        json-id (ids/primitive-fn-id :jsonb)
        stringifier (ids/fn-id "core.strings" :to-str)
        string-value (ids/slot-id stringifier :value)
        text-id (ids/fn-id "core.refinements" :nullable-text)
        string-impl (get roots stringifier)
        get-coll (ids/slot-id (ids/fn-id "core.collections" :get) :coll)]
    (into {}
          (for [{:keys [owner bindings declaration-records] :as entry} (vals entries)
                :let [owner-id (:id owner)
                      owned-fields (into #{}
                                         (keep #(when (= owner-id (:fn-id %)) (:slot-id %)))
                                         declaration-records)]
                {:keys [id fn-id target-path projection-path scope-path projection-scope-path expression-kind type-override-fn-id]} bindings
                :let [[source-id] projection-path
                      [target-id] target-path
                      source (get fields source-id)
                      json-lookup? (and (= target-id get-coll) (= json-id type-override-fn-id (:type-fn-id source))
                                        (= any-id (get-in fields [target-id :type-fn-id])))
                      nullable-text? (or (nullable-operands/empty-text-fallback? roots entry target-id type-override-fn-id source)
                                         (and (= string-value target-id) (= [stringifier] (:parent-ids owner))
                                              (= text-id type-override-fn-id (:type-fn-id source))
                                              (= ["core.strings" :to-str '{:value a} :text #{}]
                                                 ((juxt :namespace :name :args :return :effects) string-impl))
                                              (= {:type :nullable-text :required false :default nil}
                                                 (get-in entry [:source :input (keyword (:name source))]))))]
                :when (and (= "projection" expression-kind)
                           (= owner-id fn-id) (= [] scope-path projection-scope-path)
                           (= [source-id] projection-path) (= [target-id] target-path)
                           (uuid? target-id) (contains? owned-fields source-id)
                           (= id (ids/binding-id owner-id target-id))
                           (= target-id (:source-slot-id source))
                           (false? (:required source))
                           (or json-lookup? nullable-text? (= any-id (:type-fn-id source) (get-in fields [target-id :type-fn-id]))))]
            [id (cond-> {:origin-fn-id owner-id :source-id source-id :target-id target-id}
                  json-lookup? (assoc :type :jsonb)
                  nullable-text? (assoc :type [:union :null :text]))]))))


(defn- snapshot
  [entries markers named roots]
  (let [type-rows (group-by :id (mapcat :declaration-records (vals entries)))
        {fns :fn fields :slot members :fn-slot bindings :input-binding}
        (reduce merge-record {} (concat (mapcat val (:type-rows named))
                                        (mapcat #(concat (domains/storage-declarations %) (:bindings %)) (vals entries))))
        inputs (into {} (map (fn [{:keys [input-type-id contract]}] [input-type-id (:type contract)])) (vals entries))
        inline-inputs (into {} (comp (mapcat contract-fields)
                                     (filter #(and (uuid? (:type-id %)) (types/record-type? (:type %)) (seq (:fields %))))
                                     (map (juxt :type-id :type))) (vals entries))
        record-returns (into {} (keep (fn [{:keys [owner source]}]
                                        (let [type (:return-type source)]
                                          (when (types/record-type? type) [(:return-type-fn-id owner) type])))) (vals entries))
        return-fields (into {} (for [[type-id type] record-returns
                                     [name field-type] type
                                     :when (vector? field-type)
                                     :let [field-id (ids/slot-id type-id name)]]
                                 [[field-id (get-in fields [field-id :type-fn-id])] field-type]))]
    (context/build-context
      (assoc (dissoc named :type-rows)
             :fns (or fns {}) :fields (or fields {}) :bindings (or bindings {})
             :source-native-field-links
             (into {} (keep (fn [[id entry]]
                              (when-let [links (get-in entry [:origin-ledger :mapping :native-field-links])]
                                [id links]))) entries)
             :source-original-projections (into {} (mapcat :original-projection-links) (vals entries))
             :source-optional-renames (optional-rename-bindings entries fields roots)
             :source-legacy-reference-slots (into {} (keep :legacy-reference-slot) (vals entries))
             :source-scoped-references
             (into {} (for [[owner {callbacks :original-callback-bindings :keys [scoped-inputs]}] entries
                            {:keys [address row expression]} (vals scoped-inputs)
                            :when (and (= :ref (:kind expression)) (= owner (:fn-id row)) (seq (:scope-path row))
                                       (= address [[owner (:scope-path row)] (:target-path row)])
                                       (= expression {:kind :ref :fn-id (:ref-fn-id row)}))]
                        [(:id row) (merge {:address address :row row} (get callbacks (:id row)))]))
             :source-inherited-readers (into {} (mapcat :original-inherited-readers) (vals entries))
             :source-reference-aliases
             (into {} (map (juxt :reference-binding-id identity))
                   (mapcat #(vals (get-in % [:origin-ledger :mapping :occupied-reference-aliases])) (vals entries)))
             :members (merge (zipmap (keys inputs) (repeat [])) (group-by :fn-id (vals members)))
             :type-bodies (merge (:type-bodies named) inputs inline-inputs record-returns)
             :source-return-types
             (into {} (keep (fn [[id {:keys [owner source list-implementation]}]]
                              (let [type-id (:return-type-fn-id owner)
                                    return (:return-type source)]
                                (cond
                                  list-implementation [[id type-id] (get-in list-implementation [:root-entry :return])]
                                  (rich/erased-return? type-id return (:alias-ids named)) [[id type-id] return]))))
                   entries)
             :source-list-fragments (into {} (keep (fn [[id entry]]
                                                     (when-let [fragment (:list-fragment entry)] [id fragment]))) entries)
             :source-field-types (merge (:source-field-types named) (source-field-types entries) return-fields)
             :source-binding-types
             (into {}
                   (for [{:keys [owner source contract configurations bindings]} (vals entries)
                         [path {:keys [row type type-override-fn-id] :as config}] configurations
                         :when type-override-fn-id
                         :let [binding (if row
                                         (when (or (exact-annotation? owner contract config)
                                                   (exact-scoped-rename-pin? (:alias-ids named) (get entries (:id owner)) path config)
                                                   (exact-scoped-reference-pin? (:alias-ids named)
                                                                                (get entries (:id owner)) path config))
                                           row)
                                         (original-type-pin (:alias-ids named) owner source contract bindings config
                                                            type-rows))]
                         :when (and binding (not (types/fn-type? type))
                                    (descriptor/stored-source-type? type type-override-fn-id (:alias-ids named)))]
                     [[(:id binding) type-override-fn-id] type]))
             :markers markers))))


(defn- root-id
  [context id]
  (let [order (inheritance/declaration-order context id)
        roots (filterv #(empty? (get-in context [:fns % :parent-ids])) order)
        native (filterv #(not (constructor/record-row? context %)) roots)
        roots (if (seq native) native roots)]
    (when-not (= 1 (count roots)) (reject! :multiple-implementation-roots id))
    (first roots)))


(defn- local-return-name
  [{:keys [source owner]}]
  (let [{module-ns :namespace type :return-type} source]
    (when (and (string? module-ns) (simple-keyword? type) (not (types/primitive? type))
               (= (:return-type-fn-id owner) (ids/fn-id module-ns type)))
      (keyword module-ns (name type)))))


(defn- optional-alias-field-default?
  [type-rows {:keys [owner input-type-id declaration-records origin-ledger]} {:keys [id type-id declaration required] :as field}]
  (and (= {:type (:type field) :required false :default nil} declaration)
       (types/subtype? :null (types/resolve-alias (:type field)))
       (false? required) (contains? field :default) (nil? (:default field))
       (some #(and (= :slot (:kind %)) (= id (:id %)) (= type-id (:type-fn-id %))
                   (false? (:required %)) (uuid? (:source-slot-id %))) (get type-rows id))
       (some (fn [{membership :id :as row}]
               (let [{original :id declaring :fn-id} (get-in origin-ledger [:mapping :memberships membership])]
                 (and (uuid? declaring) (= id (ids/slot-id declaring (:name field)))
                      (= original (ids/fn-slot-id declaring id))
                      (= membership (migration/derived-id :membership (:id owner) original))
                      (= [:fn-slot membership input-type-id id {:value nil}]
                         ((juxt :kind :id :fn-id :slot-id :input-default) row)))))
             declaration-records)))


(defn- proven-public-field-default?
  [{:keys [owner source declaration-records origin-ledger input-type-id]} {:keys [id name type declaration]}]
  (let [proof (get-in origin-ledger [:public-inputs id])
        expected (select-keys proof [:type :required :default])
        member (some #(when (= [input-type-id id] ((juxt :fn-id :slot-id) %)) %) declaration-records)]
    (and proof (contains? proof :default) (nil? (:default proof))
         (= name (:field proof)) (= type (:type proof)) (= id (ids/slot-id (:id owner) name))
         (= expected declaration (get-in source [:input name]))
         (= {:value nil} (:input-default member)))))


(defn- exact-named-callable-pin?
  [entries named rows-by-id owner field path {:keys [row type type-override-fn-id named-callable-parent-binding]}]
  (when named-callable-parent-binding
    (let [[parent & other] (:parent-ids owner)
          entry (get entries parent)
          pin (get-in entry [:configurations path])
          prior (:row pin)
          slot (:id field)]
      (and (empty? other) (= path [(:name field)]) (uuid? slot)
           (= :any (:type field)) (= (:type-id field) (ids/primitive-fn-id :any))
           (= parent (:fn-id prior)) (= named-callable-parent-binding (:id prior))
           (some #{prior} (:bindings entry))
           (rich/exact-self-pin? (:owner entry) field pin rows-by-id)
           (= (get-in named [:alias-ids type]) type-override-fn-id)
           (get-in named [:type-origins type-override-fn-id :fn-type])
           (types/subtype? (types/resolve-alias type) (:type pin))
           (= row (assoc prior :id (ids/binding-id (:id owner) slot) :fn-id (:id owner)
                         :type-override-fn-id type-override-fn-id))))))


(defn- check-type-provenance!
  [entries named type-rows {:keys [source contract owner configurations bindings] :as entry}]
  (let [named-ids (:alias-ids named)
        primitives (ids/primitive-fn-ids)
        type-ids (merge primitives named-ids)
        return (:return-type source)]
    ;; A v1 storage primitive may erase an authored rich field or return.
    ;; Only freeze types whose declared forms match their exact row IDs.
    ;; A base field's documenting :value stays metadata, never a binding/default.
    (when-not (every? (fn [[path {:keys [row target-path] :as config}]]
                        (if row
                          (let [field (some #(when (= [(:id %)] target-path) %) (:fields contract))]
                            (and (some #{row} bindings)
                                 (or (nil? (:named-refinement-pin config))
                                     (= (:type-override-fn-id config) (get named-ids (:type config))))
                                 (or (exact-scoped-default? entry path config)
                                     (exact-annotation? owner contract config)
                                     (exact-named-callable-pin? entries named type-rows owner field path config)
                                     (rich/exact-self-pin? owner field config type-rows)
                                     (exact-scoped-rename-pin? type-ids entry path config)
                                     (exact-scoped-reference-pin? type-ids entry path config))))
                          (original-type-pin type-ids owner source contract bindings config type-rows)))
                      configurations)
      (reject! :configuration-evidence-required (:id owner)))
    (when-not (and (or (and (seq (:parent-ids owner)) (nil? return))
                       (and (contains? type-ids return)
                            (= (get type-ids return) (:return-type-fn-id owner)))
                       (when-let [qualified (local-return-name entry)]
                         (= (get type-ids qualified) (:return-type-fn-id owner)))
                       (rich/erased-return? (:return-type-fn-id owner) return named-ids)
                       (rich/callable-field? type-rows (:return-type-fn-id owner) return named-ids)
                       (rich/inline-record-return? type-rows (:return-type-fn-id owner) return type-ids))
                   (every? (fn [{:keys [type type-id declaration] :as field}]
                             (or (rich/declared-record-input? type-rows field type-ids)
                                 (and (or (= type declaration)
                                          (and (map? declaration) (= type (:type declaration))
                                               (or (every? #{:type :required :description :value} (keys declaration))
                                                   (optional-alias-field-default? type-rows entry field)
                                                   (proven-public-field-default? entry field))))
                                      (or (descriptor/stored-source-type? type type-id named-ids)
                                          (receipts/corrected-source-field? type-rows named-ids entry field)
                                          (and (uuid? type-id) (= type-id (get named-ids type)))
                                          (rich/callable-field? type-rows type-id type named-ids)
                                          (rich/callback-list-field? type-rows type-id type named-ids)
                                          (rich/inline-record-return? type-rows type-id type type-ids)))))
                           (:fields contract)))
      (reject! :rich-type-source-required (:id owner)))))


(defn- rule-type-aliases
  [entries roots]
  (reduce (fn [aliases declared-aliases]
            (reduce-kv (fn [aliases type-alias qualified]
                         (when (and (contains? aliases type-alias) (not= qualified (get aliases type-alias)))
                           (reject! :conflicting-rule-type-alias nil))
                         (assoc aliases type-alias qualified))
                       aliases declared-aliases))
          {}
          (for [id (keys entries)
                :let [signature (get roots id)]
                :when (and (seq (:local-type-rule-evidence signature))
                           (signatures/local-type-rules? signature))]
            (:local-type-rule-aliases signature {}))))


(defn- rule-type-forms
  [entries roots]
  (let [fields (into #{} (keep (fn [[id {:keys [contract]}]]
                                 (when-let [argument (signatures/validated-type-argument (get roots id))]
                                   (some #(when (= argument (:name %)) (:id %)) (:fields contract))))) entries)]
    (for [entry (vals entries)
          {:keys [target-path value-present value]} (:bindings entry)
          :when (and value-present (= 1 (count target-path)) (contains? fields (first target-path)))]
      value)))


(defn- verified-context
  [package entries resolve-named roots]
  (let [type-forms (concat (::scoped-pin-types package)
                           (mapcat (comp vals :record-parents) (vals entries))
                           (keep local-return-name (vals entries))
                           (keep (fn [{:keys [record-constructor? source]}]
                                   (when record-constructor?
                                     (:type source))) (vals entries))
                           (rule-type-forms entries roots))
        named (named-types/evidence entries resolve-named (rule-type-aliases entries roots) type-forms)
        rows-by-id (group-by :id (mapcat :declaration-records (vals entries)))]
    (context/call-with-types
      (assoc named :markers (:markers package))
      (fn []
        (doseq [entry (vals entries) :when (not (or (:list-implementation entry) (:record-constructor? entry)))]
          (check-type-provenance! entries named rows-by-id entry))))
    (let [frozen (snapshot entries (:markers package) named roots)
          graph (:legacy-graph package)
          incoming (or (::writers/incoming graph) (delay (writers/incoming-uses graph)))
          ends (list-ends/certificates graph incoming (vals (:source-list-fragments frozen)))
          frozen (cond-> frozen (seq ends) (assoc :source-list-ends ends))]
      (doseq [[id entry] entries
              {:keys [positional-pin]} (vals (:configurations entry))
              :when positional-pin]
        (let [{:keys [field owner-id]} positional-pin]
          (when-not (and (some #{owner-id} (inheritance/declaration-order frozen id))
                         (positional-type/exact? positional-pin {:field field} frozen owner-id))
            (reject! :positional-type-origin-mismatch id))))
      frozen)))


(defn- native-implementation
  [context entries roots id base]
  (let [entry (get roots base)
        declaration (get entries base)
        readers (into {} (map (fn [[local native]] [native local])) (get-in context [:source-native-field-links id]))
        fields (get-in declaration [:contract :fields])
        args (into {} (map (juxt :name (comp types/resolve-alias :type))) fields)
        return (:return-type (:source declaration))]
    (when-not (and (= base (:fn-id entry)) (= (get-in declaration [:source :name]) (:name entry))
                   (= (:namespace declaration) (:namespace entry))
                   (= (set (:effects (:source declaration))) (:effects entry))
                   (= args (:args entry)) (= (types/resolve-alias return) (:return entry)))
      (reject! :implementation-signature-required base))
    ;; Audited callbacks use only binding facts and frozen type/signature policy.
    ;; A rule's additional named types must have verified source UUIDs too.
    (when-not (signatures/local-type-rules? entry)
      (reject! :rule-signature-view-required base))
    {:base-fn-id base :root-entry entry
     :argument-paths (into {} (map (fn [{:keys [name id]}] [name [(get readers id id)]])) fields)
     :argument-declarations (into {} (map (juxt :name identity)) fields)
     :optional-native-readers (into #{} (keep (fn [{:keys [id required]}]
                                                (let [local (get readers id)]
                                                  (when (and local (false? required)
                                                             (true? (get-in context [:fields local :required]))
                                                             (= id (get-in context [:fields local :source-slot-id])))
                                                    local)))) fields)}))


(defn- implementation
  [context entries roots id]
  (let [base (root-id context id)]
    (or (constructor/implementation context base)
        (native-implementation context entries roots id base))))


(defn- implementation-options
  [ctx entries roots]
  (context/call-with-types
    ctx
    (fn []
      {:implementations (into {} (map (fn [[id entry]]
                                        [id (or (:list-implementation entry) (implementation ctx entries roots id))])) entries)
       :check-expression (named-types/checked-expression ctx check/check-input-binding)
       :infer-signature check/infer-input-signature})))


(defn freeze-declarations
  "Freeze verified input declarations for source analysis without admitting
   an executable implementation or publishing its inferred signature."
  ([package function-ids] (freeze-declarations package function-ids {}))
  ([package function-ids roots]
   (let [package (assoc-in package [:prepared ::readers/frozen-roots] roots)
         resolve-named (named-types/lookup package (partial plan-entry package))
         entries (closure package function-ids resolve-named roots)]
     {:entries entries :context (verified-context package entries resolve-named roots)})))


(defn freeze-closure
  "Build the immutable stage-4 context and checker options from the original
   package preparation, verified v2 rows, and frozen rich implementation
   entries keyed by base UUID. Standalone custom type rules require a full
   signature view and are rejected here. Include any ref introduced by an overlay in
   the starting function IDs. A closure or type evidence gap is an error."
  [package function-ids roots]
  (let [{:keys [context entries]} (freeze-declarations package function-ids roots)]
    ;; The checker retains the narrowed callable at its field-read boundary.
    ;; An external function has no verified invocation signature. Executable
    ;; admission needs a proved graph closure or a suitable runtime validator.
    (doseq [[id {:keys [configurations contract owner]}] entries
            {:keys [row] :as config} (vals configurations)
            :when (and row (not (exact-annotation? owner contract config)))]
      (throw (ex-info "Execution requires proof of the callable field-read contract"
                      {:type :input/source-snapshot :code :callable-self-pin-obligation-required :fn-id id
                       :binding-id (:id row) :target-path (:target-path row) :type-override-fn-id (:type-override-fn-id row)})))
    {:context context :options (implementation-options context entries roots)}))


(defn freeze-source-analysis
  "Prepare verified declarations and checker options without an executable
   verdict. Source replay compares read obligations, and checked lowering
   must enforce each obligation before executing a compiled package."
  [package function-ids roots]
  (let [{:keys [context entries]} (freeze-declarations package function-ids roots)
        frozen {:context context :options (implementation-options context entries roots)}
        frozen (if (form-callback/decoder-use? frozen)
                 (form-callback/with-decoder frozen (plan-entry package form-callback/callback-id)) frozen)]
    (if (or (:staged-proposals package) (:installed-positional-projections package))
      (positional/replay frozen (:positional-products package) (:installed-positional-projections package))
      (positional/install frozen (:prepared package) roots))))


(defn positional-product
  "Collect only positional projection rows owned by one verified source definition or its inline declarations."
  [package entry roots]
  (when (and (= :authored-source-equivalent (:verification entry))
             (positional/potential-owner? (:prepared package) (:source entry) roots))
    (let [root (:identity entry)
          nodes (tree-seq (comp seq :inline-definitions) (comp vals :inline-definitions) (:v2 entry))
          family (into #{} (map :fn-id) nodes)
          ordinary (dissoc package :staged-proposals :installed-positional-projections)
          verified (positional/install-callbacks (freeze-source-analysis ordinary [root] roots) (:prepared package) roots)
          rows (filterv (comp family :fn-id) (:positional-projections verified))]
      (when (seq rows) {:rows (vec (sort-by :id rows)) :source (:source entry) :proposed (:proposed entry)}))))


(defn source-positional-product
  "Recheck a known positional owner against its actual original declaration and native signatures."
  [package owner roots]
  (let [[original & duplicates] (get-in package [:originals owner])]
    (when (and original (empty? duplicates) (positional/potential-owner? (:prepared package) original roots))
      (positional-product package (plan-entry package owner) roots))))


(defn terminal-product
  "Certify caller-owned literal rows after source equivalence. An import can
   recheck the row addresses against a separately authenticated V2 receipt."
  ([package entry roots] (terminal-product package entry roots false))
  ([package entry roots importing?]
   (when (and (= :authored-source-equivalent (:verification entry))
              (or importing? (:legacy-graph package))
              (some scoped-source/projected-default? (vals (get-in entry [:proposed :configure]))))
     (let [root (:identity entry)
           frozen (freeze-source-analysis (dissoc package :staged-proposals) [root] roots)
           rows (context/call-with-types (:context frozen) #(terminals/binding-rows frozen root (when-not importing? (:legacy-graph package))))]
       (when (seq rows) {:rows rows :source (:source entry) :proposed (:proposed entry)})))))


(defn terminal-source-product
  [package root roots importing?]
  (terminal-product package (plan-entry package root) roots importing?))


(defn freeze-invocation
  "Apply certified ordinary input bindings after declaration and source checking."
  [package root roots]
  (let [frozen (freeze-source-analysis package [root] roots)
        frozen (if (or (:staged-proposals package) (:installed-positional-projections package))
                 frozen
                 (positional/install-callbacks frozen (:prepared package) roots))
        products (:terminal-products package)
        certified (into {} (map (juxt :id identity)) (mapcat :rows (vals products)))
        installed (if (:staged-proposals package) (:installed-terminal-bindings package) certified)]
    (positional/replay frozen products installed)))


(defn- freeze-legacy-use
  [package owner roots {:keys [binding declarations pure-lookup? independent-operands?]}]
  (let [baseline (reduce (fn [package [declaration field]]
                           (when-not (contains? (get-in package [:declarations declaration :args]) field)
                             (reject! :missing-legacy-use-declaration declaration))
                           (-> (omit-arguments package declaration [field])
                               (update :closure-baselines dissoc declaration)))
                         package declarations)
        targets (cond-> [owner] (:ref-fn-id binding) (conj (:ref-fn-id binding)))
        {:keys [context options]} (freeze-source-analysis baseline targets roots)
        context (analysis/with-use-bindings context {owner [binding]})
        graph (analysis/analyze-effective-input context owner options)
        address [[owner []] (:target-path binding)]
        actual (get-in graph [:scopes [] :bindings address])
        mode (if (:ref-fn-id binding) :value :literal)]
    (when-not (and (= ((juxt :id :fn-id) binding) ((juxt :binding-id :origin-fn-id) actual))
                   (= mode (get-in actual [:reference :mode]))
                   (or (not independent-operands?)
                       (let [target (:ref-fn-id binding)
                             producer (analysis/analyze-effective-input context target options)
                             field (:name (descriptor/find-node (get-in graph [:scopes [] :configured-contract]) (:target-path binding)))]
                         (and (= :checked (:status producer)) (empty? (:diagnostics producer))
                              (scope/independent-local-producer? producer graph field binding))))
                   (or (not pure-lookup?) (= #{} (get-in graph [:scopes [] :signature :effects]))))
      (reject! :legacy-use-binding-mismatch owner))
    {:baseline baseline :graph graph}))


(defn replay-legacy-use
  "Analyze a legacy initializer at its final owner and retain its stored
   identity. This is a local typed comparison. It does not certify source
   emission or how other functions inherit the original declaration."
  [package legacy-graph owner roots]
  (if-let [selected (legacy-use/select-binding legacy-graph owner)]
    (:graph (freeze-legacy-use package owner roots selected))
    (reject! :unsupported-legacy-use owner)))


(defn migrate-legacy-leaf
  "Re-emit a checked lexical initializer as a binding on its local reader.
   The legacy graph must cover the whole corpus so inherited shadowing
   cannot disappear outside the declaring package."
  [package legacy-graph owner roots]
  (let [{:keys [binding stored-slot declarations] :as selected} (legacy-use/select-binding legacy-graph owner)
        [[_ old-name]] declarations
        source-path [:args old-name]
        entry (plan-entry package owner)
        [argument & more] (filter #(= source-path (:source-path %)) (get-in entry [:legacy :arguments]))
        [blocker & other-blockers] (:blockers entry)]
    (when-not (and (= owner (:fn-id binding)) (= [[owner old-name]] declarations)
                   (empty? (get-in legacy-graph [:children-by-fn owner]))
                   argument (empty? more) (:expression argument)
                   (= source-path (:source-path blocker))
                   (= :ref-scope-required (:code blocker)) (empty? other-blockers))
      (reject! :unsupported-legacy-leaf owner))
    (let [{:keys [baseline graph]} (freeze-legacy-use package owner roots selected)
          path (:target-path binding)
          fields (get-in graph [:scopes [] :configured-contract :fields])
          field (some #(when (= path [(:id %)]) (:name %)) fields)
          proposed (:proposed (plan-entry baseline owner))]
      (when-not (and (= :checked (:status graph)) (empty? (:diagnostics graph))
                     (every? #(or (= [:value-type :field-read] ((juxt :kind :trigger) %))
                                  (scope/container-check? graph %)) (:obligations graph))
                     (simple-keyword? field) proposed (not (contains? (:bind proposed) field))
                     (or (nil? (:inline-fn-id argument))
                         (and (= old-name field) (= (:inline-fn-id argument) (:ref-fn-id binding)))))
        (reject! :unverified-legacy-leaf owner))
      (let [candidate (assoc entry
                             :status :supported :blockers []
                             :proposed (assoc-in proposed [:bind field] (:expression argument))
                             :legacy-leaf {:row binding :slot-id stored-slot})]
        (first (:definitions (source/verify-module {:definitions [candidate]} (:prepared package))))))))


(defn- freeze-source-declarations
  [declarations roots]
  (let [entries (into {} (map (fn [{:keys [fn-id declaration-records] :as declaration}]
                                (let [owner (some #(when (and (= :fn (:kind %)) (= fn-id (:id %))) %)
                                                  declaration-records)]
                                  [fn-id (assoc declaration :owner owner)]))) declarations)
        ctx (verified-context {:markers (shapes/markers-snapshot)} entries {} roots)]
    {:context ctx :options (implementation-options ctx entries roots)}))


(defn freeze-primitive
  "Freeze a staged primitive without a legacy original or dependency context."
  [module root roots]
  (freeze-source-declarations [(primitive/prepare module root)] roots))


(defn freeze-literal-root
  "Freeze a composed root and its visible primitive parent from one v2 file."
  [module root roots visible-fn-ids]
  (freeze-source-declarations (primitive/prepare-literal-root module root visible-fn-ids) roots))


(defn- source-binding
  "Preserve the identity of a declaration that supplies a projected field
   at this use. Only the occurrence address is rebased under a reference."
  [owner by-id graph [scope path :as address]]
  (when-let [entry (get-in graph [:scopes (second scope) :bindings address])]
    (let [id (:binding-id entry)
          row (get by-id id)
          kind (:expression-kind row)]
      (when-not (and row (= (:fn-id row) (:origin-fn-id entry))
                     (empty? (:scope-path row)) (= path (:target-path row))
                     (= id (ids/binding-id (:fn-id row) (first path)))
                     (= kind (name (get-in entry [:expression :kind]))))
        (reject! :projection-source-binding-mismatch owner))
      {:address address :binding-id id :origin-fn-id (:fn-id row) :expression-kind kind})))


(defn- confirmed-projections
  [owner bindings graph]
  (let [by-id (into {} (map (juxt :id identity)) bindings)]
    (mapv (fn [{[scope path :as address] :from :as route}]
            (let [bound (get-in graph [:scopes (second scope) :bindings address])
                  id (:binding-id bound)
                  row (get by-id id)
                  supplied (source-binding owner by-id graph (:source route))]
              (when-not (and (= "projection" (:expression-kind row)) (= (:fn-id row) (:origin-fn-id bound))
                             (= path (:target-path row)) (= [scope (:projection-path row)] (:source route)))
                (reject! :projection-origin-mismatch owner))
              (cond-> (assoc route :binding-id id :origin-fn-id (:fn-id row) :proof (get-in graph [:proofs address]))
                supplied (assoc :source-binding supplied))))
          (:projections graph))))


(defn- projection-analysis
  [ctx owner options]
  (try
    {:graph (analysis/analyze-effective-input ctx owner (dissoc options :gap)) :gap (:gap options)}
    (catch clojure.lang.ExceptionInfo error
      (let [data (ex-data error)]
        (if (and (:implementations options) (= :conflicting-runtime-obligations (:code data)))
          ;; Preserve already verified source routes when signature inference
          ;; needs an unrepresented intersection of runtime checks. This is
          ;; an incomplete diagnostic view, never an executable certificate.
          {:graph (analysis/analyze-effective-input ctx owner (select-keys options [:check-expression]))
           :gap (select-keys data [:code :address])}
          (throw error))))))


(defn projection-readiness
  "Analyze verified rename rows at each traversed use with the scoped analyzer.
   Keep runtime obligations and missing implementation/signature coverage
   visible even when all field and binding identities are established."
  [package owner roots]
  (try
    (let [resolve-named (named-types/lookup package (partial plan-entry package))
          entries (closure package [owner] resolve-named roots)
          bindings (mapcat :bindings (vals entries))
          _ (when-not (some #(and (= "projection" (:expression-kind %)) (empty? (:scope-path %))) bindings) (reject! :missing-source-projection owner))
          ctx (verified-context package entries resolve-named roots)
          options (try (implementation-options ctx entries roots)
                       (catch clojure.lang.ExceptionInfo error
                         (if (#{:implementation-signature-required :rule-signature-view-required} (:code (ex-data error)))
                           {:check-expression (named-types/checked-expression ctx check/check-input-binding)
                            :gap (select-keys (ex-data error) [:code :fn-id])}
                           (throw error))))
          {:keys [graph gap]} (projection-analysis ctx owner options)
          projections (confirmed-projections owner bindings graph)]
      (cond-> (assoc (select-keys graph [:status :coverage :required-addresses :obligations :diagnostics])
                     :fn-id owner :projections projections)
        (empty? projections) (-> (assoc :status :incomplete) (update :diagnostics conj {:code :no-evaluated-projection}))
        gap (-> (assoc :status :incomplete) (update :diagnostics conj gap))))
    (catch clojure.lang.ExceptionInfo error
      (let [data (ex-data error)
            code (or (:code data) (when (= :types/check-failed (:type data)) :types/check-failed))]
        (if code
          {:fn-id owner :status :blocked :diagnostics [(assoc (select-keys data [:fn-id :blockers :address :reason]) :code code)]}
          (throw error))))))


(defn- with-callback-readers
  [context package owner roots]
  (let [prepared (:prepared package)
        witnesses (readers/owner-witnesses prepared owner roots (:legacy-graph package))]
    (assoc (merge context witnesses)
           :source-nested-callback-readers (memoize #(readers/callback-readers prepared % roots))
           :source-owner-producer-inputs? (partial readers/independent-owner-inputs? (:legacy-graph package) owner)
           :source-restored-owner-input (partial readers/restored-owner-input (:legacy-graph package) owner roots)
           :source-restored-public-input (partial readers/restored-public-input prepared (:legacy-graph package) owner roots)
           :source-query-parameters (query-parameters/boundaries (:query-lookups package)))))


(defn- freeze-capture-analysis
  [package owner targets roots]
  (let [frozen (freeze-source-analysis package targets roots)]
    (if (or (:staged-proposals package) (:installed-positional-projections package))
      frozen
      (positional/completed-dependencies frozen (:prepared package) roots (:positional-products package) owner))))


(defn- scoped-analysis-view
  [package owner roots entry paths witnesses]
  (let [baseline (omit-arguments package owner (mapv second paths))
        retained-use? (source-context/has-reference-use? (:prepared baseline) (get-in baseline [:declarations owner]))
        _ (when-not (or witnesses retained-use?)
            (reject! :missing-reference-use owner))
        targets (keep :ref-fn-id (filter #(= :binding (:kind %)) (get-in entry [:legacy :records])))
        {:keys [context options]} (freeze-capture-analysis baseline owner (into [owner] targets) roots)
        context (merge (with-callback-readers context package owner roots) witnesses)
        context (cond-> context witnesses (assoc ::scope/retained-use? retained-use?
                                                 ::scope/owner-structure (fn [signatures]
                                                                           (analysis/analyze-effective-input (update context :signatures merge signatures) owner (dissoc options :infer-signature)))))
        analyze #(analysis/analyze-effective-input %1 %2 options)
        original (delay (analyze context owner))]
    {:baseline baseline :paths paths :context context :entry entry
     :analyze (fn [candidate id]
                (if (and (identical? context candidate) (= id owner)) @original (analyze candidate id)))}))


(defn- scoped-analysis
  [package owner roots entry]
  (let [blockers (:blockers entry) paths (mapv :source-path blockers)]
    (when-not (and (seq paths) (every? #(= :ref-scope-required (:code %)) blockers)
                   (every? #(and (= 2 (count %)) (= :args (first %))) paths))
      (reject! :unsupported-scope-source owner))
    (scoped-analysis-view package owner roots entry paths nil)))


(defn- joint-scoped-analysis
  [package owner roots entry]
  (when (and (seq (:blockers entry)) (every? #(= :ref-scope-required (:code %)) (:blockers entry)))
    (let [witnesses (readers/owner-witnesses (:prepared package) owner roots (:legacy-graph package))
          index (some-> (:source-origin-cells witnesses) deref)
          writer-ids (into #{} (keep (fn [[origin contexts]]
                                       (when (and (= :writer (:kind origin)) (= owner (:fn-id origin))
                                                  (= [] (:uses origin)) (= [] (:callbacks origin))
                                                  (some #(= owner (get-in % [:binding :fn-id])) contexts))
                                         (:binding-id origin)))) (:initializers index))
          arguments (filter #(contains? writer-ids (get-in % [:origin :binding-id])) (get-in entry [:legacy :arguments]))
          paths (mapv :source-path arguments)]
      (when (and (:complete? index) (seq paths)
                 (= writer-ids (set (map #(get-in % [:origin :binding-id]) arguments)))
                 (= (count writer-ids) (count paths) (count (set paths)))
                 (every? #(and (= 2 (count %)) (= :args (first %))) paths)
                 (every? (set paths) (map :source-path (:blockers entry))))
        ;; Omit every writer together, including literals the old planner could
        ;; lower alone. Keep the actual original source and physical rows intact.
        (let [view (assoc entry :blockers (mapv #(hash-map :code :ref-scope-required :source-path %) paths))]
          (scoped-analysis-view package owner roots view paths witnesses))))))


(defn- scoped-certificates
  [package owner roots {:keys [entry paths context analyze]}]
  (scope/verify-bindings entry paths context analyze (readers/scoped-reader-witness (:prepared package) owner roots)))


(defn- captured-input-candidate?
  [{:keys [blockers legacy source]}]
  (let [paths (set (map :source-path blockers))
        arguments (filter #(contains? paths (:source-path %)) (:arguments legacy))
        [refs annotations] ((juxt filter remove) #(= :ref (first (:expression %))) arguments)]
    (and (= (count paths) (count arguments))
         (= 1 (count refs))
         (every? (fn [{:keys [source-path scoped-annotation]}]
                   (and scoped-annotation (= {:as (peek source-path)} (get-in source source-path))))
                 annotations))))


(defn- capture-public-cells
  [entry owner capture]
  (assoc capture :public-cells
         (when (:needs-public-cells? capture)
           (into [] (keep (fn [{:keys [public-receipt]}]
                            (when public-receipt (public-cells/plan (:source entry) owner public-receipt)))) (:anchors capture)))))


(defn- source-capture
  [capture]
  (dissoc capture :before :producer-graph :producer-graphs :original-contracts :original-operands))


(defn- joint-source-verifier
  [owner {:keys [entry paths context analyze]} baseline]
  ;; Derive a second recipe from immutable original inputs, never from the
  ;; candidate. Retain only source receipts, not an analyzer/whole graph per owner.
  (let [expected (some->> ((requiring-resolve 'graphden.input.source-scope/joint-owner-value-input) entry paths context analyze)
                          (capture-public-cells entry owner)
                          source-capture)
        original-source (:source entry)
        original-records (get-in entry [:legacy :records])]
    (fn [source records capture]
      (and (migration/same-edn? source original-source)
           (migration/same-edn? records original-records)
           (migration/same-edn? baseline (:baseline capture))
           expected
           (migration/same-edn? expected (dissoc capture :baseline))))))


(defn- migrate-captured-inputs
  [package owner roots {:keys [entry baseline] :as scoped} capture]
  (let [baseline-entry (plan-entry baseline owner)
        verifier (when (:joint-writers capture)
                   (joint-source-verifier owner scoped baseline-entry))
        prepared (cond-> (assoc (:prepared package) :fn-defs [(get-in package [:declarations owner])])
                   verifier (assoc-in [::source/joint-capture-verifiers owner] verifier))
        {:keys [anchors readers before] :as capture} (capture-public-cells entry owner capture)
        candidate (assoc entry :status :supported :blockers []
                         :captured-inputs (assoc (source-capture capture) :baseline baseline-entry)
                         :proposed (source/captured-input-proposal (:proposed baseline-entry) anchors readers (:public-cells capture)))
        checked-entry (first (:definitions (source/verify-module {:definitions [candidate]} prepared)))]
    (when-not (= :authored-source-equivalent (:verification checked-entry))
      (reject! (or (get-in checked-entry [:blockers 0 :code]) :unverified-captured-input) owner))
    (let [replay (cond-> (assoc-in package [:closure-baselines owner] checked-entry)
                   verifier (assoc-in [:prepared ::source/joint-capture-verifiers owner] verifier))
          {:keys [context options]} (freeze-capture-analysis replay owner [owner] roots)
          after (analysis/analyze-effective-input context owner options)]
      (let [plans (get-in checked-entry [:legacy-leaf :public-cells])]
        (scope/verify-captured-inputs before after
                                      (assoc capture :public-cells plans
                                             :readers (public-cells/materialized-readers owner readers plans))))
      (cond-> checked-entry verifier (assoc ::source/joint-capture-verifier verifier)))))


(defn verify-binding
  "Certify a single legacy flat binding when its native reference use can
   be identified uniquely. Returns private evidence for source replay."
  [package owner roots]
  (let [scoped (scoped-analysis package owner roots (plan-entry package owner))
        [certificate & more] (scoped-certificates package owner roots scoped)]
    (when (seq more) (reject! :single-scope-source-required owner))
    certificate))


(defn- add-scoped-form
  [owner proposed scope-certificate expression]
  (let [path (:public-path scope-certificate)
        configuration (:configuration scope-certificate)]
    (when (or (and expression (contains? (:bind proposed) path))
              (and configuration (contains? (:configure proposed) path)))
      (reject! :unsupported-scope-source owner))
    (cond-> proposed
      expression (assoc-in [:bind path] expression)
      configuration (assoc-in [:configure path] configuration))))


(defn- replay-scoped-forms
  "Write the checked reference inputs as explicit public paths in :bind and
   compare the complete v2 declaration with the original legacy source."
  [package owner {:keys [entry baseline]} certificates]
  (let [by-path (group-by :source-path certificates)
        arguments (mapv (fn [{:keys [source-path] :as arg}]
                          (let [[primary & copies] (get by-path source-path)]
                            (cond-> arg
                              primary (assoc :scope-certificate primary)
                              (seq copies) (assoc :scoped-copies copies))))
                        (get-in entry [:legacy :arguments]))
        scoped (into {} (keep (fn [{:keys [source-path expression scope-certificate]}]
                                (when scope-certificate [source-path expression]))) arguments)
        proposed (:proposed (plan-entry baseline owner))]
    (when-not (and proposed (= (set (keys scoped)) (set (keys by-path))))
      (reject! :unsupported-scope-source owner))
    (let [candidate (-> entry
                        (assoc :status :supported :blockers []
                               :proposed (reduce (fn [definition certificate]
                                                   (add-scoped-form owner definition certificate
                                                                    (scoped-source/proposed-expression certificate
                                                                                                       (get scoped (:source-path certificate)))))
                                                 proposed certificates))
                        (assoc-in [:legacy :arguments] arguments))]
      (first (:definitions (source/verify-module {:definitions [candidate]} (:prepared package)))))))


(defn- migrate-owner-value
  [package owner roots {:keys [entry paths context analyze] :as scoped}]
  (when-let [capture (scope/owner-value-input entry paths context analyze)]
    (migrate-captured-inputs package owner roots scoped capture)))


(defn- migrate-existing-readers
  [package owner roots {:keys [entry paths context analyze] :as scoped}]
  (try
    (replay-scoped-forms package owner scoped (scoped-certificates package owner roots scoped))
    (catch clojure.lang.ExceptionInfo failure
      (if (and (= :nonunique-reference-input (:code (ex-data failure))) (captured-input-candidate? entry))
        (try (migrate-captured-inputs package owner roots scoped
                                      (scope/captured-inputs entry paths context analyze
                                                             (readers/captured-input-witness (:prepared package) owner roots)))
             (catch clojure.lang.ExceptionInfo capture-error
               (if (= :unproved-captured-input (:code (ex-data capture-error)))
                 (throw failure)
                 (throw capture-error))))
        (throw failure)))))


(defn- owner-value-proof-rejection?
  [{:keys [type code]}]
  (case type
    :input/source-scope (contains? #{:incomplete-reference-analysis :unavailable-reference-input :unsupported-reference-use
                                     :reference-field-origin-mismatch :capture-replay-mismatch} code)
    :input/source-snapshot (contains? #{:unsupported-input-declaration :unverified-captured-input
                                        :unverified-scoped-input :unproved-default-source :field-projection-required
                                        :rich-type-source-required} code)
    nil (contains? #{:capture-reader-already-bound :capture-field-already-declared} code)
    false))


(defn- migrate-scoped-binding
  [package owner roots]
  (let [scoped (scoped-analysis package owner roots (plan-entry package owner))]
    (try
      (if (scope/routed-owner-value-required? (:entry scoped) (:paths scoped) (:context scoped) (:analyze scoped))
        (or (migrate-owner-value package owner roots scoped)
            (reject! :incomplete-routed-writer owner))
        (migrate-existing-readers package owner roots scoped))
      (catch clojure.lang.ExceptionInfo failure
        (let [{:keys [code type] :as data} (ex-data failure)
              cycle? (and (= :input/unresolved-contract type) (= :reference-cycle code))]
          (when-not (or cycle? (and (= :input/source-scope type) (#{:scope-replay-mismatch :nonunique-reference-input} code)))
            (throw failure))
          (or (try (migrate-owner-value package owner roots
                                        (cond-> scoped cycle? (assoc-in [:context ::scope/restored-cycle] data)))
                   (catch clojure.lang.ExceptionInfo alternative
                     (when-not (owner-value-proof-rejection? (ex-data alternative)) (throw alternative))))
              (throw failure)))))))


(defn migrate-binding
  "Prefer an existing reference-use proof. A legacy initializer that creates
   its own use needs whole-corpus evidence that the owner has no inheritors."
  [{:keys [legacy-graph] :as package} owner roots]
  (try
    (migrate-scoped-binding package owner roots)
    (catch clojure.lang.ExceptionInfo failure
      (let [code (:code (ex-data failure))]
        (cond
          (and legacy-graph
               (or (= :missing-reference-use code)
                   (and (= :unavailable-reference-input code) (legacy-use/select-binding legacy-graph owner))))
          (migrate-legacy-leaf package legacy-graph owner roots)

          (and legacy-graph (#{:missing-reference-input :unsupported-reference-use} code)
               (legacy-use/select-binding legacy-graph owner))
          (let [entry (try (migrate-legacy-leaf package legacy-graph owner roots)
                           (catch clojure.lang.ExceptionInfo alternative
                             (when-not (and (= :input/source-snapshot (:type (ex-data alternative)))
                                            (#{:unsupported-legacy-leaf :unverified-legacy-leaf :legacy-use-binding-mismatch}
                                             (:code (ex-data alternative))))
                               (throw alternative))))]
            (if (= :authored-source-equivalent (:verification entry)) entry (throw failure)))

          (and legacy-graph (= :missing-reference-input code))
          (let [scoped (scoped-analysis package owner roots (plan-entry package owner))
                located (assoc-in scoped [:context ::scope/separate-writer-only] true)]
            (or (try (migrate-owner-value package owner roots located)
                     (catch clojure.lang.ExceptionInfo alternative
                       (when-not (owner-value-proof-rejection? (ex-data alternative)) (throw alternative))))
                (throw failure)))

          :else (throw failure))))))


(defn- migrate-unique-forwarding
  "Freeze both free addresses, then verify the exact scoped projection and
   write it into the source proposal. Require the stock type checker and the
   same implementation registry evidence used by other source certificates."
  [{:keys [prepared] :as package} owner fields roots]
  (let [prepared (readers/prepare prepared owner roots (:legacy-graph package) (:incoming-legacy-targets package))
        original (plan-entry package owner)
        {:keys [proofs entry]} (source/forwarded-fields-baseline prepared original fields)]
    (when-not (= :authored-source-equivalent (:verification entry))
      (reject! :unverified-forwarded-baseline owner))
    (let [baseline (assoc-in package [:closure-baselines owner] entry)
          {:keys [context options]} (freeze-source-analysis baseline [owner] roots)
          context (assoc context :source-forward-record? true
                         :source-independent-reader? (readers/independent-reader-witness prepared)
                         :source-callback-readers (readers/callback-readers prepared owner roots))
          certificates (scope/verify-forwarded-projections
                         context proofs
                         (fn [candidate id]
                           ;; The baseline still has the original lexical readers. The
                           ;; projected graph must check against its actual V2 addresses.
                           (let [checked-context (if (identical? candidate context)
                                                   (assoc candidate ::conditional-reads/baseline-readers
                                                          (delay (readers/shared-forwarded-readers prepared owner proofs)))
                                                   candidate)]
                             (analysis/analyze-effective-input checked-context id options))))]
      (source/rewrite-forwarded-fields prepared original fields certificates))))


(defn- public-projection-paths
  [graph owner routes [names source]]
  (let [field (first names)
        paths (filter (fn [[path route]]
                        (and (< 1 (count path)) (= field (peek path)) (= :input-field (:kind route)))) routes)
        [root [slot]] (:address source)
        proofs (mapv (fn [[_ {:keys [address completion-type origin-field-id]}]]
                       (let [[[id uses] fields] address]
                         (when (and (= owner id) (seq uses) (= fields [origin-field-id]))
                           {:owner-id owner :source-address [root [slot]] :field-id slot
                            :target-address address :target-field-id origin-field-id
                            :source-type (:completion-type source) :target-type completion-type
                            :source-path [:args field] :root-use-id (first uses)
                            :target-fn-id (get-in graph [:scopes [(first uses)] :fn-id])
                            :projection-id (migration/derived-id :forwarded-field owner uses origin-field-id)
                            :multiple-readers? true :nested-reader? true :named-leaf? true})))
                     paths)]
    (when (and (= [owner []] root) (= :input-field (:kind source)) (uuid? slot) (seq proofs) (every? some? proofs))
      proofs)))


(defn- original-public-projections
  [prepared roots graph owner routes [names :as input]]
  (when-let [proofs (public-projection-paths graph owner routes input)]
    (when (= (readers/public-reader-ids prepared roots owner (first names)) (set (map :target-field-id proofs)))
      proofs)))


(defn- checked-public-projections
  [{:keys [prepared] :as package} owner fields roots]
  (let [{:keys [context options]} (freeze-source-analysis package [owner] roots)
        analyze #(analysis/analyze-effective-input %1 %2 options)
        original (analyze context owner)
        routes (get-in original [:public-input :routes])
        inputs (filter (fn [[path _]]
                         (and (= 1 (count path))
                              (or (nil? fields) (contains? fields (first path))))) routes)
        proofs (into [] (mapcat #(original-public-projections prepared roots original owner routes %)) inputs)]
    (when-not (and (seq proofs) (or (nil? fields) (= fields (set (map (comp peek :source-path) proofs)))))
      (reject! :unproved-existing-input-projections owner))
    {:proofs proofs
     :certificates (scope/verify-forwarded-projections
                     context proofs
                     (fn [candidate id]
                       (if (and (identical? candidate context) (= id owner))
                         original
                         (analyze candidate id))))}))


(defn with-existing-input-projections
  "Preserve a declared input whose original named argument populated several
   physical readers in the composed body. Write those reads as projections."
  [{:keys [prepared] :as package} owner roots]
  (let [entry (plan-entry package owner)]
    (when-not (= :authored-source-equivalent (:verification entry))
      (reject! :unproved-existing-input-projections owner))
    (let [{:keys [certificates]} (checked-public-projections package owner nil roots)
          entry (-> entry
                    (assoc :existing-input-projections certificates)
                    (update-in [:proposed :bind] into
                               (map (fn [{:keys [public-path source-names]}] [public-path [:project source-names]]))
                               certificates))
          verified (first (:definitions (source/verify-module {:definitions [entry]} prepared)))]
      (when-not (= :authored-source-equivalent (:verification verified))
        (reject! :unverified-existing-input-projections owner))
      (assoc-in package [:closure-baselines owner] verified))))


(declare with-migrated-bindings)


(defn- public-alias-baseline
  [package owner exposed type roots]
  (let [entry (plan-entry package owner)]
    (cond
      (= :authored-source-equivalent (:verification entry)) package
      (and (seq (:blockers entry)) (every? #(= :ref-scope-required (:code %)) (:blockers entry)))
      (let [without-anchor (with-migrated-bindings (omit-arguments package owner [exposed]) [owner] roots)
            scoped (plan-entry without-anchor owner)
            prior (into {} (map (juxt :source-path identity)) (get-in scoped [:legacy :arguments]))
            arguments (mapv #(merge % (select-keys (get prior (:source-path %))
                                                   [:scope-certificate :scoped-copies :forwarded-certificates]))
                            (get-in entry [:legacy :arguments]))
            captured (:captured-inputs scoped)
            initializer (when captured (or (get-in captured [:initializer :source-field]) (get-in captured [:initializer :field])))
            capture-baseline (when captured (plan-entry (omit-arguments package owner [initializer]) owner))
            candidate (cond-> (-> entry
                                  (assoc :status :supported :blockers []
                                         :proposed (if captured
                                                     (source/captured-input-proposal (:proposed capture-baseline) (:anchors captured) (:readers captured))
                                                     (assoc-in (:proposed scoped) [:input exposed] {:type type :required false})))
                                  (assoc-in [:legacy :arguments] arguments))
                        captured (assoc :captured-inputs (assoc captured :baseline capture-baseline)))
            verified (first (:definitions (source/verify-module {:definitions [candidate]}
                                                                (assoc (:prepared package) :fn-defs [(get-in package [:declarations owner])]))))]
        (when-not (= :authored-source-equivalent (:verification verified))
          (reject! :unsupported-public-alias-baseline owner))
        (-> package (assoc-in [:closure-baselines owner] verified)
            (update :prepared source-context/with-scoped-references verified)))
      :else (reject! :unsupported-public-alias-baseline owner))))


(defn- checked-root-reference?
  [entry {:keys [fn-id slot-id binding-id]}]
  ;; Declaration reconstruction temporarily omits executable :bind entries.
  ;; An ordinary root reference needs the same treatment as a scoped read,
  ;; but only when the independent baseline retained its original identity.
  (and (= :authored-source-equivalent (:verification entry))
       (= binding-id (get-in entry [:v2 :origin-ledger :mapping :binding-origins [[fn-id []] [slot-id]]]))
       (some #(and (= binding-id (:id %)) (= fn-id (:fn-id %))
                   (= [] (:scope-path %)) (= [slot-id] (:target-path %))
                   (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %)))
             (get-in entry [:v2 :bindings]))))


(defn with-public-alias-projections
  "Replace one original free-reference alias with a shared explicit root cell.
   The original metadata binding becomes the primary read; additional reads
   have derived IDs. The frozen original dispatcher proves the complete set."
  [{:keys [prepared declarations] :as package} owner field roots]
  ;; Reconstruct this owner from its original declaration. An earlier
  ;; projection has already consumed the reader paths we need to prove.
  (let [package (update package :closure-baselines dissoc owner)
        definition (get declarations owner)
        spec (get-in definition [:args field])
        exposed (:as spec)
        entry (plan-entry package owner)
        records (get-in entry [:legacy :records])
        grouped (group-by :kind records)
        slot-id (ids/slot-id owner exposed)
        [slot & extra-slots] (filter #(= slot-id (:id %)) (:slot grouped))
        source-slot (:source-slot-id slot)
        [original & extra-bindings] (filter #(= source-slot (:slot-id %)) (:binding grouped))
        receipt (readers/public-input-receipt prepared owner roots exposed)
        original-graph (readers/owner-index prepared owner)
        type (:type receipt)
        expected-row {:kind :binding :id (ids/binding-id owner source-slot) :fn-id owner
                      :slot-id source-slot :value-present false}]
    (when-not (and (= #{:as} (set (keys spec))) (simple-keyword? exposed) (not= field exposed)
                   (= 1 (count (:parent-ids (some #(when (= owner (:id %)) %) (:fn grouped)))))
                   (nil? (:lambda-params definition))
                   (empty? extra-slots) (empty? extra-bindings) (uuid? source-slot)
                   (= (:type-fn-id slot) (get-in original-graph [:slot-map source-slot :type-fn-id]))
                   (= (name exposed) (:name slot)) (false? (:required slot)) (nil? (:description slot))
                   (= expected-row (into {} (remove (comp nil? val)) original))
                   (some #(= [:fn-slot (ids/fn-slot-id owner slot-id) owner slot-id]
                             ((juxt :kind :id :fn-id :slot-id) %)) (:fn-slot grouped))
                   (seq (:readers receipt)) (every? #(and (= source-slot (:slot-id %)) (empty? (:callbacks %))) (:readers receipt))
                   (:omitted-nil? receipt) (field-default/supported? false type nil)
                   (format/projection-input-type? type))
      (reject! :unproved-public-alias owner))
    (let [replace-definition #(-> % (update :args dissoc field) (assoc-in [:args exposed] {:type type :required false}))
          baseline-definition (replace-definition definition)
          baseline (-> package
                       (update-in [:originals owner] #(mapv replace-definition %))
                       (assoc-in [:declarations owner] baseline-definition)
                       (update :prepared
                               (fn [ctx]
                                 (-> (update ctx :defs-by-name
                                             #(update-vals % (fn [d] (if (= owner (:fn-id d)) baseline-definition d))))
                                     (source-context/with-declaration-index (assoc declarations owner baseline-definition))))))
          baseline (public-alias-baseline baseline owner exposed type roots)
          baseline-entry (plan-entry baseline owner)
          {:keys [context options]} (freeze-source-analysis baseline [owner] roots)
          context (assoc context :source-public-input-readers #(readers/public-input-receipt prepared owner roots %))
          analyze #(analysis/analyze-effective-input %1 %2 options)
          before (analyze context owner)
          routes (get-in before [:public-input :routes])
          [root-route] (keep (fn [[path route]] (when (= [exposed] path) route)) routes)
          proofs (mapv (fn [{:keys [slot-id] :as reader}]
                         (let [[address & extra-addresses] (use-paths/reader-addresses context before owner [reader])
                               uses (second (first address))
                               [route & extra] (keep (fn [[path r]] (when (= address (:address r)) [path r])) routes)]
                           (when (or (nil? address) (seq extra-addresses) (nil? route) (seq extra)) (reject! :unproved-public-alias owner))
                           {:owner-id owner :source-address (:address root-route) :field-id (ids/slot-id owner exposed)
                            :target-address address :target-field-id slot-id :source-type type
                            :target-type (:completion-type (second route))
                            :source-path [:args exposed] :root-use-id (first uses)
                            :target-fn-id (get-in before [:scopes [(first uses)] :fn-id])
                            :projection-id (migration/derived-id :forwarded-field owner uses slot-id)
                            :multiple-readers? true :nested-reader? true :named-leaf? true
                            :public-input-receipt receipt}))
                       (sort-by (comp pr-str :uses) (:readers receipt)))
          certificates (scope/verify-forwarded-projections context proofs analyze)
          primary (-> (first certificates) (assoc :lexical-rename true) (dissoc :named-leaf?)
                      (assoc-in [:row :id] (:id original)))
          copies (vec (rest certificates))
          origin {:alias exposed :alias-id slot-id :field-id source-slot
                  :declaration {:type type :required false :default nil}
                  :lexical-certificate primary :public-copies copies}
          omittable (into {} (keep (fn [{:keys [source-path scope-certificate origin]}]
                                     (let [name (second source-path) raw (get-in definition source-path)]
                                       (when (and (keyword? raw)
                                                  (or (and scope-certificate (= (:binding-id origin) (get-in scope-certificate [:row :id])))
                                                      (checked-root-reference? baseline-entry origin))
                                                  (= owner (:fn-id origin)))
                                         [name (:binding-id origin)]))))
                          (get-in baseline-entry [:legacy :arguments]))
          captured (:captured-inputs baseline-entry)
          captured-field (when captured (or (get-in captured [:initializer :source-field]) (get-in captured [:initializer :field])))
          omittable (cond-> omittable
                      (and captured (keyword? (get-in definition [:args captured-field])))
                      (assoc captured-field (get-in captured [:initializer :row :id])))
          witness {:definition definition :definitions (:defs-by-name prepared) :original-records grouped
                   :origin origin :omittable omittable :receipt receipt :roots roots}
          package (-> package
                      (assoc-in [:prepared ::rename/public-aliases owner field] witness)
                      (assoc-in [:prepared ::rename/public-alias-address-provers [owner exposed]]
                                (let [addresses (use-paths/reader-addresses context before owner (:readers receipt))
                                      definitions (:defs-by-name prepared)]
                                  (fn [current actual]
                                    (when (and (rename/original-definition-view? prepared definitions current) (= receipt actual)) addresses)))))
          full-entry (plan-entry package owner)
          alias-baseline (when captured
                           (let [partial-definition (update definition :args dissoc captured-field)
                                 source (update (first (get-in package [:originals owner])) :args dissoc captured-field)
                                 context (assoc (:prepared package) :fn-defs [partial-definition])
                                 planned (source/plan-module [source] context)
                                 checked (first (:definitions (source/verify-module planned context)))]
                             (when-not (= :authored-source-equivalent (:verification checked))
                               (reject! :unverified-public-alias-partial owner))
                             checked))
          baseline-arguments (into {} (map (juxt :source-path identity)) (get-in baseline-entry [:legacy :arguments]))
          arguments (mapv (fn [argument]
                            (merge argument (select-keys (get baseline-arguments (:source-path argument))
                                                         [:scope-certificate :scoped-copies :forwarded-certificates])))
                          (get-in full-entry [:legacy :arguments]))
          proposed (reduce (fn [form {:keys [public-path source-names]}]
                             (when (contains? (:bind form) public-path) (reject! :public-alias-reader-already-bound owner))
                             (assoc-in form [:bind public-path] [:project source-names]))
                           (assoc-in (:proposed baseline-entry) [:input exposed] (:declaration origin))
                           (into [primary] copies))
          candidate (cond-> (-> full-entry (assoc :status :supported :blockers [] :proposed proposed)
                                (assoc-in [:legacy :arguments] arguments))
                      captured (assoc :captured-inputs (assoc captured :baseline alias-baseline)))
          result (first (:definitions (source/verify-module {:definitions [candidate]} (:prepared package))))]
      (when-not (= :authored-source-equivalent (:verification result))
        (reject! :unverified-public-alias owner))
      (-> package (assoc-in [:closure-baselines owner] result)
          (update :prepared source-context/with-scoped-references result)
          (update :prepared source/with-forwarded-parent result)))))


(defn- composed-list-forwarding
  [{:keys [prepared] :as package} owner [field & more] roots]
  (let [original (plan-entry package owner)]
    (when-let [operands (and (nil? more) (composed/operands original field (:name->id prepared)))]
      (let [child-id (get-in operands [:primary :ref-fn-id])
            child (plan-entry package child-id)
            _ (when-not (= :authored-source-equivalent (:verification child))
                (reject! :unverified-source-declaration child-id))
            entry (source/public-forwarding-baseline prepared original [field])
            baseline (assoc-in package [:closure-baselines owner] entry)
            {:keys [context options]} (freeze-source-analysis baseline [owner] roots)
            analyze #(analysis/analyze-effective-input %1 %2 options)
            before (analyze context owner)
            routes (get-in before [:public-input :routes])
            candidates (public-projection-paths before owner routes (find routes [field]))]
        (when-let [{:keys [proofs children]} (composed/plan prepared roots owner field before operands child candidates)]
          (let [proof-context (assoc context :source-independent-reader? (partial composed/preserved? children))
                replay (fn [ctx id]
                         (let [graph (if (identical? ctx proof-context) before (analyze ctx id))]
                           (when-not (every? #(composed/preserved? children graph %) (keys children))
                             (reject! :unproved-forwarded-readers owner))
                           graph))
                certs (scope/verify-forwarded-projections proof-context proofs replay)
                draft (source/with-checked-projections entry proofs certs)
                verify #(first (:definitions (source/verify-module {:definitions [%1]} %2)))
                checked (verify draft prepared)
                retained (assoc-in draft [:legacy :records] (get-in original [:legacy :records]))]
            (when (= :authored-source-equivalent (:verification checked))
              (let [strict (verify retained (source/with-forwarded-parent prepared checked))]
                (when (= :authored-source-equivalent (:verification strict)) strict)))))))))


(defn migrate-forwarded-fields
  "Replay each exact physical reader. When a declared field has several
   named readers, use the original invocation surface to authenticate them."
  [{:keys [prepared] :as package} owner fields roots]
  (try (migrate-unique-forwarding package owner fields roots)
       (catch clojure.lang.ExceptionInfo original
         (when-not (#{:nonunique-reference-use :unproved-forwarded-readers} (:code (ex-data original)))
           (throw original))
         (try
           (let [entry (source/public-forwarding-baseline prepared (plan-entry package owner) fields)
                 _ (when-not (= :authored-source-equivalent (:verification entry)) (throw original))
                 baseline (assoc-in package [:closure-baselines owner] entry)
                 {:keys [proofs certificates]} (checked-public-projections baseline owner (set fields) roots)
                 verified (source/verify-forwarded-projections prepared (plan-entry package owner) proofs certificates)]
             (if (= :authored-source-equivalent (:verification verified)) verified (throw original)))
           (catch clojure.lang.ExceptionInfo failure
             (or (composed-list-forwarding package owner fields roots)
                 (throw (if (= :unverified-source-declaration (:code (ex-data failure)))
                          failure
                          original))))))))


(defn migrate-forwarded-field
  "Single-field convenience form of the atomic forwarding replay."
  [package owner field roots]
  (migrate-forwarded-fields package owner [field] roots))


(defn- checked-joint-source
  [package original projected certificates]
  (let [candidate (joint/replay-entry original projected certificates)
        field-ids (into #{} (map #(ids/slot-id (:identity original) %)) (:fields (joint/groups original)))
        result (source/verify-forwarding-candidate (:prepared package) original field-ids
                                                   #(assoc-in candidate [:legacy :records] (get-in % [:legacy :records])))]
    (when-not (= :authored-source-equivalent (:verification result))
      (reject! :unverified-joint-declaration (:identity original)))
    result))


(defn- forwarding-before-scopes
  [package owner roots]
  (let [original (plan-entry package owner)
        {:keys [fields paths]} (joint/groups original)
        reduced-package (omit-arguments package owner (mapv second paths))
        baseline-entry (plan-entry reduced-package owner)
        full-prepared (readers/prepare (:prepared package) owner roots)
        reduced-prepared (readers/prepare (:prepared reduced-package) owner roots)
        _ (joint/check-full-reference-origins! full-prepared original reduced-prepared baseline-entry)
        projected (migrate-forwarded-fields reduced-package owner fields roots)
        baseline (assoc-in reduced-package [:closure-baselines owner] projected)
        targets (keep :ref-fn-id (filter #(= :binding (:kind %)) (get-in original [:legacy :records])))
        {:keys [context options]} (freeze-source-analysis baseline (into [owner] targets) roots)
        context (with-callback-readers context package owner roots)
        certificates (scope/verify-bindings-after-forwarding original projected context
                                                             #(analysis/analyze-effective-input %1 %2 options))]
    (checked-joint-source package original projected certificates)))


(defn- scopes-before-forwarding
  [package owner roots]
  (let [original (plan-entry package owner)
        {:keys [fields paths]} (joint/groups original)
        omitted-package (omit-arguments package owner (mapv second paths))
        reduced-entry (plan-entry omitted-package owner)
        scoped-view (joint/scope-first-view original reduced-entry)
        field-view (update original :blockers #(filterv (comp #{:field-projection-required} :code) %))
        prepared (readers/prepare (:prepared package) owner roots)
        proofs (source/forwarded-proofs prepared field-view fields)
        baseline (if (= :authored-source-equivalent (:verification reduced-entry))
                   reduced-entry
                   (source/verify-forwarding-candidate (:prepared omitted-package) reduced-entry
                                                       (set (map :field-id proofs)) identity))
        ;; Omitted references will be reinstalled with their authored pins.
        ;; Freeze their names from the original module before replay.
        package-view (-> omitted-package
                         (assoc-in [:closure-baselines owner] baseline)
                         (assoc ::scoped-pin-types (keep #(get-in (:source original) (conj % :type)) paths)))
        targets (keep :ref-fn-id (filter #(= :binding (:kind %)) (get-in original [:legacy :records])))
        {:keys [context options]} (freeze-source-analysis package-view (into [owner] targets) roots)
        context (with-callback-readers context package owner roots)
        analyze #(analysis/analyze-effective-input %1 %2 options)
        certificates (scope/verify-bindings scoped-view paths context analyze)
        installed (scope/with-certificate-rows context certificates)
        replay (analyze installed owner)
        {certificates :certificates installed :installed replay :replay allowed :allowed}
        (or (scope/complete-captured-defaults scoped-view paths context analyze certificates replay)
            {:certificates certificates :installed installed :replay replay})
        proofs (joint/rebase-on-scoped-references proofs certificates replay)
        bound-names (into #{} (map (comp peek :source-path)) certificates)
        _ (when (some #(and (= :input-field (:kind %)) (bound-names (:name %)))
                      (vals (apply dissoc (get-in replay [:public-input :routes]) allowed)))
            (reject! :additional-lexical-readers owner))
        projections (scope/verify-forwarded-projections installed proofs analyze)
        draft (assoc-in baseline [:legacy :arguments] (get-in field-view [:legacy :arguments]))
        projected (source/with-checked-projections draft proofs projections)]
    (checked-joint-source package original projected certificates)))


(defn- migrate-joint-owner
  [package owner roots]
  (let [result (try (forwarding-before-scopes package owner roots)
                    (catch clojure.lang.ExceptionInfo failure
                      (if (#{:unproved-field-origin :joint-source-mismatch} (:code (ex-data failure)))
                        (scopes-before-forwarding package owner roots)
                        (throw failure))))]
    ;; Nothing is published until both graph replays and the complete authored
    ;; source round trip succeed. A failed leaf leaves the caller's package intact.
    (-> package
        (assoc-in [:closure-baselines owner] result)
        (assoc-in [:prepared ::readers/frozen-roots] roots)
        (update :prepared source/with-forwarded-parent result)
        (update :prepared source-context/with-scoped-references result))))


(defn- writer-proof-refusal?
  [{:keys [code type] :as data}]
  ;; Dependencies have their own scheduler and cannot be replaced by an
  ;; owner-local proof. Unknown exceptions still escape.
  (and (not= :unverified-source-declaration code)
       (or (and (keyword? code)
                (#{:input/source-scope :input/source-snapshot :input/unresolved-contract} type))
           (= :types/check-failed type)
           (= :compile/ambiguous-lambda-params type)
           (owner-value-proof-rejection? data))))


(defn- joint-writer-result
  [package owner roots]
  (when-let [scoped (joint-scoped-analysis package owner roots (plan-entry package owner))]
    (when-let [capture (scope/joint-owner-value-input (:entry scoped) (:paths scoped) (:context scoped) (:analyze scoped))]
      (let [result (migrate-captured-inputs package owner roots scoped capture)]
        (when (and (= :authored-source-equivalent (:verification result))
                   (::source/joint-capture-verifier result))
          result)))))


(defn- retryable-writer-result?
  [{:keys [status blockers]}]
  (and (= :blocked status) (seq blockers)
       (every? (fn [{:keys [cause-type code]}]
                 (writer-proof-refusal? {:type cause-type :code code}))
               blockers)))


(defn- wait-on-writer-dependency!
  [owner primary dependency]
  (let [failure (or (:failure primary)
                    (ex-info "Unverified scoped declaration" {:type :input/source-snapshot
                                                              :code :unverified-scoped-declaration :fn-id owner}))]
    (throw (ex-info (ex-message failure)
                    (update (ex-data failure) ::certificate-owners (fnil conj #{}) dependency) failure))))


(defn- shared-reference-writer?
  "Prefer the original owner frame when a reference supplies sibling
   readers. Otherwise the first reader would own any open producer inputs."
  [entry]
  (some (fn [{:keys [scope-certificate scoped-copies]}]
          (and (= "ref" (get-in scope-certificate [:row :expression-kind]))
               (some :shared-source scoped-copies)))
        (get-in entry [:legacy :arguments])))


(defn- migrate-all-writers
  [package owner roots]
  (let [primary (try {:result (migrate-binding package owner roots)}
                     (catch clojure.lang.ExceptionInfo failure
                       (when-not (writer-proof-refusal? (ex-data failure)) (throw failure))
                       {:failure failure}))
        result (:result primary)]
    (if (or (:failure primary) (retryable-writer-result? result)
            (and (:legacy-graph package) (shared-reference-writer? result)))
      (or (try (joint-writer-result package owner roots)
               (catch clojure.lang.ExceptionInfo failure
                 (let [{:keys [code fn-id]} (ex-data failure)]
                   (cond
                     (and (= :unverified-source-declaration code) (uuid? fn-id) (not= owner fn-id))
                     (wait-on-writer-dependency! owner primary fn-id)
                     (writer-proof-refusal? (ex-data failure)) nil
                     :else (throw failure)))))
          (if-let [failure (:failure primary)] (throw failure) result))
      result)))


(defn with-migrated-bindings
  "Certify legacy binding owners in dependency order. Record the exact checked
   rows so later owners can freeze a closure containing those dependencies."
  [package owners roots]
  (reduce (fn [package owner]
            (let [result (migrate-all-writers package owner roots)
                  verifier (::source/joint-capture-verifier result)
                  {:keys [verification] :as result} (dissoc result ::source/joint-capture-verifier)]
              (when-not (= :authored-source-equivalent verification)
                (reject! :unverified-scoped-declaration owner))
              (-> (cond-> package verifier (assoc-in [:prepared ::source/joint-capture-verifiers owner] verifier))
                  (assoc-in [:closure-baselines owner] result)
                  (update :prepared source-context/with-scoped-references result))))
          package owners))


(defn- shared-uri-forwarding
  [package owner fields roots original]
  (let [prepared (assoc (:prepared package) ::readers/frozen-roots roots)
        _ (readers/check-shared-input! prepared owner (:source original))
        expanded (surface/declare-fields (get-in package [:declarations owner]))
        declarations (assoc (:declarations package) owner expanded)
        normalized (-> package
                       (assoc :declarations declarations)
                       (update-in [:originals owner] #(mapv surface/declare-fields %))
                       (assoc :prepared (-> prepared
                                            (update :fn-defs #(mapv (fn [d] (if (= owner (:fn-id d)) expanded d)) %))
                                            (update-in [::source/originals-by-id owner] #(mapv surface/declare-fields %))
                                            (update :defs-by-name update-vals
                                                    #(if (= owner (:fn-id %)) expanded %))
                                            (source-context/with-declaration-index declarations))))
        result (migrate-forwarded-fields normalized owner (into fields [:request :limit]) roots)]
    (when-not (and (= :authored-source-equivalent (:verification result))
                   (surface/exact-additions? owner (:legacy original) (:legacy result)))
      (reject! :unproved-shared-input owner))
    (assoc result :source (:source original) :legacy (:legacy original)
           :implicit-legacy (:legacy result))))


(defn with-migrated-forwarding
  "Keep one verified forwarding declaration available to later closures and
   to staged module replay. Bound occurrence evidence is kept in the package."
  [package owner field roots]
  (let [fields (if (vector? field) field [field])
        result (migrate-forwarded-fields package owner fields roots)
        {:keys [verification] :as result}
        (if (and (= surface/uri-reader owner) (= [:marker] fields))
          (shared-uri-forwarding package owner fields roots result)
          result)]
    (when-not (= :authored-source-equivalent verification)
      (reject! :unverified-forwarded-declaration owner))
    (-> package
        (assoc-in [:closure-baselines owner] result)
        (assoc-in [:prepared ::readers/frozen-roots] roots)
        (update :prepared source/with-forwarded-parent result)
        (update :prepared source-context/with-scoped-references result))))


(defn- inherited-candidate?
  [blockers]
  (let [list-paths (origins/list-forwarding-paths blockers)]
    (and (some #(= :inherited-projection-required (:code %)) blockers)
         (every? (fn [{:keys [code source-path]}]
                   (if (= :inherited-projection-required code)
                     (= [:args] source-path)
                     (and (= 2 (count source-path)) (= :args (first source-path))
                          (or (#{:ref-scope-required :field-projection-required} code)
                              (list-paths source-path)))))
                 blockers))))


(declare certify-owner)


(defn- certify-inline-children
  [package owner paths roots active]
  (let [updated (reduce (fn [package path]
                          (let [origin (origins/child-at @(:inline-origins package) owner path)
                                id (:fn-id origin)]
                            (when-not id (reject! :missing-inline-source-origin owner))
                            (when (contains? (:originals package) id)
                              (reject! :conflicting-inline-declaration id))
                            (let [with-child (certify-owner (declaration-package package id) id roots active)
                                  proof (get-in with-child [:closure-baselines id])]
                              (-> with-child (update :originals dissoc id)
                                  (update :prepared source/with-certified-inline proof)))))
                        package (sort-by pr-str paths))]
    ;; An invalid list operand hides subsequent ones until its own proof is
    ;; installed. A path that still fails after its proof made no progress.
    (when (some (comp paths origins/inline-binding-path) (:blockers (plan-entry updated owner)))
      (reject! :unproved-inline-binding owner))
    (certify-owner updated owner roots (disj active owner))))


(defn- certify-inherited
  [package owner entry roots active]
  (let [parents (some #(when (and (= :fn (:kind %)) (= owner (:id %))) (:parent-ids %))
                      (get-in entry [:legacy :records]))
        next-package (reduce #(certify-owner %1 %2 roots active) package parents)
        next-entry (plan-entry next-package owner)]
    (if (some #(= :inherited-projection-required (:code %)) (:blockers next-entry))
      (if-let [verified (and (= 1 (count parents))
                             (alias-shadow/prepare next-package owner next-entry (get-in next-package [:closure-baselines (first parents)])
                                                   roots #(freeze-source-analysis next-package % roots)))]
        (-> next-package
            (assoc-in [:closure-baselines owner] verified)
            (assoc-in [:prepared ::source/normalized-verifiers owner]
                      (fn [staged]
                        (when (and (migration/same-edn? (:source verified) (:source staged))
                                   (migration/same-edn? (:proposed verified) (dissoc (:proposed staged) :namespace :source-file)))
                          verified))))
        (reject! :unproved-inherited-projection owner))
      (certify-owner next-package owner roots (disj active owner)))))


(defn- certify-owner-step
  [package owner roots active]
  (let [entry (plan-entry package owner)
        blockers (:blockers entry)
        children (into #{} (keep origins/inline-binding-path) blockers)]
    (cond
      (= :authored-source-equivalent (:verification entry))
      (assoc-in package [:closure-baselines owner] entry)

      (seq children)
      (certify-inline-children package owner children roots active)

      (inherited-candidate? blockers)
      (certify-inherited package owner entry roots active)

      (= #{:field-projection-required :ref-scope-required} (set (map :code blockers)))
      (migrate-joint-owner package owner roots)

      (and (seq blockers) (every? #(= :ref-scope-required (:code %)) blockers))
      (with-migrated-bindings package [owner] roots)

      (and (seq blockers) (every? #(= :field-projection-required (:code %)) blockers))
      (with-migrated-forwarding package owner (mapv (comp second :source-path) blockers) roots)

      (some (fn [[field spec]]
              (and (= #{:as} (set (keys (when (map? spec) spec))))
                   (some #(= [:args field] (:source-path %)) blockers))) (:args (:source entry)))
      (let [[field] (keep (fn [[field spec]]
                            (when (and (map? spec) (= #{:as} (set (keys spec)))
                                       (some #(= [:args field] (:source-path %)) blockers)) field)) (:args (:source entry)))]
        (with-public-alias-projections package owner field roots))

      :else (reject! :unsupported-owner-certificate owner))))


(defn- certify-owner
  [package owner roots active]
  (when (contains? active owner) (reject! :cyclic-source-certificate owner))
  (let [active (conj active owner)
        outcome (try {:package (certify-owner-step package owner roots active)}
                     (catch clojure.lang.ExceptionInfo failure
                       (let [{:keys [code fn-id] :as data} (ex-data failure)]
                         (cond
                           (and (= :unverified-source-declaration code) (uuid? fn-id)
                                (not (contains? (:closure-baselines package) fn-id)))
                           {:dependency fn-id}

                           (or (= 1 (count active)) (contains? (::certificate-owners data) owner))
                           (throw failure)

                           ;; The package queue may independently certify a named
                           ;; declaration whose recursive proof failed here.
                           :else (throw (ex-info (ex-message failure) (update data ::certificate-owners (fnil into #{}) active) failure))))))]
    (if-let [dependency (:dependency outcome)]
      (let [updated (certify-owner package dependency roots active)]
        (certify-owner updated owner roots (disj active owner)))
      (:package outcome))))


(defn with-certified-owner
  "Certify one owner and the exact dependencies needed by its proof as one
   immutable transaction. Inherited links require the declaring owner's
   existing forwarding/rename evidence; scoped additions still run the full
   aggregate availability, type and occupancy checks. Any failure returns no
   partially certified package. Cycles and unknown blocker kinds stay blocked."
  [package owner roots]
  (certify-owner package owner roots #{}))
