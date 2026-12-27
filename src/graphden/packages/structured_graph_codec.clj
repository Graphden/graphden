(ns graphden.packages.structured-graph-codec
  "Whole-graph EDN for checked V2 package bodies. The installed declaration
   supplies field identities. Nothing in an incoming definition can establish
   an origin, register a native function or authorize a read."
  (:require
    [graphden.input.ambient-method :as ambient]
    [graphden.input.archived-alias-reads :as archived]
    [graphden.input.binding-domains :as domains]
    [graphden.input.callback-map :as callback-map]
    [graphden.input.callback-storage :as callback-storage]
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.format :as format]
    [graphden.input.inheritance :as inheritance]
    [graphden.input.list-builder :as builder]
    [graphden.input.list-constructor-receipt :as receipt]
    [graphden.input.list-records :as lists]
    [graphden.input.migration :as migration]
    [graphden.input.module :as module]
    [graphden.input.rows :as rows]
    [graphden.input.scoped-source :as scoped]
    [graphden.input.source-rich-types :as rich]
    [graphden.input.stock-source :as stock]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as records]
    [graphden.types.core :as types]
    [graphden.types.field-receipt :as field-receipt]
    [graphden.types.nominal :as nominal]))


(defn- reject!
  [code]
  (throw (ex-info "Cannot exchange structured graph body"
                  {:type :package-error/structured-bundle :code code})))


