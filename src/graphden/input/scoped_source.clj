(ns graphden.input.scoped-source
  "Read and emit certified reference input paths in an offline :bind map."
  (:require
    [graphden.input.core :as input]
    [graphden.input.list-builder :as builder]
    [graphden.input.list-records :as lists]
    [graphden.input.list-signature :as list-signature]
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]
    [graphden.packages.records.ids :as ids]))


(defn- reject!
  [code path]
  (throw (ex-info "Invalid scoped source binding" {:type :input/scoped-source :code code :path path})))


(defn local-form
  [bind]
  (if (map? bind) (reduce dissoc bind (filter vector? (keys bind))) bind))


(defn projected-default?
  "An absent scoped input can read a bound address in its owner."
  [spec]
  (let [form (:default spec)]
    (and (map? spec) (= #{:default} (set (keys spec))) (vector? form) (= 2 (count form))
         (let [[tag path] form]
           (and (= :project tag) (vector? path) (seq path) (every? simple-keyword? path))))))


(defn proposed-expression
  "Materialize a certified binding with the original value or an explicit projection."
  [{:keys [row shared-source fallback-origin]} original]
  (cond
    fallback-origin nil
    (and shared-source (= "projection" (:expression-kind row))) [:project (:public-path shared-source)]
    :else original))


(defn- read-leaf
  [{:keys [name->id contract scope inline-at]} {:keys [source-names field-id shared-source]} path form]
  (when-not (and (vector? form) (= 2 (count form))) (reject! :unsupported-scoped-expression path))
  (let [[op payload] form]
    (case op
      :value {:kind :value :value payload}
      :ref (let [{:keys [inline-body fn-id]} (get inline-at [field-id])
                 target (if (keyword? payload) (get name->id payload)
                            (when (and (map? payload) (migration/same-edn? inline-body payload)) fn-id))]
             (if (uuid? target)
               {:kind :ref :fn-id target}
               (reject! :unresolved-scoped-reference path)))
      :project (if shared-source
                 (let [[source-scope [source-field :as source-path]] (:address shared-source)]
                   (when-not (and (= payload (:public-path shared-source))
                                  (= (first scope) (first source-scope))
                                  (= [source-field] source-path) (uuid? source-field))
                     (reject! :unverified-forwarded-source path))
                   {:kind :projection :scope source-scope :path source-path})
                 (do
                   (when-not (and (= payload source-names) (vector? payload)
                                  (= 1 (count payload)) (simple-keyword? (first payload)))
                     (reject! :unverified-forwarded-source path))
                   (assoc (select-keys (input/resolve-address contract scope payload) [:scope :path])
                          :kind :projection)))
      (reject! :unsupported-scoped-expression path))))


(defn- root-link?
  [{:keys [contract scope inherited-scoped-refs verified-initializer] binding-origin :binding-id installed-edge? ::installed-edge?
    installed-contract ::installed-contract :as ctx} state
   {:keys [from name binding-id target-fn-id origin-fn-id source-legacy-slot] :as edge}]
  (let [[owner] scope
        input (if (and installed-contract (not= owner origin-fn-id))
                (installed-contract (::snapshot-id ctx) owner (second from))
                contract)
        slot (:path (input/resolve-address input scope [name]))
        local (get state from)
        inherited (get inherited-scoped-refs binding-id)]
    (and (= from [scope slot]) (if source-legacy-slot
                                 (and (= owner origin-fn-id) (= from (:address verified-initializer))
                                      (= source-legacy-slot (:slot-id verified-initializer))
                                      (= binding-id (get-in verified-initializer [:row :id]) (ids/binding-id origin-fn-id source-legacy-slot))
                                      (= target-fn-id (get-in verified-initializer [:row :ref-fn-id])))
                                 (or (= binding-id (if (and (= owner origin-fn-id) binding-origin) (binding-origin scope slot) (ids/binding-id origin-fn-id (first slot))))
                                     (and installed-edge? (installed-edge? edge))))
         (if (= owner origin-fn-id)
           (and (= binding-id (:binding-id local)) (= {:kind :ref :fn-id target-fn-id} (:expression local)))
           (and (nil? local) (= origin-fn-id (:fn-id inherited)) (= target-fn-id (:ref-fn-id inherited))
                (= slot [(:slot-id inherited)]))))))


(defn- edge-path?
  [owner edges lexical binding-origin installed-edge?]
  (let [uses (mapv :binding-id edges)]
    (every? true?
            (map-indexed
              (fn [index {:keys [from origin-fn-id binding-id target-fn-id source-list-fragment source-list-operand] :as edge}]
                (let [[[root prefix] [slot :as path]] from]
                  (and (= root owner) (= prefix (subvec uses 0 index)) (= path [slot])
                       (every? uuid? [slot origin-fn-id target-fn-id binding-id])
                       (cond
                         source-list-operand (list-signature/source-operand? (get edges (dec index)) edge)
                         source-list-fragment (list-signature/source-link? edge)
                         (:source-legacy-slot edge) (and (or (zero? index) (contains? lexical edge))
                                                         (= binding-id (ids/binding-id origin-fn-id (:source-legacy-slot edge))))
                         :else (or (= binding-id (ids/binding-id origin-fn-id slot))
                                   (and installed-edge? (installed-edge? edge))
                                   (and (zero? index) (= owner origin-fn-id) binding-origin
                                        (= binding-id (binding-origin [owner []] path))))))))
              edges))))


(defn- checked-route
  [{:keys [scope scoped-inputs declaration-records] :as ctx} local-state public-path]
  (let [{:keys [address edges field-owner owner-parents snapshot-id] :as certificate} (get scoped-inputs public-path)
        [owner] scope
        parents (:parent-ids (some #(when (and (= :fn (:kind %)) (= owner (:id %))) %) declaration-records))]
    (when-not (and certificate (uuid? snapshot-id) (= (:public-path certificate) public-path)
                   (seq edges) (= (count public-path) (inc (count edges))) (every? simple-keyword? public-path)
                   (= (pop public-path) (mapv :name edges)) (uuid? field-owner)
                   (= owner-parents parents) (edge-path? owner edges (:verified-lexical-edges ctx) (:binding-id ctx) (::installed-edge? ctx))
                   (root-link? ctx local-state (first edges)))
      (reject! :unverified-scoped-input public-path))
    (let [use-path (mapv :binding-id edges)
          ;; Installed graphs can share a physical slot across unrelated
          ;; callers. Only the trusted snapshot can resolve such a member.
          field-id (if-let [resolve-installed (::installed-contract ctx)]
                     (let [child (:target-fn-id (peek edges))
                           contract (resolve-installed snapshot-id child (second address))]
                       (when-not (= field-owner child) (reject! :scoped-origin-mismatch public-path))
                       (first (:path (input/resolve-address contract [owner use-path] [(peek public-path)]))))
                     (ids/slot-id field-owner (peek public-path)))]
      (when-not (and (uuid? field-id) (every? uuid? use-path) (= address [[owner use-path] [field-id]]))
        (reject! :scoped-origin-mismatch public-path))
      (assoc certificate :owner owner :use-path use-path :field-id field-id))))


(declare parse-default)


(defn- default-anchor?
  [ctx copy-of origin]
  (let [path (:public-path origin)
        certificate (get-in ctx [:scoped-inputs path])
        writer-path (get-in certificate [:configuration :default 1])
        writer (get-in ctx [:scoped-inputs writer-path])]
    (and (uuid? copy-of) (= copy-of (:default-of origin) (:fallback-origin certificate) (get-in writer [:row :id]))
         (every? vector? [path writer-path]) (not= path writer-path)
         (= (:address origin) (:address certificate))
         (rows/default-source? (:row certificate))
         (= "ref" (get-in writer [:row :expression-kind])) (uuid? (get-in writer [:row :ref-fn-id]))
         (= (:configuration certificate) (get-in ctx [:authored-configurations path])))))


(defn- checked-effective-copy?
  [ctx state parsed path copy original certificate]
  (let [{:keys [copy-of shared-source]} certificate
        anchor-path (:public-path shared-source)
        anchor (get-in ctx [:scoped-inputs anchor-path])
        writer-path (get-in anchor [:configuration :default 1])]
    (and (default-anchor? ctx copy-of shared-source) (= 3 (count (set [path anchor-path writer-path])))
         (= (second (:address copy)) (second (:address anchor)))
         (= original (get parsed writer-path)) (= (:address original) (get-in ctx [:scoped-inputs writer-path :address]))
         (= :ref (get-in original [:expression :kind])) (= copy-of (:copy-of copy))
         (= :projection (get-in copy [:expression :kind]))
         (= (:address anchor) ((juxt :scope :path) (:expression copy)))
         (let [[p configured] (parse-default (assoc ctx :parsed-scoped-bindings parsed) state anchor-path (:configuration anchor))]
           (and (= p anchor-path) (= (:address anchor) (:address configured)) (= (:row anchor) (:row configured)))))))


(defn- scoped-list-records
  "Reconstruct an inherited call's list at its original constructor
   address. Only the outer edge moves to the verified use site."
  [{:keys [fn-id name->id] :as ctx} {:keys [scoped-list row]} path form]
  (let [{:keys [target-id field type-names records]} scoped-list
        edge (:id row)
        origin (builder/origin fn-id target-id)
        fragment (merge origin {:explicit-binding? true} (builder/parse-fragment edge form name->id fn-id))
        order #(sort-by (juxt :kind :id) %)]
    (when-not (and (::installed-contract ctx) (= edge (:binding-id origin)) (= (:ref-fn-id row) (:builder-id origin))
                   (= [(migration/derived-id :public-html-field target-id)] (:target-path row))
                   (every? #(= :ref (:kind %)) (:items fragment))
                   (migration/same-edn? form (:form scoped-list)))
      (reject! :scoped-origin-mismatch path))
    (let [generated (lists/retarget-edge (lists/materialize-chain [fragment] field type-names)
                                         fn-id edge target-id (first (:target-path row)))]
      (when-not (migration/same-edn? (order records) (order generated))
        (reject! :scoped-origin-mismatch path))
      (filterv #(not= edge (:id %)) generated))))


(defn- checked-leaf
  [ctx local-state {:keys [installed-donor] :as certificate} path form]
  (cond
    (:callback-argument certificate)
    (let [{:keys [writer local-bindings]} (:callback-input ctx)
          field (:callback-argument certificate)]
      (when-not (and (::installed-contract ctx) (uuid? writer)
                     (= field (migration/derived-id :callback-envelope-field (:fn-id ctx) writer))
                     (some #{(get-in certificate [:row :id])} local-bindings)
                     (not installed-donor) (migration/same-edn? [:project [:$callback-arg]] form))
        (reject! :unverified-forwarded-source path))
      {:scope (:scope ctx) :path [field] :kind :projection})

    (not installed-donor) (read-leaf ctx certificate path form)
    :else
    (let [source (:public-path installed-donor)]
      (when-not (and (::installed-contract ctx) (= source (:source-names certificate))
                     (= :project (first form)) (not= path source))
        (reject! :unverified-forwarded-source path))
      (let [donor (checked-route (assoc-in ctx [:scoped-inputs source] installed-donor) local-state source)]
        (read-leaf ctx (assoc certificate :shared-source donor) path form)))))


(defn- parse-route
  [ctx local-state public-path form]
  (let [{:keys [address row owner use-path field-id copy-of configuration shared-source list-terminal] :as certificate} (checked-route ctx local-state public-path)
        lexical? (true? (:lexical-rename certificate))
        pin? (and (or (= "ref" (:expression-kind row)) (and lexical? (= "projection" (:expression-kind row)))) (= #{:type} (set (keys configuration)))
                  (uuid? (:type-override-fn-id row))
                  (migration/same-edn? configuration (get-in ctx [:authored-configurations public-path])))]
    (when (and configuration (not pin?)) (reject! :unsupported-scoped-expression public-path))
    (let [generated (when (:scoped-list certificate) (scoped-list-records ctx certificate public-path form))
          expression (if generated {:kind :ref :fn-id (:ref-fn-id row)} (checked-leaf ctx local-state certificate public-path form))
          projection? (= :projection (:kind expression))
          id (cond
               (::installed-contract ctx) ((:binding-id ctx) [owner use-path] [field-id])
               list-terminal (do (when-not (and (= {:kind :value :value []} expression) (list-signature/source-terminal? certificate))
                                   (reject! :scoped-origin-mismatch public-path))
                                 (migration/derived-id :scoped-literal-read owner use-path field-id))
               lexical? (ids/binding-id owner field-id)
               shared-source (let [[[source-owner _] [source-field :as source-path]] (:address shared-source)]
                               (when-not (and (or projection? (= :value (:kind expression))) (= owner source-owner) (uuid? source-field)
                                              (= [source-field] source-path) (if (:default-of shared-source)
                                                                               (default-anchor? ctx copy-of shared-source)
                                                                               (= copy-of (ids/binding-id owner source-field))))
                                 (reject! :scoped-origin-mismatch public-path))
                               (migration/derived-id (if projection? :scoped-ref-read :scoped-literal-read)
                                                     owner use-path field-id))
               projection? (migration/derived-id :forwarded-field owner (if (:nested-reader? certificate) use-path (first use-path)) field-id)
               copy-of (do (when-not (and (= :value (:kind expression)) (= copy-of (ids/binding-id owner field-id)))
                             (reject! :scoped-origin-mismatch public-path))
                           (migration/derived-id :scoped-literal-read owner use-path field-id))
               :else (ids/binding-id owner field-id))
          parsed (rows/normalize
                   (merge (select-keys row (cond-> [:org-id] pin? (conj :type-override-fn-id)))
                          {:kind :input-binding :id id :fn-id owner
                           :scope-path use-path :target-path [field-id]}
                          (case (:kind expression)
                            :value {:expression-kind "value" :value-present true :value (:value expression)}
                            :ref {:expression-kind "ref" :value-present false :ref-fn-id (:fn-id expression)}
                            :projection {:expression-kind "projection" :value-present false
                                         :projection-scope-path (second (:scope expression))
                                         :projection-path (:path expression)})))]
      (when-not (migration/same-edn? parsed row)
        (reject! :scoped-origin-mismatch public-path))
      (cond-> {:address address :row parsed :expression expression}
        generated (assoc :scoped-list {:form form} :list-records generated)
        list-terminal (assoc :list-terminal list-terminal)
        copy-of (assoc :copy-of copy-of)
        shared-source (assoc :shared-source shared-source)
        (and (not generated) (= :ref (:kind expression)) (map? (second form))) (assoc :inline-body (second form))
        lexical? (assoc :lexical-rename true :lexical-source-names (:source-names certificate))
        (:named-leaf? certificate) (assoc :named-leaf? true)
        (:inherited-reader-slot certificate) (assoc :inherited-reader-slot (:inherited-reader-slot certificate))
        (and projection? (not shared-source) (not lexical?)) (assoc :source-names (:source-names certificate))))))


(defn parse-bindings
  [ctx state bind]
  (doseq [[target {:keys [public-path] :as donor}] (:installed-donors ctx)]
    (let [expression (get-in state [[(:scope ctx) target] :expression])]
      (when-not (and (::installed-contract ctx) (= :projection (:kind expression))
                     (= ((juxt :scope :path) expression)
                        (:address (checked-route (assoc-in ctx [:scoped-inputs public-path] donor) state public-path))))
        (reject! :unverified-forwarded-source public-path))))
  (doseq [[path {:keys [fallback-origin configuration]}] (:scoped-inputs ctx)
          :when fallback-origin]
    (when-not (= configuration (get-in ctx [:authored-configurations path]))
      (reject! :scoped-origin-mismatch path)))
  (let [parsed (into {} (keep (fn [[path form]]
                                (when (vector? path) [path (parse-route ctx state path form)])))
                     (when (map? bind) bind))
        by-id (into {} (map (juxt (comp :id :row) identity)) (vals parsed))]
    (doseq [[path {:keys [copy-of shared-source]}] (:scoped-inputs ctx) :when copy-of]
      (let [copy (get parsed path)
            original (get by-id copy-of)]
        (when-not (if (:default-of shared-source)
                    (checked-effective-copy? ctx state parsed path copy original {:copy-of copy-of :shared-source shared-source})
                    (and (= copy-of (:copy-of copy))
                         (or (nil? shared-source)
                             (and (= original (get parsed (:public-path shared-source)))
                                  (= (:address original) (:address shared-source))))
                         (case (get-in original [:expression :kind])
                           :ref (and shared-source (= :projection (get-in copy [:expression :kind]))
                                     (= (:address shared-source) ((juxt :scope :path) (:expression copy))))
                           :value (migration/same-edn? (:expression original) (:expression copy))
                           false)))
          (reject! :scoped-origin-mismatch path))))
    parsed))


(defn- parse-default
  [ctx state path spec]
  (let [from (second (:default spec))
        {:keys [address row owner use-path field-id field-owner configuration fallback-origin]} (checked-route ctx state path)
        local? (= 1 (count from))
        resolved (when local? (input/resolve-address (:contract ctx) (:scope ctx) from))
        local-address (when local? ((juxt :scope :path) resolved))
        local-binding (get state local-address)
        local-kind (get-in local-binding [:expression :kind])
        local (when (and local? (#{:ref :value} local-kind)
                         (= fallback-origin (:binding-id local-binding)))
                {:address local-address :row {:id (:binding-id local-binding) :expression-kind (name local-kind)}})
        source (if local? local (checked-route ctx state from))
        parsed (if local? local (get-in ctx [:parsed-scoped-bindings from]))
        [[source-owner source-use] source-path] (:address source)
        expected (rows/normalize
                   (merge (select-keys row [:org-id])
                          {:kind :input-binding :id (if (::installed-contract ctx)
                                                      ((:binding-id ctx) [owner use-path] [field-id])
                                                      (migration/derived-id :default-projection owner use-path field-id))
                           :fn-id owner :scope-path use-path :target-path [field-id]
                           :expression-kind nil :value-present false
                           :projection-scope-path source-use :projection-path source-path}))]
    (when-not (and (= spec configuration) (= owner source-owner) (not= address (:address source))
                   (not (contains? (:parsed-scoped-bindings ctx) path))
                   (= expected row) (= (:address source) (:address parsed))
                   (= fallback-origin (get-in parsed [:row :id]))
                   (= (:row source) (:row parsed))
                   (contains? #{"value" "ref"} (get-in parsed [:row :expression-kind])))
      (reject! :unproved-default-source path))
    [path (assoc spec :row expected :address address :target-path [field-id] :field-owner field-owner)]))


(defn- parse-field-policy
  [ctx state path spec]
  (when-not (contains? (get-in ctx [:scoped-inputs path]) :configuration)
    (reject! :unsupported-field-configuration path))
  (let [{:keys [address row owner use-path field-id field-owner configuration]} (checked-route ctx state path)
        pin (:type-override-fn-id row)
        bound (get-in ctx [:parsed-scoped-bindings path :row])
        id (if (::installed-contract ctx)
             ((:binding-id ctx) [owner use-path] [field-id])
             (ids/binding-id owner field-id))
        expected (cond-> {:kind :input-binding :id id :fn-id owner
                          :scope-path use-path :target-path [field-id] :expression-kind nil :value-present false}
                   (and (:lexical-rename (get-in ctx [:scoped-inputs path])) (= "projection" (:expression-kind bound)))
                   (merge (select-keys bound [:expression-kind :projection-path :projection-scope-path]))
                   (= "ref" (:expression-kind bound)) (assoc :expression-kind "ref" :ref-fn-id (:ref-fn-id bound))
                   (:org-id row) (assoc :org-id (:org-id row))
                   (contains? spec :description) (assoc :description (:description spec))
                   (contains? spec :type) (assoc :type-override-fn-id pin))]
    (when-not (and (migration/same-edn? spec configuration)
                   (or (not (contains? spec :type)) (uuid? pin))
                   (migration/same-edn? expected row))
      (reject! :scoped-origin-mismatch path))
    [path (assoc spec :row expected :address address :target-path [field-id] :field-owner field-owner
                 :legacy-path [(peek path)] :type-override-fn-id pin)]))


(defn parse-annotation
  [ctx state path spec]
  (if (projected-default? spec)
    (parse-default ctx state path spec)
    (parse-field-policy ctx state path spec)))


(defn binding-state
  [local routes]
  (input/merge-bindings local (into {} (map (fn [{:keys [address row expression]}]
                                              [address {:binding-id (:id row) :expression expression}]))
                                    (vals routes))))


(defn emit-bindings
  [local routes id->name]
  (reduce-kv (fn [form path {:keys [expression source-names inline-body shared-source lexical-source-names scoped-list]}]
               (assoc form path (case (:kind expression)
                                  :value [:value (:value expression)]
                                  :ref (or (:form scoped-list) [:ref (or inline-body (get id->name (:fn-id expression)) (reject! :unresolved-scoped-reference path))])
                                  :projection [:project (or (:public-path shared-source) lexical-source-names source-names)])))
             local routes))
