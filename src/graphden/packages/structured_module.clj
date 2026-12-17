(ns graphden.packages.structured-module
  "Load checksum-pinned V2 declarations against an independently authorized
   installed graph. No package implementation is evaluated here."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.input.format :as format]
    [graphden.input.migration :as migration]
    [graphden.input.module :as module]
    [graphden.input.native-declaration :as native]
    [graphden.input.staged-module :as staged]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.structured-graph-codec :as codec]))


(defn- reject!
  [code]
  (throw (ex-info "Cannot load installed input module" {:type :input/installed-module :code code})))


(defn- checked-composition
  [read-body module-ns {:keys [name parent parents] :as source}]
  (let [id (ids/fn-id module-ns name)
        {expected :definition records :records} (read-body id source)
        expected-parents (or (:parents expected) [(:parent expected)])
        actual (if (contains? source :parent) [parent] parents)
        matches? (fn [base label]
                   (and (keyword? base) (or (= label base) (= label (keyword (clojure.core/name base))))))]
    (when-not (and (= [module-ns name] ((juxt :namespace :name) expected))
                   (not (and (contains? source :parent) (contains? source :parents)))
                   (vector? actual) (= (count actual) (count expected-parents))
                   (every? true? (map matches? expected-parents actual)))
      (reject! :installed-body-mismatch))
    [name {:id id :definition expected :records records}]))


(defn- load-declaration
  [read-body module-ns {:keys [name] :as source}]
  (when-not (and (simple-keyword? name) (not (contains? source :args)))
    (reject! :invalid-installed-declaration))
  (cond
    (or (:parent source) (:parents source))
    (checked-composition read-body module-ns source)
    (some #(contains? source %) [:type :refine :list :union :map :tuple :variant :marker :fn-type])
    (do
      (when (some #(contains? source %) [:input :bind :configure]) (reject! :invalid-installed-declaration))
      [name {:type-declaration source}])
    (native/module? {:input-format 2 :namespace module-ns :fns [source]})
    [name {:native-declaration source}]
    :else (reject! :invalid-installed-declaration)))


(defn reader
  "Build a reader local to an authorized frozen snapshot. Both the byte
   checksum and generated owner IDs come from the trusted installation.
   Named bodies must reproduce the installed unbound and occupied inputs.
   A generated declaration remains private to its module."
  [frozen paths]
  (let [read-body (codec/installed-body-reader frozen paths)]
    (fn [payload {:keys [sha256 generated-ids]}]
      (let [{module-ns :namespace :keys [fns] :as module} (staged/read-pinned-package payload sha256)]
        (format/require-v2! module)
        (when-not (and (string? module-ns) (seq module-ns) (vector? fns) (seq fns)
                       (= (count fns) (count (set (map :name fns))))
                       (vector? generated-ids) (every? uuid? generated-ids)
                       (= (count generated-ids) (count (set generated-ids))))
          (reject! :invalid-installed-module))
        (let [declarations (into {} (map (partial load-declaration read-body module-ns)) fns)
              private-bodies (into {} (map (fn [id] [id (read-body id nil)])) generated-ids)
              generated (update-vals private-bodies :definition)
              records (mapcat :records (concat (vals declarations) (vals private-bodies)))]
          (when-not (every? (fn [{:keys [name] ns-label :namespace}]
                              (and (= ns-label module-ns) (not (contains? declarations name))))
                            (vals generated))
            (reject! :invalid-generated-declaration))
          {:namespace module-ns :declarations (update-vals declarations #(dissoc % :records)) :generated generated
           :bindings (into {} (map (fn [{:keys [id] :as record}]
                                     [id (merge (select-keys (get-in frozen [:bindings id]) [:org-id :author-id :author-label])
                                                (dissoc record :kind))])) records)})))))


(defn- constructor-input
  "The sequence primitive stores no element restriction. Its positional
   constructor needs a concrete list schema for the generated receipt."
  [bind field]
  (if (and (= :sequence (:type field)) (= (ids/primitive-fn-id :sequence) (:type-id field))
           (= :list-builder (get-in bind [(:name field) 0])))
    (assoc field :type [:list :any])
    field))


(defn- derived-context
  [dependencies namespace-id names {module-ns :namespace :keys [name parent input description] :as source}]
  (let [id (ids/fn-id module-ns name)
        base (names parent)
        base-input (get-in dependencies [:fns base :input-type-fn-id])]
    (when-not (and (every? #{:namespace :name :description :parent :input :bind} (keys source))
                   (simple-keyword? name) (keyword? parent) (uuid? base-input)
                   (or (nil? description) (string? description))
                   (not (get-in dependencies [:fns id])))
      (reject! :unsupported-derived-declaration))
    (let [contract (descriptor/resolve-contract dependencies base)
          declared (into {} (map (fn [field] [(:name field) (select-keys field [:type :description :required :default])])) (:fields contract))
          owner (cond-> {:kind :fn :id id :namespace-id namespace-id :name (clojure.core/name name) :parent-ids [base]}
                  description (assoc :description description))
          record (migration/input-type-record owner)
          members (mapv (fn [{:keys [slot-id] :as member}]
                          (let [row (assoc (select-keys member [:slot-id :position :input-default])
                                           :id (ids/fn-slot-id id slot-id))]
                            (assoc (migration/input-membership-record owner row) :kind :fn-slot)))
                        (get-in dependencies [:members base-input]))]
      (when-not (and (migration/same-edn? declared input)
                     (= (count declared) (count (:fields contract)) (count members))
                     (not (get-in dependencies [:fns (:id record)])))
        (reject! :derived-input-mismatch))
      {:fn-id id :scope [id []] :input-type-id (:id record)
       :contract (-> contract (assoc :type-id (:id record))
                     (update :fields #(mapv (partial constructor-input (:bind source)) %)))
       :name->id names :origin-ledger {}
       :list-history (into {} (map (fn [{:keys [slot-id]}] [[slot-id] []])) members)
       :binding-id (fn [scope path]
                     (when-not (= scope [id []]) (reject! :unsupported-derived-scope))
                     (reduce ids/binding-id id path))
       :declaration-records (into [(assoc owner :input-type-fn-id (:id record)) (assoc record :kind :fn)] members)})))


(defn parse-derived
  "Read fresh single-parent compositions against authorized dependencies.
   The caller provides resolved parent and reference names. All local names
   are derived from the module, including forward references. No prior rows
   of this module are required. Type checking is a separate compile step."
  [dependencies names payload {:keys [sha256 namespace-id] expected-ns :namespace}]
  (let [{module-ns :namespace :keys [fns] :as source} (staged/read-pinned-package payload sha256)]
    (format/require-v2! source)
    (when-not (and (string? module-ns) (seq module-ns) (= expected-ns module-ns) (uuid? namespace-id)
                   (every? #{:namespace :input-format :description :fns} (keys source))
                   (vector? fns) (seq fns) (every? (comp simple-keyword? :name) fns))
      (reject! :invalid-derived-module))
    (let [resolved (reduce (fn [result {:keys [name]}]
                             (let [ref (keyword module-ns (clojure.core/name name))]
                               (when (contains? result ref) (reject! :duplicate-derived-name))
                               (assoc result ref (ids/fn-id module-ns name)))) names fns)
          options {:context-for (partial derived-context dependencies namespace-id resolved)}
          parsed (module/parse-module-v2 source options)]
      (when-not (migration/same-edn? source (module/emit-module-v2 parsed options))
        (reject! :derived-source-drift))
      parsed)))