(defn- private-path
  "An unnamed generated composition without a namespace can only belong
   to the single namespace that directly references it."
  [{:keys [bindings fns]} paths child]
  (let [callers (into #{} (keep (fn [{:keys [ref-fn-id fn-id]}]
                                  (when (= ref-fn-id child) fn-id))) (vals bindings))
        namespaces (set (map #(get-in fns [% :namespace-id]) callers))]
    (when (= 1 (count namespaces)) (paths (first namespaces)))))


(defn with-generated-owners
  "Discover private compositions created by an approved offline migration.
   Source text cannot grant an exception to name-derived identity. Require a
   fresh ID, a unique private label and no corresponding original declaration."
  [{:keys [fns] :as frozen} paths original-ids]
  (when-not (and (set? original-ids) (seq original-ids) (every? uuid? original-ids))
    (reject! :invalid-original-inventory))
  (let [owners (for [[id {:keys [name namespace-id parent-ids input-type-fn-id]}] fns
                     :when (and (seq parent-ids) (not (contains? original-ids id)))
                     :let [anonymous? (and (nil? name) (uuid? input-type-fn-id))
                           path (if (and anonymous? (nil? namespace-id))
                                  (private-path frozen paths id)
                                  (paths namespace-id))
                           name (if anonymous? (str "_private-" id) name)]
                     :when (and path (string? name) (String/.startsWith name "_")
                                (simple-keyword? (keyword name)))
                     :let [canonical (ids/fn-id path (keyword name))]]
                 (do
                   (when (or (not (uuid? id)) (and (not= canonical id) (contains? fns canonical)) (contains? original-ids canonical))
                     (reject! :ambiguous-generated-identity))
                   [[path (keyword name)] id]))
        index (into {} owners)]
    (when-not (= (count index) (count owners)) (reject! :ambiguous-generated-identity))
    (assoc frozen ::generated-owners index ::generated-labels (into {} (map (juxt val key)) index))))


(defn- qualified-name
  [{:keys [fns paths] :as ctx} id]
  (let [{:keys [namespace-id name]} (fns id)
        [generated-path private-label] (get (::generated-labels ctx) id)
        path (or (get paths namespace-id) generated-path)
        name (or name (some-> private-label clojure.core/name))]
    (when-not (and (string? path) (seq path) (string? name) (simple-keyword? (keyword name))
                   (= id (get (::generated-owners ctx) [path (keyword name)] (ids/fn-id path (keyword name)))))
      (reject! :unsupported-export-reference))
    (keyword path name)))


(defn- field-path
  [contract path]
  (let [names (mapv #(-> (descriptor/node-at contract (subvec path 0 %)) :name)
                    (range 1 (inc (count path))))]
    (when-not (and (seq names) (every? simple-keyword? names))
      (reject! :unsupported-export-binding))
    names))


(defn- binding-record
  [row]
  (let [row (rows/normalize row)]
    (cond-> (into {:kind :input-binding} (remove (comp nil? val))
                  (dissoc row :author-id :author-label :org-id))
      (:value-present row) (assoc :value (:value row)))))


(defn- same-bindings!
  [expected actual]
  (let [canonical #(sort-by :id (map binding-record %))]
    (when-not (migration/same-edn? (canonical expected) (canonical actual))
      (reject! :export-binding-drift))))


(defn- local-value
  [{:keys [contract] :as ctx} {:keys [expression-kind value ref-fn-id projection-path projection-scope-path]}]
  (case expression-kind
    "value" [:value value]
    "ref" [:ref (qualified-name ctx ref-fn-id)]
    "projection" (if (empty? projection-scope-path)
                   [:project (field-path contract projection-path)]
                   (reject! :unsupported-export-binding))
    (reject! :unsupported-export-binding)))


(def ^:private declaration-keys
  #{:id :namespace-id :name :description :parent-ids :input-type-fn-id :return-type-fn-id
    :lambda-params :expects-effects :branch-local? :author-id :author-label :org-id})


(defn- declaration
  [{:keys [fns owner contract] :as ctx} uses]
  (let [{:keys [description parent-ids return-type-fn-id lambda-params expects-effects branch-local?]} (fns owner)
        ref (qualified-name ctx owner)
        input (into {} (map (fn [{:keys [name] :as field}]
                              (let [usage (uses [(:id field)])]
                                [name (cond-> (select-keys field [:type :description :required :default])
                                        (or (and (not (:archive usage)) (:nominal? usage))
                                            (and usage (= :sequence (:type field)) (not= [:list :any] (get-in usage [:field :type]))))
                                        (assoc :type (get-in usage [:field :type])))]))) (:fields contract))]
    (when-not (and (vector? parent-ids) (seq parent-ids) (= (count parent-ids) (count (set parent-ids)))
                   (not (some #{owner} parent-ids))
                   (not-any? some? (vals (apply dissoc (fns owner) declaration-keys)))
                   ;; Occurrence defaults below a record need their own path in EDN.
                   (not-any? #(contains? % :default)
                             (mapcat #(rest (tree-seq :fields :fields %)) (:fields contract))))
      (reject! :unsupported-export-owner))
    (cond-> {:namespace (namespace ref) :name (keyword (name ref)) :input input}
      (= 1 (count parent-ids)) (assoc :parent (qualified-name ctx (first parent-ids)))
      (next parent-ids) (assoc :parents (mapv (partial qualified-name ctx) parent-ids))
      description (assoc :description description)
      return-type-fn-id (assoc :return-type (:type (descriptor/resolve-descriptor ctx return-type-fn-id)))
      (some? lambda-params) (assoc :lambda-params (mapv keyword lambda-params))
      (some? expects-effects) (assoc :expects-effects (mapv keyword expects-effects))
      (some? branch-local?) (assoc :branch-local? branch-local?))))


(defn- structural
  "Match sparse constructor declarations against SQL rows with nullable columns."
  [kind row]
  (into {:kind kind} (remove (comp nil? val)) (dissoc row :author-id :author-label)))


(defn- list-rows
  [{:keys [fns fields members by-owner]} {:keys [fn-id id scope-path ref-fn-id] :as edge}]
  (let [builder ref-fn-id
        input (get-in fns [builder :input-type-fn-id])
        positions (members input)
        slots (mapv #(fields (:slot-id %)) positions)
        targets (set (map :id slots))
        operands (filter #(and (= (conj scope-path id) (:scope-path %)) (targets (first (:target-path %))))
                         (by-owner fn-id))]
    ;; input-type-record explicitly includes a nil name and platform org.
    (concat [(binding-record edge)
             (structural :fn (fns builder))
             (merge {:name nil :org-id nil} (structural :fn (fns input)))]
            (map #(structural :fn-slot %) positions)
            (map #(structural :slot %) slots)
            (map binding-record (concat (by-owner builder) operands)))))


(defn- recover-operands
  "Reconstruct projections only when the adapter and its argument replay
   exactly. A regular reference to the same native function stays a ref."
  [{:keys [owner contract bindings]} records]
  (let [children (into {}
                       (keep (fn [{:keys [id fn-id ref-fn-id]}]
                               (when (and (= owner fn-id) (= lists/concat-operand ref-fn-id))
                                 (when-let [child (bindings (migration/derived-id :public-html-operand id))]
                                   [id (binding-record child)])))) records)
        original (mapv (fn [{:keys [id scope-path target-path] :as row}]
                         (if-let [child (children id)]
                           (assoc child :id id :scope-path scope-path :target-path target-path)
                           row)) records)
        installed (into records (vals children))
        order #(sort-by (juxt :kind :id) %)]
    (when-not (migration/same-edn? (order installed) (order (lists/expand-public-operands original owner contract)))
      (reject! :list-declaration-mismatch))
    [original installed]))


(defn- list-chain
  "Each continuation belongs to an ancestor in the same single-parent
   lineage. Replaying all rows proves the tail addresses and any seal."
  [{:keys [bindings owner fns] :as ctx} {:keys [scope-path] :as edge} target field type-names]
  (let [edges (conj (mapv bindings scope-path) edge)
        contributors (mapv :fn-id edges)
        lineage (inheritance/declaration-order ctx owner)]
    (when-not (and (= owner (peek contributors))
                   (= contributors (filterv (set contributors) lineage))
                   (not-any? #(next (:parent-ids (fns %))) (when (seq scope-path) lineage))
                   (every? (fn [entry]
                             (let [receipt (get-in fns [(:ref-fn-id entry) :constraint])]
                               (and (vector? receipt) (= 8 (count receipt))))) edges))
      (reject! :unsupported-export-list))
    (let [[records installed] (recover-operands ctx (vec (mapcat (partial list-rows ctx) edges)))
          chain (lists/recover-chain contributors target field type-names records)]
      (assoc chain :records installed))))


(defn- migrated-target?
  [fields {:keys [target-id return-id list-type nominal-element? element-id]} {:keys [id name type required]}]
  (let [old (fields target-id)]
    (and (= return-id (ids/primitive-fn-id :sequence) (:type-fn-id old))
         (true? (:required old)) (false? required) (= name (keyword (:name old)))
         (or (and (= id (migration/derived-id :paired-list-port target-id))
                  (= type [:union :null list-type]))
             (and (= id (migration/derived-id :public-html-field target-id))
                  (= type :any)
                  nominal-element? (= element-id (ids/fn-id "web.html" :hiccup-node)))))))


(defn- copied-list
  "The service index specializes an existing query. Verify the pinned
   copy against the original constructor and its canonical first operand.
   The second operand is supplied by the caller."
  [{:keys [bindings fns] :as ctx} {:keys [owner-id target-id binding-id builder-id required]}]
  (let [[_ label] (get (::generated-labels ctx) owner-id)
        source (when label (some-> (re-matches #"_private-service-([0-9a-f-]{36})" (name label)) second parse-uuid))]
    (when (and source (= owner-id (migration/derived-id :service-index-instance source))
               (= required [true true]))
      (let [link (ids/binding-id source target-id)
            original (bindings link)
            builder (:ref-fn-id original)
            constraint (:constraint (fns builder))
            item-id (ids/binding-list-item-id link 0)
            item (bindings item-id)
            copy-id (migration/derived-id :service-index-edge item-id)
            copy (bindings copy-id)
            port #(vector (ids/slot-id % :item-0))
            expected (builder/origin owner-id target-id binding-id)]
        (when (and (= binding-id (migration/derived-id :service-index-edge link))
                   (= link (:id original)) (= item-id (:id item)) (= copy-id (:id copy))
                   (= builder-id (:builder-id expected))
                   (= builder (:builder-id (builder/origin source target-id)))
                   (= [source [] [target-id] "ref"] ((juxt :fn-id :scope-path :target-path :expression-kind) original))
                   (vector? constraint) (= 8 (count constraint)) (= (str link) (peek constraint))
                   (= (assoc constraint 1 (str owner-id) 7 (str binding-id)) (:constraint (fns builder-id)))
                   (= [builder [] (port builder) "ref"] ((juxt :fn-id :scope-path :target-path :expression-kind) item))
                   (= (assoc (binding-record item) :id copy-id :fn-id builder-id :target-path (port builder-id))
                      (when copy (binding-record copy))))
          copy)))))


(defn- partial-use
  [ctx edge {:keys [owner-id target-id binding-id list-type return-id]} item]
  (let [template {:owner-id owner-id :target-id target-id :binding-id binding-id :item-id (:id item) :ref-fn-id (:ref-fn-id item)}
        label (qualified-name ctx (:ref-fn-id item))
        form [:list-builder {:tail :append-only :items [[:ref label] [:input :item-1]]}]
        fragment (builder/partial-fragment template form {label (:ref-fn-id item)})
        field {:type list-type :type-id return-id}
        records (vec (list-rows ctx edge))
        order #(sort-by (juxt :kind :id) %)]
    (when-not (and (= [] (:scope-path edge)) (= [target-id] (:target-path edge))
                   (= owner-id (:owner ctx)) (= binding-id (:id edge)) (= (:builder-id fragment) (:ref-fn-id edge))
                   (migration/same-edn? (order records) (order (lists/materialize-chain [fragment] field {}))))
      (reject! :unsupported-export-list))
    {:records records :template template :history [] :field field :form form :refs {(:ref-fn-id item) label}}))


(defn- list-use
  [{:keys [owner contract fields] :as ctx} {:keys [id ref-fn-id] :as edge} origin]
  (let [{:keys [owner-id builder-id binding-id target-id return-id list-type nominal-element? element-id]} origin
        active (if (empty? (:scope-path edge)) (first (:target-path edge)) target-id)
        migrated? (not= active target-id)
        local-declaration (descriptor/node-at contract [active])]
    (when-not (and (not (types/contains-secret? list-type))
                   (not (types/contains-hide-result-marker? list-type)) (= owner owner-id) (= ref-fn-id builder-id)
                   (= id binding-id (ids/binding-id owner target-id))
                   (if migrated?
                     (and (= [active] (:target-path edge)) (migrated-target? fields origin local-declaration))
                     (or (= return-id (:type-id local-declaration))
                         (and (types/union-type? (:type local-declaration))
                              (= return-id (:type-id (lists/constructor-field local-declaration {})))))))
      (reject! :unsupported-export-list))
    ;; Evaluate disclosure on the resolved type. Materialization needs
    ;; the named element to preserve the installed operand type ID.
    (let [nominal (when nominal-element?
                    (when-not (and (nil? (get-in ctx [:fns element-id :input-type-fn-id]))
                                   (or migrated? (= :sequence (:type local-declaration)) (= list-type (:type local-declaration))))
                      (reject! :unsupported-export-list))
                    (qualified-name ctx element-id))
          type-names (into (if nominal {nominal element-id} {})
                           (keep (fn [{:keys [type-override-fn-id]}]
                                   (when (and type-override-fn-id (get-in ctx [:fns type-override-fn-id :namespace-id]))
                                     (let [node (descriptor/resolve-descriptor ctx type-override-fn-id)]
                                       (when (or (types/contains-secret? (:type node))
                                                 (types/contains-hide-result-marker? (:type node))
                                                 (get-in ctx [:fns type-override-fn-id :input-type-fn-id]))
                                         (reject! :unsupported-list-reference-type))
                                       [(qualified-name ctx type-override-fn-id) type-override-fn-id]))))
                           (get-in ctx [:by-owner builder-id]))
          field {:type (if nominal [:list nominal] list-type) :type-id return-id}
          original (cond-> edge migrated? (assoc :target-path [target-id]))
          chain (list-chain ctx original target-id field type-names)
          fragment (peek (:fragments chain))
          refs (into {} (map (fn [id] [id (qualified-name ctx id)])) (keep :fn-id (:items fragment)))
          labels (into {} (map (fn [id] [id (keyword (:name (fields id)))])) (keep :source-id (:items fragment)))]
      {:nominal? nominal-element? :archive (when migrated? {:slot target-id :field field})
       :records (cond-> (:records chain) migrated? (lists/retarget-edge owner id target-id active))
       :history (pop (:fragments chain)) :field field :type-names type-names
       :form (builder/emit-fragment fragment refs labels) :refs refs})))


(defn- scoped-list-target?
  [row origin]
  (and (seq (:scope-path row)) origin
       (= (:target-path row) [(migration/derived-id :public-html-field (:target-id origin))])))


(defn- list-uses
  [{:keys [fns] :as ctx} owned]
  (reduce
    (fn [uses {:keys [ref-fn-id scope-path target-path] :as row}]
      (if-let [origin (and ref-fn-id (receipt/parsed-origin ctx (get-in fns [ref-fn-id :constraint])))]
        (let [path (if (empty? scope-path) target-path [(:target-id origin)])]
          (if (and (not (scoped-list-target? row origin)) (or (empty? scope-path) (not= path target-path)))
            (do
              (when (contains? uses path) (reject! :unsupported-export-list))
              (assoc uses path (if-let [item (copied-list ctx origin)]
                                 (partial-use ctx row origin item)
                                 (list-use ctx row origin))))
            uses))
        uses))
    {} owned))


(defn- verify-lists!
  "Module syntax infers a new list identity. The installed receipt also
   records the original edge UUID and the rich list type erased by its FK."
  [uses parsed contract]
  (when-not (= (set (keys uses)) (set (keys (:list-builders parsed))))
    (reject! :export-list-drift))
  (doseq [[path {:keys [records field type-names archive]}] uses]
    (let [fragments (get-in parsed [:list-builders path :fragments])
          {:keys [binding-id owner-id]} (peek fragments)
          generated (lists/materialize-chain fragments field type-names)
          regenerated (cond-> (lists/expand-public-operands generated owner-id contract)
                        archive (lists/retarget-edge owner-id binding-id (:slot archive) (first path)))
          ordered #(sort-by (juxt :kind :id) %)]
      (when-not (migration/same-edn? (ordered records) (ordered regenerated))
        (reject! :export-list-drift)))))


(defn- copied-edge?
  [{:keys [fns bindings] :as ctx} {:keys [from binding-id origin-fn-id target-fn-id]}]
  (let [prefix (second (first from))
        prior (peek prefix)
        direct (receipt/parsed-origin ctx (:constraint (fns target-fn-id)))
        parent (when prior (receipt/parsed-origin ctx (:constraint (fns origin-fn-id))))]
    (or (and direct (= binding-id (:binding-id direct)) (= origin-fn-id (:owner-id direct))
             (= (second from) [(:target-id direct)]) (some? (copied-list ctx direct)))
        (and parent (= prior (:binding-id parent)) (= origin-fn-id (:ref-fn-id (bindings prior)))
             (when-let [item (copied-list ctx parent)]
               (= [binding-id target-fn-id (second from)] ((juxt :id :ref-fn-id :target-path) item)))))))


(defn reference-edge
  "List operands keep the original item UUID. Only attach the item proof
   after checking the preceding constructor, its receipt and the position."
  [ctx prior {:keys [binding-id target-fn-id origin-fn-id from] label :name :as edge}]
  (let [fragment (receipt/parsed-origin ctx (get-in ctx [:fns target-fn-id :constraint]))
        parent (:source-list-fragment prior)
        position (when (and parent (re-matches #"item-[0-9]+" (name label)))
                   (parse-long (subs (name label) 5)))]
    (cond-> edge
      (and fragment (not (copied-list ctx fragment)) (= [target-fn-id origin-fn-id binding-id (second from)]
                                                        [(:builder-id fragment) (:owner-id fragment) (:binding-id fragment) [(:target-id fragment)]]))
      (assoc :source-list-fragment (assoc fragment :scope-path [] :target-path (second from)))
      (and position (true? (get (:required parent) position))
           (= binding-id (ids/binding-list-item-id (:binding-id parent) position)))
      (assoc :source-list-operand {:position position :item-id binding-id :ref-fn-id target-fn-id
                                   :binding-id (:binding-id parent)}))))


(defn- call-contract
  "A reference exposes inherited fields in addition to the child declaration.
   Resolve them through the same parent order and visibility rules as execution."
  [ctx child path]
  (let [own (descriptor/resolve-contract ctx child)]
    (if (descriptor/find-node own path)
      own
      (:contract (inheritance/declared-view ctx child)))))


(defn- single-writer?
  "Apply execution's occurrence-specific query selection. A local
   writer can hide a template reader only under its certified caller."
  [{:keys [owner callback] :as ctx} caller prefix link writers]
  (or (= [link] (mapv :id writers))
      (when (and callback (= 2 (count writers)) (seq prefix))
        (let [origin [(:writer callback)]
              at (into origin prefix)
              local (some #(when (= link (:id %)) %) writers)
              template (some #(when (not= link (:id %)) %) writers)
              entries [(assoc local :origin-fn-id owner :origin-use-path origin)
                       (assoc template :origin-fn-id (:fn-id template) :origin-use-path at)]
              scope [(:caller callback) at]]
          (and (= owner (:fn-id local)) (= prefix (get-in ctx [:bindings link :scope-path]))
               template (not= link (:id template))
               (= [] (get-in ctx [:bindings (:id template) :scope-path]))
               (or (and (= caller (:fn-id template))
                        (= [link] (mapv :id (callback-map/with-query-readers ctx scope entries))))
                   (= [link] (mapv :id (callback-map/with-forwarding ctx scope entries)))))))))


(defn- checked-step
  [{:keys [owner contract bindings by-owner] :as ctx} [caller edges enclosing] prefix link]
  (let [{origin :fn-id via :target-path child :ref-fn-id :as row} (some-> (bindings link) rows/normalize)
        lineage (inheritance/declaration-order ctx caller)
        ;; Public projections belong to their declaring root. Keep its
        ;; enclosing writers, but never import root-only readers from a
        ;; nested invocation or an inherited template (see input.analysis).
        candidates (into enclosing
                         (comp (mapcat by-owner)
                               (remove #(and (:public-root %)
                                             (or (seq prefix) (not= owner (:fn-id %))))))
                         lineage)
        writers (for [candidate candidates
                      :when (and (empty? (:scope-path candidate)) (= via (:target-path candidate))
                                 (:expression-kind candidate))]
                  candidate)]
    (when-not (and (= link (:id row)) (= "ref" (:expression-kind row))
                   (uuid? child) (= 1 (count via)) (single-writer? ctx caller prefix link writers)
                   (not (some #{link} prefix)))
      (reject! :unsupported-export-scope))
    (let [input (if (and (empty? prefix) (= owner origin)) contract (call-contract ctx caller via))
          [through] (field-path input via)
          edge {:name through :from [[owner prefix] via] :origin-fn-id origin :binding-id link :target-fn-id child}
          nested (into [] (keep (fn [{:keys [scope-path] :as candidate}]
                                  (when (= link (first scope-path))
                                    (assoc candidate :scope-path (subvec scope-path 1))))) candidates)]
      [child (conj edges (reference-edge ctx (peek edges) edge)) nested])))


(defn- reference-chain
  "Reuse the checked prefix of a nested call within one immutable owner.
   Keep the enclosing writers in the cache so the full uniqueness check
   still runs when two paths diverge."
  [{:keys [owner checked-prefixes] :as ctx} scope-path]
  (loop [state [owner [] []] prefix []]
    (if (= prefix scope-path)
      (second state)
      (let [link (nth scope-path (count prefix))
            path (conj prefix link)
            step (or (get @checked-prefixes path)
                     (let [result (checked-step ctx state prefix link)]
                       (vswap! checked-prefixes assoc path result)
                       result))]
        (recur step path)))))


(defn- check-disclosure!
  "The graph's vault-path stripping applies only to legacy :args. No
   resolver or hidden value may be serialized into a structured binding."
  [frozen contract owned]
  (let [protected? (fn [type] (or (types/contains-secret? type) (types/contains-hide-result-marker? type)))]
    (when (or (some :resolver-fn-id owned)
              (context/call-with-types frozen #(some (comp protected? :type) (tree-seq :fields :fields contract))))
      (reject! :concealed-export-binding))))


(def ^:private primitive-names
  (into {} (map (fn [[k id]] [id k])) (ids/primitive-fn-ids)))


(defn- inline-record-type
  "The anonymous ID covers the original spelling, including short names
   and erased list syntax. Only accept a shape that recreates that ID."
  [{:keys [id anonymous-hash constraint]} fields leaf]
  (let [receipts (into {} (map (juxt :field-id :type)) (field-receipt/entries constraint))
        qualified (into {} (map (fn [{:keys [id name type-id]}] [name (or (receipts id) (leaf type-id))])) fields)
        short-name #(if (qualified-keyword? %) (keyword (name %)) %)
        expand #(if (= :sequence %) [:list :any] %)
        names (filter qualified-keyword? (vals qualified))
        local (when (= (count (set names)) (count (set (map short-name names)))) (update-vals qualified short-name))]
    (when-not (= id (ids/anonymous-fn-id anonymous-hash)) (reject! :unsupported-export-reference))
    (or (some (fn [shape]
                (when (and (format/configuration-type? shape) (= id (records/resolve-type-ref shape {})))
                  shape))
              (mapcat #(vector % (update-vals % expand)) (remove nil? [qualified local])))
        (reject! :unsupported-export-reference))))


(defn- physical-type
  "Recover the shape of an anonymous stored list or record. Keep the
   nominal identity of each leaf and never erase optional field semantics."
  [{:keys [members] :as ctx} {:keys [id element-fn-id] :as row}]
  (let [leaf #(or (primitive-names %) (qualified-name ctx %))
        fields (:fields (descriptor/resolve-descriptor ctx id))]
    (when (or (and (:constraint row) (not (and (:anonymous-hash row) (field-receipt/receipt? (:constraint row)))))
              (:base-fn-id row)
              (:return-type-fn-id row) (seq (:parent-ids row)))
      (reject! :unsupported-export-reference))
    (cond
      (and element-fn-id (nil? (:anonymous-hash row)) (empty? (members id))) [:list (leaf element-fn-id)]
      (and (nil? element-fn-id) (seq fields)
           (= (count fields) (count (members id)) (count (set (map :name fields))))
           (every? #(and (:required %) (not (contains? % :default))) fields))
      (if (:anonymous-hash row)
        (inline-record-type row fields leaf)
        (into {} (map (fn [{:keys [name type-id]}] [name (leaf type-id)])) fields))
      :else (reject! :unsupported-export-reference))))


(defn- configured-type
  "Keep nominal references inside anonymous collections. An expanded
   descriptor would lose the distinction between two equal named records."
  [{:keys [fns] :as ctx} id]
  (let [{:keys [name namespace-id constraint] :as row} (fns id)]
    (cond
      (primitive-names id) (primitive-names id)
      (or name namespace-id) (qualified-name ctx id)
      (and (= id (:id row)) (nominal/structural-body? row)
           (#{:list :map :set :tuple :union} (first constraint)))
      (let [references (into {} (map (fn [target] [target (qualified-name ctx target)])) (nominal/references row))
            type (nominal/decode constraint references (constantly nil))]
        (when-not (format/collection-type? #(or (types/primitive? %) (some #{%} (vals references))) type)
          (reject! :unsupported-export-reference))
        type)
      (= id (:id row)) (physical-type ctx row)
      :else (reject! :unsupported-export-reference))))


(defn- callable-rows
  "Check every anonymous declaration against the frozen rows. Expand SQL
   provenance only outside this comparison, never inside the authored shape."
  [{:keys [fns]} type]
  (mapv (fn [{:keys [id] :as expected}]
          (let [row (get fns id)]
            (when-not (and row (not-any? some? (vals (apply dissoc row :author-id :author-label (keys expected)))))
              (reject! :unsupported-export-reference))
            (assoc (select-keys row (keys expected)) :kind :fn)))
        (records/inline-fn-type-rows-from-form type)))


(defn- callable-type
  "Only the original structural form reproduces the anonymous UUID.
   Short names must map one-to-one to independently checked nominal IDs."
  [{:keys [fns] :as ctx} id]
  (let [row (fns id)
        refs (into {} (map (fn [target] [target (qualified-name ctx target)])) (nominal/references row))
        local (update-vals refs #(keyword (name %)))]
    (or (some (fn [labels]
                (let [type (nominal/decode (:constraint row) labels (constantly nil))
                      names (into {} (map (fn [[k v]] [v k])) labels)]
                  (when (and (= (count labels) (count names)) (or (rich/callable-shape? type) (rich/closed-callable-shape? type))
                             (= id (:id (first (records/inline-fn-type-rows-from-form type)))))
                    (let [rows (callable-rows ctx type)]
                      (when (rich/callable-field? (group-by :id rows) id type names)
                        {:type type ::rows rows ::names names})))))
              (distinct [refs local]))
        (reject! :unsupported-export-reference))))


(defn- projection-pin?
  "A local projection may preserve the original target annotation while
   exposing a more specific alias. Never infer a third type from the value."
  [{:keys [contract fields] :as ctx} source target id]
  (and (= 1 (count source) (count target))
       (some (fn [[input path]]
               (let [{:keys [type type-id]} (descriptor/node-at input path)]
                 (and (= type-id (get-in fields [(first path) :type-fn-id]))
                      (or (= id type-id)
                          (and (= type-id (ids/primitive-fn-id :sequence))
                               (vector? type) (= :set (first type))
                               (nominal/structural-body? (get-in ctx [:fns id]))
                               (= type (:type (descriptor/resolve-descriptor ctx id))))))))
             [[(or (::projection-root ctx) contract) source] [contract target]])))


(defn- stored-domain
  [ctx domain]
  (let [refs (into {} (map #(vector % (qualified-name ctx %))) (nominal/references {:constraint domain}))]
    (let [expanded (nominal/decode domain #(:type (descriptor/resolve-descriptor ctx %)) (constantly nil))]
      (when (context/call-with-types ctx #(or (types/contains-secret? expanded)
                                              (types/contains-hide-result-marker? expanded)))
        (reject! :concealed-export-binding)))
    {:type (nominal/decode domain refs (constantly nil))
     ::domain-names (into {} (map (fn [[id label]] [label id])) refs)}))


(defn- binding-types
  "Resolve type assertions from the frozen declaration only. Projection
   pins must agree with the physical source or target field."
  [{:keys [contract fns] :as ctx} local]
  (into {}
        (keep (fn [{:keys [expression-kind projection-path target-path projection-scope-path]
                    binding :id id :type-override-fn-id}]
                (when id
                  (when-not (and (nil? (get-in fns [id :input-type-fn-id]))
                                 (or (nil? expression-kind) (contains? #{"ref" "value"} expression-kind)
                                     (and (= "projection" expression-kind) (= [] projection-scope-path)
                                          (projection-pin? ctx projection-path target-path id))))
                    (reject! :unsupported-export-binding))
                  (let [type (:type (descriptor/resolve-descriptor ctx id))]
                    (when (context/call-with-types ctx #(or (types/contains-secret? type)
                                                            (types/contains-hide-result-marker? type)))
                      (reject! :concealed-export-binding)))
                  [(field-path contract target-path)
                   (let [row (fns id)
                         descriptor (fns (get-in ctx [:fns (:owner ctx) :input-type-fn-id]))
                         domain (when (field-receipt/binding-domains? (:constraint descriptor))
                                  (domains/stored-type ctx [binding id]))]
                     (assoc (cond
                              domain (stored-domain ctx domain)
                              (and (:anonymous-hash row) (= :fn (first (:constraint row)))) (callable-type ctx id)
                              :else {:type (configured-type ctx id)})
                            :type-override-fn-id id))])))
        local))


(defn- occurrence
  [{:keys [owner fns snapshot-id] :as ctx} scope-path target-path]
  (when-not (and (seq scope-path) (= 1 (count target-path)))
    (reject! :unsupported-export-scope))
  (let [edges (reference-chain ctx scope-path)
        child (:target-fn-id (peek edges))
        input (call-contract ctx child target-path)
        [leaf] (field-path input target-path)]
    (check-disclosure! ctx (descriptor/node-at input target-path) [])
    {:public-path (conj (mapv :name edges) leaf) :edges edges
     :field-owner child :owner-parents (:parent-ids (fns owner))
     :address [[owner scope-path] target-path] :snapshot-id snapshot-id}))


(defn- callback-argument?
  [{:keys [owner contract callback members fields]} {:keys [id projection-path projection-scope-path]}]
  (when (and callback (= [] projection-scope-path) (= 1 (count projection-path)))
    (let [writer (:writer callback)
          carrier (migration/derived-id :callback-envelope-input owner writer)
          field (migration/derived-id :callback-envelope-field owner writer)]
      (and (= [field] projection-path) (= "arg" (get-in fields [field :name]))
           (= [[carrier field]] (mapv (juxt :fn-id :slot-id) (members carrier)))
           (some #{id} (:local-bindings callback))
           (not-any? #(= :$callback-arg (:name %)) (:fields contract))))))


(defn- scoped-route
  [{:keys [contract] :as ctx}
   {:keys [expression-kind scope-path target-path projection-scope-path projection-path ref-fn-id value type-override-fn-id] :as row}]
  (let [{path :public-path :keys [edges field-owner] :as target} (occurrence ctx scope-path target-path)
        origin (when ref-fn-id (receipt/parsed-origin ctx (get-in ctx [:fns ref-fn-id :constraint])))
        list-proof (when (scoped-list-target? row origin)
                     (let [child (call-contract ctx field-owner target-path)
                           usage (list-use (assoc ctx :contract child) (assoc row :scope-path []) origin)]
                       (when-not (and (empty? (:history usage)) (every? #(= :ref (first %)) (get-in usage [:form 1 :items])))
                         (reject! :unsupported-export-list))
                       (assoc usage :target-id (:target-id origin))))
        donor (when (seq projection-scope-path) (occurrence ctx projection-scope-path projection-path))
        nested? (boolean (next edges))
        expression (case expression-kind
                     "ref" {:kind :ref :fn-id ref-fn-id}
                     "value" {:kind :value :value value}
                     "projection" (when (and (vector? projection-scope-path) (= 1 (count projection-path)))
                                    {:kind :projection})
                     nil)
        projection? (= :projection (:kind expression))
        argument? (and projection? (callback-argument? ctx row))
        fallback (when (and (nil? expression-kind) (= [] projection-scope-path) (= 1 (count projection-path)))
                   (let [[writer & more] (filter #(and (= [] (:scope-path %)) (= projection-path (:target-path %))
                                                       (#{"ref" "value"} (:expression-kind %)))
                                                 ((:by-owner ctx) (:owner ctx)))]
                     (when (and writer (empty? more)) (:id writer))))
        pin (when (and type-override-fn-id (or (nil? expression-kind) (= "ref" expression-kind)
                                               (and projection? (= [] projection-scope-path))))
              (let [input (call-contract ctx field-owner target-path)]
                (cond-> (get (binding-types (assoc ctx :contract input ::projection-root contract) [row]) [(peek path)])
                  (and (nil? expression-kind) (string? (:description row))) (assoc :description (:description row)))))]
    (when-not (and (or expression fallback (and pin (nil? expression-kind) (nil? projection-path)))
                   (not= (:address donor) (:address target)))
      (reject! :unsupported-export-scope))
    [path (cond-> (assoc target :nested-reader? nested? :row (cond-> (binding-record row) (nil? expression-kind) (assoc :expression-kind nil)))
            expression (assoc :expression expression)
            list-proof (assoc :scoped-list list-proof)
            projection? (assoc :source-names (or (:public-path donor) (when argument? [:$callback-arg]) (field-path contract projection-path)))
            argument? (assoc :callback-argument (first projection-path))
            donor (assoc :installed-donor donor)
            (and projection? pin) (assoc :lexical-rename true)
            fallback (assoc :fallback-origin fallback :configuration {:default [:project (field-path contract projection-path)]})
            pin (assoc :configuration (select-keys pin [:type :description]) :pin pin))]))


(defn- continuation-item?
  "A reference through an appended list crosses the previous builder's
   tail. Recover the whole constructor chain before accepting the item."
  [{:keys [bindings fns] :as ctx}
   {:keys [binding-id target-fn-id origin-fn-id from] label :name}]
  (let [[[_ prefix] slot] from
        prior (bindings (peek prefix))
        scope (:scope-path prior)
        origin (receipt/parsed-origin ctx (:constraint (fns origin-fn-id)))
        index (when (re-matches #"item-[0-9]+" (name label)) (parse-long (subs (name label) 5)))]
    (when (and origin (seq scope) index
               (< (count scope) (count prefix))
               (= scope (subvec prefix (- (count prefix) (count scope) 1) (dec (count prefix))))
               (= origin-fn-id (:builder-id origin) (:ref-fn-id prior))
               (= slot [(ids/slot-id origin-fn-id label)])
               (= binding-id (ids/binding-list-item-id (:id prior) index))
               (true? (get (:required origin) index)))
      (let [owner (:fn-id prior)
            usage (list-use (assoc ctx :owner owner :contract (descriptor/resolve-contract ctx owner)) prior origin)]
        (boolean (some #(and (= binding-id (:id %)) (= target-fn-id (:ref-fn-id %))
                             (= slot (:target-path %)) (= origin-fn-id (:fn-id %))) (:records usage)))))))


(defn- context-for
  [{:keys [owner fns contract by-owner bindings snapshot-id] :as ctx} uses routes references]
  (let [row (fns owner)
        input (fns (:input-type-fn-id row))
        constraint (:constraint input)
        domains? (field-receipt/binding-domains? constraint)
        ;; Reusing one field at different calls must not collapse their
        ;; identities before the module parser checks for duplicate records.
        owned (remove :public-name (by-owner owner))
        origins (into {} (map (fn [{:keys [id scope-path target-path] :as binding}]
                                (when-not (= binding (some-> (bindings id) rows/normalize))
                                  (reject! :export-binding-drift))
                                [[[owner scope-path] target-path] id])) owned)]
    (when-not (= (count origins) (count owned)) (reject! :export-source-drift))
    {:fn-id owner :scope [owner []] :input-type-id (:input-type-fn-id row)
     ::module/generated-owners (::generated-owners ctx)
     :contract (update contract :fields
                       #(mapv (fn [field] (merge field (get-in uses [[(:id field)] :field]))) %))
     :declaration-records (cond-> [(assoc row :kind :fn)]
                            domains? (conj (cond-> (assoc input :kind :fn)
                                             (seq (second constraint)) (assoc :constraint [field-receipt/tag (second constraint)])
                                             (empty? (second constraint)) (dissoc :constraint))))
     :origin-ledger {} :binding-domains (when domains? (last constraint))
     :name->id (into {} (map (fn [[id ref]] [ref id])) references)
     :list-type-names (into {} (mapcat :type-names) (vals uses))
     :list-history (update-vals uses :history) :explicit-list-binding? true :scoped-inputs routes
     ;; An archived UUID can differ from a newly derived one. Reconstruct
     ;; its full prefix independently, including each unique visible writer.
     ;; A synthetic list owner has no named identity and always requires
     ;; its constructor receipt and positional item proof instead.
     ::scoped/installed-edge? (fn [{:keys [from binding-id origin-fn-id] :as edge}]
                                (and (= edge (peek (reference-chain ctx (conj (second (first from)) binding-id))))
                                     (or (continuation-item? ctx edge) (copied-edge? ctx edge)
                                         (some? (qualified-name ctx origin-fn-id)))))
     ::scoped/snapshot-id snapshot-id
     ::scoped/installed-contract (fn [snapshot child path]
                                   (when-not (= snapshot snapshot-id) (reject! :export-binding-drift))
                                   (call-contract ctx child path))
     :inherited-scoped-refs (into {}
                                  (keep (fn [{:keys [edges]}]
                                          (let [{:keys [origin-fn-id binding-id target-fn-id from]} (first edges)]
                                            (when (not= owner origin-fn-id)
                                              [binding-id {:fn-id origin-fn-id :ref-fn-id target-fn-id
                                                           :slot-id (first (second from))}]))))
                                  (concat (vals routes) (keep :installed-donor (vals routes))))
     :binding-id (fn [scope path]
                   (or (origins [scope path])
                       (when (= scope [owner []]) (reduce ids/binding-id owner path))
                       (reject! :export-binding-drift)))}))


(defn- verify-module!
  [definition context uses owned]
  (let [source {:input-format 2 :namespace (:namespace definition) :fns [definition]}
        options {:context-for (constantly context)}
        parsed (module/parse-module-v2 source options)
        emitted (module/emit-module-v2 parsed options)
        actual (first (:definitions parsed))]
    (when-not (migration/same-edn? source emitted) (reject! :export-source-drift))
    (when-not (migration/same-edn? (:binding-domains context) (:binding-domains actual))
      (reject! :export-binding-drift))
    (verify-lists! uses actual (:contract context))
    (let [records (filterv #(and (= :input-binding (:kind %)) (= (:fn-id context) (:fn-id %))) (:records parsed))]
      (same-bindings! owned records)
      records)))


(defn- binding-descriptions
  [contract local]
  (into {}
        (keep (fn [{:keys [description expression-kind target-path id]}]
                (when (and expression-kind (some? description))
                  [(field-path contract target-path)
                   {:description description :target-path target-path :binding-id id}])))
        local))


(defn- field-annotations
  "An unbound occurrence can still carry a type or description. Rebuild
   only that policy and let the record comparison reject any extra data."
  [{:keys [owner contract]} pins local]
  (into {}
        (keep (fn [{:keys [expression-kind target-path id description projection-path projection-scope-path]}]
                (when-not expression-kind
                  (when-not (or (= 1 (count target-path))
                                (and (= 2 (count target-path)) (= [] projection-scope-path)
                                     (= 1 (count projection-path)) (nil? description)))
                    (reject! :unsupported-export-binding))
                  (let [path (field-path contract target-path)
                        spec (cond-> (get pins path {})
                               description (assoc :description description)
                               (and (= [] projection-scope-path) (seq projection-path))
                               (assoc :default [:project (field-path contract projection-path)]))
                        row (merge {:kind :input-binding :id id :fn-id owner :scope-path [] :target-path target-path
                                    :expression-kind nil :value-present false}
                                   (select-keys spec [:type-override-fn-id :description]))]
                    [path (assoc spec :target-path target-path :row row)]))))
        local))


(defn- callable-context
  "Supply the same declaration evidence as a source parse. Only local
   pins can contribute a reference assertion or a physical alias slot."
  [options {:keys [fields contract]} pins local]
  (reduce
    (fn [options {:keys [target-path expression-kind projection-path ref-fn-id id]}]
      (let [path (field-path contract target-path)
            {::keys [rows names] :as spec} (get pins path)]
        (if-not rows
          options
          (let [alias-slot (when (= "projection" expression-kind) (fields (first projection-path)))
                evidence (cond-> rows alias-slot (conj (assoc alias-slot :kind :slot)))]
            (when (some (fn [[k v]] (not= v (get-in options [:type-name->id k] v))) names)
              (reject! :unsupported-export-reference))
            (cond-> (-> options
                        (update :declaration-records into evidence)
                        (update :type-name->id merge names)
                        (update :named-projection-type-id merge names))
              ;; Restore the exact signature on this alias only. The resolved
              ;; descriptor expands nominal names and implicit effects.
              alias-slot
              (update-in [:contract :fields]
                         (fn [nodes] (mapv #(if (= (:id alias-slot) (:id %)) (assoc % :type (:type spec)) %) nodes)))
              (= "ref" expression-kind)
              (assoc-in [:callable-reference-pins path]
                        (assoc spec :target-path target-path :ref-fn-id ref-fn-id :binding-id id)))))))
    options local))


(defn- authored-contract
  "Local targets and projection sources can live in an ancestor. Resolve
   them in the effective declaration only when a local address needs it.
   A scoped target belongs to its own call and cannot add fields here."
  [frozen owner owned]
  (let [own (descriptor/resolve-contract frozen owner)
        missing? (fn [path] (and (seq path) (not (descriptor/find-node own path))))]
    (if (some (fn [{:keys [scope-path target-path projection-scope-path projection-path]}]
                (or (and (empty? scope-path) (missing? target-path))
                    (and (= [] projection-scope-path) (missing? projection-path)))) owned)
      (:contract (inheritance/declared-view frozen owner))
      own)))


(defn- shared-sources
  "When a public slot fans out to distinct same-name targets, preserve the
   route to the slot itself. Other targets are consumers of that slot."
  [{:keys [owner members fns fields]} routes]
  (let [paths (group-by (comp first :projection-path :row val)
                        (filter (fn [[path {:keys [row]}]]
                                  (and (= [] (:projection-scope-path row))
                                       (= 1 (count (:projection-path row)))
                                       (= (name (peek path)) (get-in fields [(first (:projection-path row)) :name]))))
                                routes))]
    (into {}
          (for [{:keys [slot-id id fn-id]} (members (:input-type-fn-id (fns owner)))
                :let [uses (paths slot-id)]
                :when (and (next uses) (= id (ids/fn-slot-id fn-id slot-id))
                           (some #(not= [slot-id] (get-in % [1 :row :target-path])) uses))
                :let [path (first (sort (keep (fn [[path {:keys [row]}]]
                                                (when (= [slot-id] (:target-path row)) path)) uses)))]
                :when path]
            [(peek path) {:path path :shared true}]))))


(defn- alias-sources
  "An alias can feed several independent occurrences of the same name.
   Preserve its declaring path, with the original nominal type when known."
  [{:keys [fields owner members fns] :as ctx} routes]
  (into {}
        (for [{:keys [slot-id]} (members owner)
              :let [{:keys [source-slot-id type-fn-id] label :name} (fields slot-id)
                    path (when source-slot-id
                           (first (sort (for [[path {:keys [row]}] routes
                                              :when (and (= [slot-id] (:projection-path row))
                                                         (= [] (:projection-scope-path row))
                                                         (= [source-slot-id] (:target-path row))
                                                         (= label (name (peek path))))]
                                          path))))]
              :when path
              :let [{:keys [id scope-path target-path]} (get-in routes [path :row])
                    member (ids/fn-slot-id owner slot-id)
                    via (cond
                          (and (= 1 (count scope-path))
                               (= id (migration/derived-id :forwarded-input member (first scope-path)))) :direct
                          (= id (migration/derived-id :forwarded-input member [scope-path target-path])) :membership)
                    type (fns type-fn-id)
                    declared (cond
                               (primitive-names type-fn-id) (primitive-names type-fn-id)
                               (:namespace-id type) (qualified-name ctx type-fn-id)
                               (and (:anonymous-hash type) (= :fn (first (:constraint type))))
                               (:type (callable-type ctx type-fn-id)))]
              :when declared]
          [(keyword label) (cond-> {:path path :type declared} via (assoc :via via))])))


(defn- alias-precedence
  "Keep explicit projection precedence only when the installed reader
   selects that exact inherited projection at the certified occurrence."
  [{:keys [owner bindings] :as ctx} routes pairs]
  (let [paths (into {} (map (fn [[path cert]] [(get-in cert [:row :id]) path])) routes)]
    (into {}
          (for [[new-id old-id] pairs
                :let [local (bindings new-id)
                      inherited (bindings old-id)
                      scope (:scope-path local)
                      split (- (count scope) (count (:scope-path inherited)))
                      path (paths new-id)
                      prefix (when (pos? split) (subvec scope 0 split))
                      child (get-in routes [path :edges (dec split) :target-fn-id])
                      replacement (assoc local :origin-fn-id owner :origin-use-path [])
                      original (assoc inherited :origin-fn-id child :origin-use-path prefix)]]
            (do
              (when-not (and path prefix (= child (:fn-id inherited))
                             (= [replacement] (archived/with-precedence ctx [owner scope] [replacement original])))
                (reject! :invalid-alias-precedence))
              [path (qualified-name ctx child)])))))


(defn- request-reads
  [ctx handler decoder reads]
  (let [handler-ctx (assoc ctx :owner handler :checked-prefixes (volatile! {}) :callback nil
                           :contract (descriptor/resolve-contract ctx handler))
        named (mapv (fn [scope]
                      (let [edges (reference-chain handler-ctx scope)]
                        (when-not (= decoder (:target-fn-id (peek edges))) (reject! :invalid-ambient-method))
                        (mapv :name edges))) reads)]
    (when-not (= (count named) (count (set named))) (reject! :invalid-ambient-method))
    (vec (sort named))))


(defn- reader-policy
  "Only the authorized installed graph can establish a reader policy."
  [{:keys [fns owner] :as ctx} routes]
  (let [{:keys [constraint] :as row} (fns owner)]
    (cond
      (ambient/receipt row)
      (let [{:keys [allocation scope handler decoder field reads factory-hash]} (ambient/receipt row)
            path (some (fn [[path {:keys [row]}]]
                         (when (and (ambient/allocation-port? owner allocation (:target-path row))
                                    (= [allocation scope handler] (mapv row [:id :scope-path :ref-fn-id]))) path)) routes)]
        (when-not (and path (= constraint (ambient/constraint allocation scope handler decoder field reads factory-hash)))
          (reject! :invalid-ambient-method))
        {:method path :handler (qualified-name ctx handler) :decoder (qualified-name ctx decoder)
         :factory-hash factory-hash :read-paths (request-reads ctx handler decoder reads)})

      (and (vector? constraint) (= :graphden.input/alias-reader-precedence-v1 (first constraint)))
      (let [raw (second constraint)
            pairs (when (and (vector? raw) (<= 1 (count raw) 32)
                             (every? #(and (vector? %) (= 2 (count %)) (every? string? %)) raw))
                    (mapv #(mapv parse-uuid %) raw))]
        (when-not (and pairs (every? uuid? (mapcat identity pairs)) (= (count pairs) (count (into {} pairs)))
                       (= constraint (archived/declaration (into {} pairs))))
          (reject! :invalid-alias-precedence))
        {:prefer-local (alias-precedence ctx routes pairs)}))))


(defn- replay-body
  [frozen paths by-owner owner source]
  (let [owned (by-owner owner)
        callback (callback-storage/installed-source frozen owner)
        contract (authored-contract frozen owner owned)
        ctx (assoc frozen :owner owner :contract contract :callback callback :paths paths :by-owner by-owner :checked-prefixes (volatile! {}))
        _ (rows/state owned)
        _ (check-disclosure! frozen contract owned)
        uses (context/call-with-types frozen #(list-uses ctx owned))
        operands (into #{} (comp (mapcat :records) (filter #(= :input-binding (:kind %))) (map :id)) (vals uses))
        {local true scoped false} (group-by #(empty? (:scope-path %)) (remove (comp operands :id) owned))
        labels (into {} (keep (fn [{:keys [public-name target-path] :as row}]
                                (when public-name
                                  (when-not (= 1 (count target-path)) (reject! :invalid-public-labels))
                                  [(first (field-path contract target-path)) row]))) local)
        exposed (filter :public-root scoped)
        exported (into {} (map (fn [row]
                                 [(:public-path (occurrence ctx (:scope-path row) (:target-path row))) row])) exposed)
        _ (when-not (= (count exported) (count exposed)) (reject! :invalid-public-labels))
        labels (merge labels exported)
        scoped (remove :public-root scoped)
        local (remove :public-name local)
        donors (into {} (keep (fn [{:keys [target-path expression-kind projection-path projection-scope-path]}]
                                (when (and (= "projection" expression-kind) (seq projection-scope-path))
                                  [target-path (occurrence ctx projection-scope-path projection-path)]))) local)
        routes (into {} (map (partial scoped-route ctx)) scoped)
        nested (keep :scoped-list (vals routes))
        constructors (set (keep #(get-in % [:row :id]) (filter :scoped-list (vals routes))))
        refs (into {} (map (fn [id] [id (qualified-name ctx id)]))
                   (keep :ref-fn-id (remove (comp constructors :id) (concat local scoped))))
        refs (into refs (mapcat :refs) nested)
        refs (into refs (mapcat :refs) (vals uses))
        bind (reduce (fn [result row]
                       (assoc-in result (field-path contract (:target-path row))
                                 (if-let [donor (donors (:target-path row))]
                                   [:project (:public-path donor)]
                                   (local-value ctx row)))) {} (filter :expression-kind local))
        bind (reduce-kv (fn [result path usage] (assoc-in result (field-path contract path) (:form usage))) bind uses)
        pins (into (binding-types ctx local) (keep (fn [[path {:keys [pin]}]] (when pin [path pin]))) routes)
        annotations (field-annotations ctx pins local)
        defaults (into {} (keep #(when (rows/default-source? %) [(:id %) (assoc (binding-record %) :expression-kind nil)])) local)
        descriptions (binding-descriptions contract local)
        fallbacks (into {} (keep (fn [[path cert]] (when (:fallback-origin cert) [path (:configuration cert)]))) routes)
        policies (merge-with merge pins annotations descriptions fallbacks)
        types (into {} (map (juxt :type identity)) (vals pins))
        policy (when-not callback (reader-policy ctx routes))
        declaration-ctx (cond-> ctx (or policy callback) (update-in [:fns owner] dissoc :constraint))
        shared-order (->> (get-in frozen [:members (get-in frozen [:fns owner :input-type-fn-id])])
                          (filter (fn [{:keys [fn-id slot-id id]}] (= id (ids/fn-slot-id fn-id slot-id))))
                          (sort-by :position)
                          (mapv #(keyword (get-in frozen [:fields (:slot-id %) :name]))))
        sources (merge (shared-sources ctx routes) (alias-sources ctx routes))
        aliases (mapv #(keyword (get-in frozen [:fields (:slot-id %) :name]))
                      (sort-by :position (get-in frozen [:members owner])))
        definition (cond-> (assoc (declaration declaration-ctx uses) :bind (scoped/emit-bindings bind (into {} (filter (comp :expression val)) routes) refs))
                     policy (assoc :reader-policy policy)
                     (seq labels) (assoc :public-names (update-vals labels
                                                                    (fn [{:keys [public-name projection-scope-path projection-path]}]
                                                                      (if public-name
                                                                        (keyword public-name)
                                                                        [:project (:public-path (occurrence ctx projection-scope-path projection-path))]))))
                     (seq sources) (assoc :alias-sources sources)
                     (next aliases) (assoc :alias-order aliases)
                     (next shared-order) (assoc :shared-order shared-order)
                     callback (assoc :callback-input callback)
                     (seq policies) (assoc :configure (update-vals policies #(select-keys % [:type :description :default]))))
        surface [:input :bind :configure :alias-order :alias-sources :callback-input :public-names :shared-order :reader-policy]
        parsed (if source
                 (do
                   (when-not (migration/same-edn? (select-keys definition surface) (select-keys source surface))
                     (reject! :installed-body-mismatch))
                   (merge (apply dissoc definition surface) (select-keys source surface)))
                 definition)
        options (assoc (context-for ctx uses routes refs) :installed-donors donors :resolve-config-type types :field-annotations annotations
                       :type-name->id (into {} (mapcat ::domain-names) (vals pins))
                       :origin-ledger {:installed-defaults defaults
                                       :list-templates (into {} (keep (fn [[[slot] usage]] (when-let [a (:template usage)] [slot a]))) uses)
                                       :list-target-origins (into {} (keep (fn [[[slot] usage]] (when-let [a (:archive usage)] [slot a]))) uses)}
                       ::module/public-origins labels :shared-order shared-order :reader-policy policy
                       :binding-descriptions descriptions :callback-input callback :alias-order aliases :alias-sources sources)
        options (callable-context options ctx pins local)
        records (verify-module! parsed options uses owned)]
    {:definition parsed :records records :covered (into operands (map :id) owned)}))


(defn- recover-body
  [frozen paths by-owner owner]
  (replay-body frozen paths by-owner owner nil))


(defn- index-bindings
  [frozen]
  (group-by :fn-id (map rows/normalize (vals (:bindings frozen)))))


(defn installed-body-reader
  "Parse the supplied V2 input surface with identities from a frozen view.
   Return only records re-created by the reader and matched to that view."
  [frozen paths]
  (let [frozen (inheritance/with-binding-index frozen)
        by-owner (index-bindings frozen)]
    (fn [owner source]
      (select-keys (replay-body frozen paths by-owner owner source) [:definition :records]))))


(defn checked-body-reader
  "Index one authorized, immutable view once for a batch of independent
   declarations. Each call still performs the full source round trip."
  [frozen paths]
  (let [frozen (inheritance/with-binding-index frozen)
        by-owner (index-bindings frozen)]
    (fn [owner] (:definition (recover-body frozen paths by-owner owner)))))


(defn checked-body
  "Recover one deterministic declaration from an authorized frozen view.
   Unsupported metadata and scopes fail the whole exchange."
  [frozen paths owner]
  ((checked-body-reader frozen paths) owner))


(defn stock-bodies
  "Derive the complete composition set from the installed graph, independently
   of the wire. Every binding belongs to a body or a proven list constructor."
  [catalog frozen paths]
  (stock/verify-authorized! catalog frozen)
  (let [owners (filterv #(seq (:parent-ids %)) (vals (:fns frozen)))]
    (when-not (and (seq owners) (every? #(and (:name %) (:input-type-fn-id %)) owners))
      (reject! :unsupported-export-owner))
    (let [frozen (inheritance/with-binding-index frozen)
          bodies (mapv (comp (partial recover-body frozen paths (index-bindings frozen)) :id) owners)]
      (when-not (= (set (keys (:bindings frozen))) (into #{} (mapcat :covered) bodies))
        (reject! :unrepresented-stock-binding))
      (mapv :definition bodies))))


(defn stock-closure-bodies
  "Each bounded view must independently verify its full closure. A shared
   dependency has one declaration in the final graph, even across batches."
  [catalog views]
  (let [add (fn [seen {:keys [name] ns-label :namespace :as body}]
              (let [key [ns-label name]]
                (when-let [prior (get seen key)]
                  (when-not (migration/same-edn? prior body)
                    (reject! :stock-body-mismatch)))
                (assoc seen key body)))]
    (vals (reduce (fn [seen [frozen paths]]
                    (reduce add seen (stock-bodies catalog frozen paths)))
                  {} views))))


(defn verify-stock!
  "Compare the complete set of supplied package compositions before they
   can be skipped. Both the resolved view and the installer are independent
   of the incoming definitions. This function never installs stock rows."
  ([catalog views definitions]
   (let [expected (stock-closure-bodies catalog views)
         order #(sort-by (juxt :namespace :name) %)]
     (when-not (and (seq expected) (vector? definitions)
                    (every? #(and (map? %) (string? (:namespace %)) (simple-keyword? (:name %))) definitions)
                    (migration/same-edn? (order expected) (order definitions)))
       (reject! :stock-body-mismatch))
     true))
  ([catalog frozen paths definitions]
   (verify-stock! catalog [[frozen paths]] definitions)))
