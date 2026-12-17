(ns graphden.packages.structured-graph-codec
  "Whole-graph EDN for checked V2 package bodies. The installed declaration
   supplies field identities. Nothing in an incoming definition can establish
   an origin, register a native function or authorize a read."
  (:require
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.inheritance :as inheritance]
    [graphden.input.list-builder :as builder]
    [graphden.input.list-constructor-receipt :as receipt]
    [graphden.input.list-records :as lists]
    [graphden.input.migration :as migration]
    [graphden.input.module :as module]
    [graphden.input.rows :as rows]
    [graphden.input.scoped-source :as scoped]
    [graphden.input.stock-source :as stock]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(defn- reject!
  [code]
  (throw (ex-info "Cannot exchange structured graph body"
                  {:type :package-error/structured-bundle :code code})))


(defn- qualified-name
  [{:keys [fns paths]} id]
  (let [{:keys [namespace-id name]} (fns id)
        path (get paths namespace-id)]
    (when-not (and (string? path) (seq path) (string? name) (simple-keyword? (keyword name))
                   (= id (ids/fn-id path (keyword name))))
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
                                        (seq (:type-names usage)) (assoc :type (get-in usage [:field :type])))]))) (:fields contract))]
    (when-not (and (= 1 (count parent-ids))
                   (not-any? some? (vals (apply dissoc (fns owner) declaration-keys)))
                   ;; Occurrence defaults below a record need their own path in EDN.
                   (not-any? #(contains? % :default)
                             (mapcat #(rest (tree-seq :fields :fields %)) (:fields contract))))
      (reject! :unsupported-export-owner))
    (cond-> {:namespace (namespace ref) :name (keyword (name ref))
             :parent (qualified-name ctx (first parent-ids)) :input input}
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
  [{:keys [fns fields members by-owner]} owner edge builder]
  (let [input (get-in fns [builder :input-type-fn-id])
        positions (members input)
        slots (mapv #(fields (:slot-id %)) positions)
        targets (set (map :id slots))
        operands (filter #(and (= [edge] (:scope-path %)) (targets (first (:target-path %))))
                         (by-owner owner))]
    ;; input-type-record explicitly includes a nil name and platform org.
    (concat [(structural :fn (fns builder))
             (merge {:name nil :org-id nil} (structural :fn (fns input)))]
            (map #(structural :fn-slot %) positions)
            (map #(structural :slot %) slots)
            (map binding-record (concat (by-owner builder) operands)))))


(defn- list-use
  [{:keys [owner contract fields] :as ctx} {:keys [id target-path ref-fn-id] :as edge} origin]
  (let [{:keys [owner-id builder-id binding-id target-id return-id list-type append-only? nominal-element? element-id]} origin
        local-declaration (descriptor/node-at contract target-path)]
    (when-not (and append-only? (not (types/contains-secret? list-type))
                   (not (types/contains-hide-result-marker? list-type)) (= owner owner-id) (= ref-fn-id builder-id)
                   (= [target-id] target-path) (= id binding-id (ids/binding-id owner target-id))
                   (= return-id (:type-id local-declaration)))
      (reject! :unsupported-export-list))
    ;; Evaluate disclosure on the resolved type. Materialization needs
    ;; the named element to preserve the installed operand type ID.
    (let [nominal (when nominal-element?
                    (when-not (and (nil? (get-in ctx [:fns element-id :input-type-fn-id]))
                                   (or (= :sequence (:type local-declaration)) (= list-type (:type local-declaration))))
                      (reject! :unsupported-export-list))
                    (qualified-name ctx element-id))
          type-names (if nominal {nominal element-id} {})
          field {:type (if nominal [:list nominal] list-type) :type-id return-id}
          rows (list-rows ctx owner id builder-id)
          fragment (lists/recover (assoc (builder/origin owner target-id) :resolved-identity? true :tail :append-only)
                                  field type-names rows)
          refs (into {} (map (fn [id] [id (qualified-name ctx id)])) (keep :fn-id (:items fragment)))
          labels (into {} (map (fn [id] [id (keyword (:name (fields id)))])) (keep :source-id (:items fragment)))]
      {:records (conj (vec rows) (binding-record edge)) :field field :type-names type-names
       :form (builder/emit-fragment fragment refs labels) :refs refs})))


(defn- list-uses
  [{:keys [fns] :as ctx} owned]
  (into {}
        (keep (fn [{:keys [ref-fn-id target-path scope-path] :as row}]
                (when (and ref-fn-id (empty? scope-path))
                  (when-let [origin (receipt/parsed-origin ctx (get-in fns [ref-fn-id :constraint]))]
                    [target-path (list-use ctx row origin)]))))
        owned))


(defn- verify-lists!
  "Module syntax infers a new list identity. The installed receipt also
   records the original edge UUID and the rich list type erased by its FK."
  [uses parsed]
  (when-not (= (set (keys uses)) (set (keys (:list-builders parsed))))
    (reject! :export-list-drift))
  (doseq [[path {:keys [records field type-names]}] uses]
    (let [[fragment] (get-in parsed [:list-builders path :fragments])
          regenerated (lists/materialize-chain [(assoc fragment :resolved-identity? true)] field type-names)
          ordered #(sort-by (juxt :kind :id) %)]
      (when-not (migration/same-edn? (ordered records) (ordered regenerated))
        (reject! :export-list-drift)))))


(defn- reference-edge
  "List operands keep the original item UUID. Only attach the item proof
   after checking the preceding constructor, its receipt and the position."
  [ctx prior {:keys [binding-id target-fn-id origin-fn-id from] label :name :as edge}]
  (let [fragment (receipt/parsed-origin ctx (get-in ctx [:fns target-fn-id :constraint]))
        parent (:source-list-fragment prior)
        position (when (and parent (re-matches #"item-[0-9]+" (name label)))
                   (parse-long (subs (name label) 5)))]
    (cond-> edge
      (and fragment (= [target-fn-id origin-fn-id binding-id (second from)]
                       [(:builder-id fragment) (:owner-id fragment) (:binding-id fragment) [(:target-id fragment)]]))
      (assoc :source-list-fragment (assoc fragment :scope-path [] :target-path (second from)))
      (and position (true? (get (:required parent) position))
           (= binding-id (ids/binding-list-item-id (:binding-id parent) position)))
      (assoc :source-list-operand {:position position :item-id binding-id :ref-fn-id target-fn-id
                                   :binding-id (:binding-id parent)}))))


(defn- reference-chain
  "Follow the stored occurrence, including an inherited reference only when
   it is the unique local writer for that field in the current lineage."
  [{:keys [owner contract bindings by-owner] :as ctx} scope-path]
  (loop [caller owner input contract edges [] prefix []]
    (if (= prefix scope-path)
      edges
      (let [link (nth scope-path (count prefix))
            {origin :fn-id via :target-path child :ref-fn-id :as row} (some-> (bindings link) rows/normalize)
            lineage (inheritance/declaration-order ctx caller)
            writers (for [id lineage
                          candidate (by-owner id)
                          :when (and (empty? (:scope-path candidate)) (= via (:target-path candidate))
                                     (:expression-kind candidate))]
                      (:id candidate))]
        (when-not (and (= link (:id row)) (= "ref" (:expression-kind row)) (= [] (:scope-path row))
                       (uuid? child) (= 1 (count via)) (= [link] (vec writers))
                       (not (some #{link} prefix)))
          (reject! :unsupported-export-scope))
        (let [[through] (field-path input via)
              edge {:name through :from [[owner prefix] via] :origin-fn-id origin :binding-id link :target-fn-id child}]
          (recur child (descriptor/resolve-contract ctx child) (conj edges (reference-edge ctx (peek edges) edge)) (conj prefix link)))))))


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


(defn- binding-types
  "Resolve type assertions from the frozen declaration only. A projection
   must additionally match the physical identity of the source field."
  [{:keys [contract fields fns] :as ctx} local]
  (into {}
        (keep (fn [{:keys [expression-kind projection-path target-path projection-scope-path]
                    id :type-override-fn-id}]
                (when id
                  (when-not (and (nil? (get-in fns [id :input-type-fn-id]))
                                 (or (nil? expression-kind) (contains? #{"ref" "value"} expression-kind)
                                     (and (= "projection" expression-kind) (= [] projection-scope-path)
                                          (= 1 (count projection-path) (count target-path))
                                          (= id (:type-id (descriptor/node-at contract projection-path))
                                             (get-in fields [(first projection-path) :type-fn-id])))))
                    (reject! :unsupported-export-binding))
                  (let [type (:type (descriptor/resolve-descriptor ctx id))]
                    (when (context/call-with-types ctx #(or (types/contains-secret? type)
                                                            (types/contains-hide-result-marker? type)))
                      (reject! :concealed-export-binding)))
                  [(field-path contract target-path)
                   {:type (or (primitive-names id) (qualified-name ctx id)) :type-override-fn-id id}])))
        local))


(defn- scoped-route
  [{:keys [owner contract fns snapshot-id] :as ctx}
   {:keys [expression-kind scope-path target-path projection-scope-path projection-path ref-fn-id value] :as row}]
  (when-not (and (seq scope-path) (= 1 (count target-path)))
    (reject! :unsupported-export-scope))
  (let [edges (reference-chain ctx scope-path)
        child (:target-fn-id (peek edges))
        input (descriptor/resolve-contract ctx child)
        field (first target-path)
        [leaf] (field-path input target-path)
        path (conj (mapv :name edges) leaf)
        nested? (boolean (next edges))
        expression (case expression-kind
                     "ref" {:kind :ref :fn-id ref-fn-id}
                     "value" {:kind :value :value value}
                     "projection" (when (and (= [] projection-scope-path) (= 1 (count projection-path)))
                                    {:kind :projection})
                     nil)
        projection? (= :projection (:kind expression))
        id (if projection?
             (migration/derived-id :forwarded-field owner (if nested? scope-path (first scope-path)) field)
             (ids/binding-id owner field))
        pin (when (= "ref" expression-kind)
              (get (binding-types (assoc ctx :contract input) [row]) [leaf]))]
    (when-not expression (reject! :unsupported-export-scope))
    (check-disclosure! ctx (descriptor/node-at input target-path) [row])
    [path (cond-> {:public-path path :edges edges :field-owner child :owner-parents (:parent-ids (fns owner))
                   :address [[owner scope-path] target-path] :snapshot-id snapshot-id
                   :expression expression :nested-reader? nested? :row (assoc (binding-record row) :id id)}
            projection? (assoc :source-names (field-path contract projection-path))
            pin (assoc :configuration (select-keys pin [:type]) :pin pin))]))


(defn- context-for
  [{:keys [owner fns contract by-owner bindings snapshot-id] :as ctx} uses routes references]
  (let [row (fns owner)
        ;; Replayed field paths may have kept a pre-migration UUID. Only
        ;; the exact local occurrence in the frozen view supplies that ID.
        local-ids (into {}
                        (keep (fn [{:keys [id scope-path target-path] :as binding}]
                                (when (empty? scope-path)
                                  (when-not (= binding (some-> (bindings id) rows/normalize))
                                    (reject! :export-binding-drift))
                                  [target-path id])))
                        (by-owner owner))]
    {:fn-id owner :scope [owner []] :input-type-id (:input-type-fn-id row)
     :contract (update contract :fields
                       #(mapv (fn [field] (merge field (get-in uses [[(:id field)] :field]))) %))
     :declaration-records [(assoc row :kind :fn)] :origin-ledger {}
     :name->id (into {} (map (fn [[id ref]] [ref id])) references)
     :list-type-names (into {} (mapcat :type-names) (vals uses))
     :list-history (update-vals uses (constantly [])) :scoped-inputs routes
     ::scoped/installed-contract (fn [snapshot child]
                                   (when-not (= snapshot snapshot-id) (reject! :export-binding-drift))
                                   (descriptor/resolve-contract ctx child))
     :inherited-scoped-refs (into {}
                                  (keep (fn [{:keys [edges]}]
                                          (let [{:keys [origin-fn-id binding-id target-fn-id from]} (first edges)]
                                            (when (not= owner origin-fn-id)
                                              [binding-id {:fn-id origin-fn-id :ref-fn-id target-fn-id
                                                           :slot-id (first (second from))}]))))
                                  (vals routes))
     :binding-id (fn [_ path] (or (local-ids path) (reduce ids/binding-id owner path)))}))


(defn- verify-module!
  [definition context uses owned]
  (let [source {:input-format 2 :namespace (:namespace definition) :fns [definition]}
        options {:context-for (constantly context)}
        parsed (module/parse-module-v2 source options)
        emitted (module/emit-module-v2 parsed options)
        actual (first (:definitions parsed))
        ;; Only the already verified physical occurrence can supply its
        ;; archived UUID. Portable expressions carry no binding UUID.
        address (juxt :scope-path :target-path)
        origins (into {} (map (juxt address :id)) owned)
        restore (fn [row]
                  (if (seq (:scope-path row))
                    (assoc row :id (origins (address row)))
                    row))]
    (when-not (and (= (count origins) (count owned)) (migration/same-edn? source emitted))
      (reject! :export-source-drift))
    (verify-lists! uses actual)
    (same-bindings! owned (map restore (filter #(and (= :input-binding (:kind %))
                                                     (= (:fn-id context) (:fn-id %))) (:records parsed))))))


(defn- field-annotations
  "An unbound occurrence can still carry a type or description. Rebuild
   only that policy and let the record comparison reject any extra data."
  [{:keys [owner contract]} pins local]
  (into {}
        (keep (fn [{:keys [expression-kind target-path id description]}]
                (when-not expression-kind
                  (when-not (= 1 (count target-path)) (reject! :unsupported-export-binding))
                  (let [path (field-path contract target-path)
                        spec (cond-> (get pins path {}) description (assoc :description description))
                        row (merge {:kind :input-binding :id id :fn-id owner :scope-path [] :target-path target-path
                                    :expression-kind nil :value-present false}
                                   (select-keys spec [:type-override-fn-id :description]))]
                    [path (assoc spec :target-path target-path :row row)]))))
        local))


(defn- recover-body
  [frozen paths by-owner owner]
  (let [contract (descriptor/resolve-contract frozen owner)
        ctx (assoc frozen :owner owner :contract contract :paths paths :by-owner by-owner)
        owned (by-owner owner)
        _ (rows/state owned)
        _ (check-disclosure! frozen contract owned)
        uses (context/call-with-types frozen #(list-uses ctx owned))
        operands (into #{} (comp (mapcat :records) (filter #(= :input-binding (:kind %))) (map :id)) (vals uses))
        {local true scoped false} (group-by #(empty? (:scope-path %)) (remove (comp operands :id) owned))
        routes (into {} (map (partial scoped-route ctx)) scoped)
        refs (into {} (map (fn [id] [id (qualified-name ctx id)])) (keep :ref-fn-id (concat local scoped)))
        refs (into refs (mapcat :refs) (vals uses))
        bind (reduce (fn [result row]
                       (assoc-in result (field-path contract (:target-path row)) (local-value ctx row))) {} (filter :expression-kind local))
        bind (reduce-kv (fn [result path usage] (assoc-in result (field-path contract path) (:form usage))) bind uses)
        pins (into (binding-types ctx local) (keep (fn [[path {:keys [pin]}]] (when pin [path pin]))) routes)
        annotations (field-annotations ctx pins local)
        policies (merge pins annotations)
        types (into {} (map (juxt :type identity)) (vals pins))
        definition (cond-> (assoc (declaration ctx uses) :bind (scoped/emit-bindings bind routes refs))
                     (seq policies) (assoc :configure (update-vals policies #(select-keys % [:type :description]))))]
    (verify-module! definition (assoc (context-for ctx uses routes refs) :resolve-config-type types :field-annotations annotations) uses owned)
    {:definition definition :covered (into operands (map :id) owned)}))


(defn- index-bindings
  [frozen]
  (group-by :fn-id (map rows/normalize (vals (:bindings frozen)))))


(defn checked-body-reader
  "Index one authorized, immutable view once for a batch of independent
   declarations. Each call still performs the full source round trip."
  [frozen paths]
  (let [by-owner (index-bindings frozen)]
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
    (let [bodies (mapv (comp (partial recover-body frozen paths (index-bindings frozen)) :id) owners)]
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
