(ns graphden.input.source-legacy-readers
  "Replay legacy reader dispatch from the package's original rows."
  (:require
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.renames :as renames]
    [graphden.executor.compile.surface :as surface]
    [graphden.executor.registry.core :as registry]
    [graphden.input.persisted-type :as persisted]
    [graphden.input.source-callable-entries :as callable-entries]
    [graphden.input.source-env-routes :as env-routes]
    [graphden.input.source-forward :as forward]
    [graphden.input.source-original-callables :as originals]
    [graphden.input.source-public-domains :as public-domains]
    [graphden.input.source-reader-writers :as writers]
    [graphden.input.source-surface :as shared]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.slot-resolution :as slots]
    [graphden.packages.records.types :as stored-types]
    [graphden.types.core :as types]
    [graphden.types.nominal :as nominal]))


(defn- closure-rows
  [prepared by-id owner]
  (loop [pending [owner] seen #{} result #{}]
    (if-let [id (peek pending)]
      (if (contains? seen id)
        (recur (pop pending) seen result)
        (let [definition (get by-id id)
              rows (parse/parse-prepared-module (assoc prepared :fn-defs [definition]))
              next-ids (into #{} (mapcat (fn [row]
                                           (into (:parent-ids row [])
                                                 (keep row [:ref-fn-id :type-fn-id :type-override-fn-id
                                                            :return-type-fn-id :element-fn-id])))) rows)]
          (recur (into (pop pending) (filter by-id next-ids)) (conj seen id) (into result rows))))
      result)))


(defn- owner-rows
  [prepared owner]
  (let [by-id (into {} (map (juxt :fn-id identity)) (vals (:defs-by-name prepared)))]
    (closure-rows prepared by-id owner)))


(defn- index-rows
  [rows]
  (let [kinds (group-by :kind rows)]
    (lookups/build-lookups {:fns (:fn kinds) :slots (:slot kinds) :fn-slots (:fn-slot kinds)
                            :bindings (:binding kinds) :list-items (:binding-list-item kinds)})))


(defn owner-index
  "Resolve the legacy call graph for one original authored package owner."
  [prepared owner]
  (index-rows (owner-rows prepared owner)))


(defn- owner-provenance
  [prepared owner roots]
  (let [rows (delay (owner-rows prepared owner))
        compiler (delay (index-rows @rows))
        origins (delay (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
                                 registry/*per-org-rich-override* (atom {})]
                         (env-routes/origin-cell-index @compiler owner)))]
    {:origins origins
     :positional-origins (delay (when (vector? (get-in @compiler [:fn-map owner :lambda-params]))
                                  (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
                                            registry/*per-org-rich-override* (atom {})]
                                    (env-routes/origin-cell-index @compiler owner {} {:mode :positional}))))
     :prepared prepared :owner owner :roots roots :rows rows :compiler compiler
     :definition-index (delay (into {} (map (juxt :fn-id identity)) (vals (:defs-by-name prepared))))
     :absent (delay (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
                              registry/*per-org-rich-override* (atom {})]
                      (:readers (env-routes/absent-reader-ownership @compiler owner @origins))))}))


(defn- inherited-reader-declaration
  [graph prepared definitions roots {:keys [fn-id slot-id name]} port base]
  (let [slot (get-in graph [:slot-map slot-id])
        argument (:base-name port)
        field (:slot-id port)
        abi (get-in roots [base :physical-abi :arguments argument])
        [owner & alternatives] (filter (fn [id]
                                         (and (= slot-id (ids/slot-id id name))
                                              (some #(= [(ids/fn-slot-id id slot-id) id slot-id]
                                                        ((juxt :id :fn-id :slot-id) %)) (get-in graph [:fn-slots-by-fn id]))))
                                       (lookups/inheritance-chain* fn-id graph))
        source (get definitions owner)
        pin (get-in source [:args argument])]
    (when (and owner (not= owner fn-id) (empty? alternatives) source (map? pin) (:type pin)
               (= owner (:fn-id source) (ids/fn-id (:namespace source) (:name source))) (= name (:as pin) (:ext-name port))
               (= slot-id (:id slot)) (= (clojure.core/name name) (:name slot))
               (uuid? field) (= base (get-in roots [base :fn-id]))
               (= field (ids/slot-id base argument) (:source-slot-id slot) (:field-id abi))
               (= (:type-id abi) (get-in graph [:slot-map field :type-fn-id]))
               (= (:type-fn-id slot) (stored-types/resolve-type-ref (:type pin) (:name->id prepared))))
      {:type (:type pin) :module-name (:namespace source)})))


(defn original-reader-type
  "The original declared schema on the effective physical input."
  [graph prepared definitions roots {:keys [fn-id slot-id name] :as reader}]
  (let [definition (get definitions fn-id)
        pin (or (get-in definition [:args name])
                (some (fn [[_ value]] (when (and (map? value) (= name (:as value))) value)) (:args definition)))
        native (some #(when (and (= :free (:kind %))
                                 (= slot-id (lookups/effective-reader-slot-id fn-id (:slot-id %) graph))) %)
                     (bindings/collect-bindings fn-id graph))
        root (lookups/root-fn fn-id (:fn-map graph) graph)
        base-source (get definitions (:id root))
        declared (when (and native (not (or (when (map? pin) (:type pin)) (types/primitive? pin))))
                   (inherited-reader-declaration graph prepared definitions roots reader native (:id root)))]
    {:type (or (when (map? pin) (:type pin)) (when (types/primitive? pin) pin) (:type declared)
               ;; The physical FK may erase several different rich domains.
               ;; A supplied ABI capsule cannot narrow an existing source declaration.
               (if base-source
                 (slots/slot-type-of (slots/own-ref base-source (:defs-by-name prepared))
                                     (:base-name native) (:defs-by-name prepared))
                 (or (get-in roots [fn-id :args name])
                     (get-in roots [(:id root) :args (:base-name native)]))))
     :module-name (or (:module-name declared) (:namespace definition) (:namespace-id root))}))


(defn- closed-public-type
  [graph prepared module-name type]
  (let [names (:name->id prepared)
        closed? #(binding [types/*type-aliases-override* (atom {})]
                   (and (types/well-formed? %) (not (types/type-any? types/type-var? %))))]
    (if (closed? type)
      (binding [types/*type-aliases-override* (atom {})] (types/resolve-alias type))
      (let [remaining (volatile! 8192)
            consume! #(when (neg? (vswap! remaining dec))
                        (throw (ex-info "Public type expansion exceeds its budget" {:type :input/source-surface :code :public-input-type-budget})))
            functions (into (into {} (map (fn [[name id]] [id {:id id :name (clojure.core/name name)}])) (ids/primitive-fn-ids))
                            (map (fn [row] [(:id row) (first (persisted/encode-rows [row] names (:namespace-id row)))]))
                            (vals (:fn-map graph)))
            resolve-type #(stored-types/stored-type-ref % {:fn-by-id functions :slot-by-id (:slot-map graph)
                                                           :slots-by-fn (:fn-slots-by-fn graph)})
            encoded (if (keyword? type)
                      [nominal/tag (str (stored-types/resolve-type-ref (parse/normalize-ref type names module-name) names))]
                      (:constraint (first (persisted/encode-rows [{:constraint type}] names module-name))))
            decoded (nominal/decode encoded resolve-type consume!)]
        (when (closed? decoded)
          (binding [types/*type-aliases-override* (atom {})] (types/resolve-alias decoded)))))))


(defn- original-any-writer
  "The stored Any id may also denote an erased rich type. Accept only the
   actual source reader declaration on the original physical writer slot."
  [{:keys [owner prepared roots definition-index]} graph row readers]
  (when (and graph (seq readers) (= owner (:fn-id row)) (nil? (:type-override-fn-id row))
             (nil? (:resolver-fn-id row)) (= row (get-in graph [:binding-by-fn-slot [owner (:slot-id row)]])))
    (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
              registry/*per-org-rich-override* (atom {})]
      (let [slot (:slot-id row)
            physical (get-in graph [:slot-map slot])
            [writer & more] (filter #(= slot (:slot-id %)) (bindings/collect-env-bindings owner graph))
            originals (filter #(= slot (:slot-id %)) readers)]
        (when (and (= :ref (:kind writer)) (= (:ref-fn-id row) (:ref-id writer)) (empty? more)
                   (not (:is-fn writer)) (not (:produces-callable? writer))
                   (= (:id row) (ids/binding-id owner slot)) (= slot (:id physical))
                   (= (:type-fn-id physical) (ids/primitive-fn-id :any))
                   (seq originals) (every? #(= :any (:type (original-reader-type graph prepared @definition-index roots %))) originals))
          {:type :any :slot-id slot :type-id (:type-fn-id physical) :binding-id (:id row)
           :ref-fn-id (:ref-fn-id row) :readers (set originals)
           :physical-readers (into {} (map (juxt identity (partial env-routes/native-reader-slots graph))) readers)})))))


(defn- public-input-names*
  [{:keys [owner roots] :as provenance}]
  (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (:accepted (surface/surface-names owner @(:compiler provenance)))))


(defn public-input-names
  "Original accepted caller names; no candidate names or process registry."
  [prepared owner roots]
  (public-input-names* (owner-provenance prepared owner roots)))


(defn- public-input-receipt*
  [{:keys [prepared owner roots] :as provenance} field]
  (let [graph @(:compiler provenance)
        definitions @(:definition-index provenance)]
    (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
              registry/*per-org-rich-override* (atom {})]
      (when-let [{:keys [readers]} (env-routes/supplied-reader-ownership graph owner field)]
        (let [types (map (fn [{:keys [slot-id] :as reader}]
                           (let [slot (get-in graph [:slot-map slot-id])
                                 {:keys [type module-name]} (original-reader-type graph prepared definitions roots reader)]
                             (when (and type
                                        (= (:type-fn-id slot) (stored-types/resolve-type-ref type (:name->id prepared))))
                               (closed-public-type graph prepared module-name type)))) readers)
              uniform? (and (= 1 (count (set types))) (every? some? types))
              joined (when-not uniform? (public-domains/join graph definitions roots readers))
              readers (into #{} (map #(assoc % :required (boolean (:required (get-in graph [:slot-map (:slot-id %)]))))) readers)]
          (when (and (seq readers) (or uniform? joined))
            (let [type (or (:type joined) (first types))
                  absent @(:absent provenance)
                  omitted-nil? (every? #(contains? absent (dissoc % :required)) readers)
                  nil-default? (and (or (some :required readers) (some :required (vals (:reader-domains joined)))
                                        (some (fn [{:keys [fn-id slot-id]}]
                                                (some #(and (= :free (:kind %)) (:required %)
                                                            (= slot-id (lookups/effective-reader-slot-id fn-id (:slot-id %) graph)))
                                                      (bindings/collect-bindings fn-id graph))) readers))
                                    omitted-nil?
                                    (binding [types/*type-aliases-override* (atom {})] (types/subtype? :null type)))]
              (cond-> {:field field :type type :required false :readers readers :omitted-nil? omitted-nil?}
                joined (merge joined)
                nil-default? (assoc :default nil)))))))))


(defn public-input-receipt
  "Authenticate a free supplied name and every original occurrence receiving
   its cell. Closed declarations are read from the frozen source or native
   ABI, independently of any proposed root input or projection row."
  [prepared owner roots field]
  (public-input-receipt* (owner-provenance prepared owner roots) field))


(defn- writes-captured-slot?
  [graph captured owner writer-id binding-id target]
  (let [row (get-in graph [:binding-by-fn-slot [owner writer-id]])
        [writer & more] (filter #(= writer-id (:slot-id %)) (bindings/collect-env-bindings owner graph))]
    (and (empty? more) (= captured (get-in graph [:slot-map writer-id :source-slot-id]))
         (= binding-id (:id row)) (= owner (:fn-id row)) (= target (:ref-id writer) (:ref-fn-id row))
         (= :ref (:kind writer)) (false? (:is-fn writer)) (false? (:produces-callable? writer))
         (= [writer-id captured]
            (lookups/env-binding-route-ids owner writer (bindings/collect-bindings owner graph)
                                           (lookups/fn-owned-slot-ids owner graph) graph)))))


(defn- captured-aliases
  "Follow only original immutable slot rename FKs to a captured physical reader."
  [graph captured]
  (into {}
        (keep (fn [[id slot]]
                (when-let [reader (loop [at (:source-slot-id slot) seen #{id}]
                                    (when (and (uuid? at) (not (seen at)))
                                      (if (contains? captured at) at
                                          (recur (get-in graph [:slot-map at :source-slot-id]) (conj seen at)))))]
                  (when (= (:name slot) (name (get captured reader)))
                    [id reader]))))
        (:slot-map graph)))


(defn- callback-reader
  [graph owner roots slot target binding-id mode]
  (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [row (some #(get-in graph [:binding-by-fn-slot [% slot]]) (lookups/inheritance-chain* owner graph))
          candidates (case mode
                       :direct (bindings/collect-bindings owner graph)
                       :environment (bindings/collect-env-bindings owner graph)
                       :owner-environment (concat (bindings/collect-bindings owner graph)
                                                  (bindings/collect-env-bindings owner graph)))
          [reader & others] (filter #(= slot (:slot-id %)) candidates)
          compatible? (case mode
                        :direct true
                        :environment (false? (:produces-callable? reader))
                        :owner-environment (and (:env-name reader) (= owner (:fn-id row))
                                                (false? (:produces-callable? reader))))]
      (when (and (= binding-id (:id row)) (= target (:ref-fn-id row) (:ref-id reader))
                 (empty? others) (= :ref (:kind reader)) (true? (:is-fn reader)) compatible?)
        (let [argument (if (= :environment mode) reader row)
              parameters (renames/hof-lambda-params target slot argument owner graph)
              captured (renames/build-hof-translation target parameters graph)
              aliases (captured-aliases graph captured)]
          (cond-> {:parameters (mapv keyword parameters)
                   :positional (renames/hof-lambda-slot-routes target parameters graph)
                   :captured captured}
            (seq aliases) (assoc :captured-aliases aliases)
            (= :environment mode) (assoc :writes-captured-slot? (partial writes-captured-slot? graph))))))))


(defn- callback-readers*
  [{:keys [owner roots] :as provenance}]
  (let [compiler (:compiler provenance)]
    (fn
      ([slot target id] (callback-reader @compiler owner roots slot target id :direct))
      ([slot target id mode]
       (when (= :environment mode) (callback-reader @compiler owner roots slot target id :owner-environment))))))


(defn callback-readers
  "Replay original positional and captured readers for a direct binding or an
   owner-local environment binding. Keep the frozen graph private to its owner."
  [prepared owner roots]
  (callback-readers* (owner-provenance prepared owner roots)))


(defn- env-callback-readers*
  [{:keys [owner roots] :as provenance}]
  (let [compiler (:compiler provenance)]
    (fn [slot target id]
      (callback-reader @compiler owner roots slot target id :environment))))


(defn env-callback-readers
  "Replay the physical callback installed by a legacy environment writer."
  [prepared owner roots]
  (env-callback-readers* (owner-provenance prepared owner roots)))


(defn selected-binding
  "Resolve the legacy writer and physical reader using only these frozen native signatures."
  [graph roots owner]
  (when (seq roots)
    (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
              registry/*per-org-rich-override* (atom {})]
      ((requiring-resolve 'graphden.input.legacy-use/select-binding) graph owner))))


(defn- nullary-capture?
  [compiler roots owner row physical]
  (let [graph @compiler
        field (some-> (get-in graph [:slot-map physical :name]) keyword)
        {:keys [parameters positional captured]}
        (callback-reader graph owner roots (:slot-id row) (:ref-fn-id row) (:id row) :direct)]
    (and (uuid? physical) (simple-keyword? field) (= [] parameters) (= {} positional)
         (= field (get captured physical)))))


(defn- value-edge?
  "Require the original compiler to evaluate the same effective slot and target
   that the source parser recorded. Callable and identity dispatch stay distinct."
  [compiler signatures owner row]
  (binding [registry/*rich-types-override* (atom {:by-id signatures :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [idx @compiler
          matches (filter #(= (:slot-id row) (:slot-id %))
                          (concat (bindings/collect-bindings owner idx)
                                  (bindings/collect-env-bindings owner idx)))
          [reader & more] matches]
      (and reader (empty? more) (= row (get-in idx [:binding-by-fn-slot [owner (:slot-id row)]]))
           (= :ref (:kind reader)) (false? (:is-fn reader)) (= (:ref-fn-id row) (:ref-id reader))))))


(defn incoming-targets
  "Closed-corpus legacy consumers include inherited, resolved and list-item
   uses. A named-only proof is valid only when none references its owner."
  [graph]
  (into (set (keys (:children-by-fn graph)))
        (concat (mapcat (juxt :ref-fn-id :resolver-fn-id) (vals (:binding-by-fn-slot graph)))
                (keep :ref-fn-id (mapcat val (:items-by-binding graph))))))


(defn- reader-ids
  [entries field]
  (into #{} (comp (filter #(= field (:ext-name %))) (map :slot-id)) entries))


(defn public-reader-ids
  "Find every original physical reader written by one named public input."
  [prepared roots owner field]
  (let [graph (owner-index prepared owner)]
    (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
              registry/*per-org-rich-override* (atom {})]
      (let [entries (surface/surface-entries owner graph)
            targets (reader-ids entries field)
            translated (surface/translate-arguments entries {field true})]
        (when (and (seq targets) (= (conj targets field) (set (keys translated)))
                   (= targets (reader-ids (renames/deep-free-ext-entries owner graph) field))
                   (contains? (:accepted (surface/surface-names owner graph)) field)
                   (every? #(and (= field (:ext-name %)) (not (some? (:source-name %))))
                           (filter #(contains? targets (:slot-id %)) entries))
                   (every? (fn [id]
                             (not-any? #(or (= field (:env-name %)) (contains? targets (:slot-id %)))
                                       (bindings/collect-env-bindings id graph)))
                           (keys (:fn-map graph))))
          targets)))))


(defn- env-reader
  [field {:keys [value-present slot-id value ref-fn-id type-override-fn-id]}]
  (if value-present
    {:kind :value :env-name field :slot-id slot-id :value value}
    {:kind :ref :env-name field :slot-id slot-id :ref-id ref-fn-id :type-override-fn-id type-override-fn-id
     :is-fn false :produces-callable? false}))


(defn- unshadowed-env-readers?
  [graph field slots]
  (not-any? (fn [target]
              (let [owned (lookups/fn-owned-slot-ids target graph)
                    native (bindings/collect-bindings target graph)]
                (some (fn [writer]
                        (or (= field (:env-name writer))
                            (some slots (lookups/env-binding-route-ids target writer native owned graph))))
                      (bindings/collect-env-bindings target graph))))
            (keys (:fn-map graph))))


(defn- positional-reader-id
  [graph owner {:keys [projection-slot-id value literal]}]
  (or projection-slot-id
      (when (and (map? value) (:as value) (not literal))
        (get-in graph [:slot-by-fn-name [owner (keyword (:as value))] :id]))))


(defn- unused-writer-routes?
  [graph owner routes]
  (let [targets (into #{owner}
                      (remove nil?)
                      (concat (mapcat (juxt :ref-fn-id :resolver-fn-id) (vals (:binding-by-fn-slot graph)))
                              (keep :ref-fn-id (mapcat val (:items-by-binding graph)))))]
    (every? (fn [target]
              (and (contains? (:fn-map graph) target)
                   (not-any? routes (renames/cache-projection-frees target graph))
                   (not-any? routes
                             (for [{:keys [kind binder-fn-id items]}
                                   (concat (bindings/collect-bindings target graph) (bindings/collect-env-bindings target graph))
                                   :when (= :seq kind)
                                   item items]
                               (positional-reader-id graph (or binder-fn-id target) item)))))
            targets)))


(defn- preserves-writer-reads?
  [graph owner field slot-id routes]
  (or (unshadowed-env-readers? graph field routes)
      ;; A rename can make a native slot UUID part of the write without any
      ;; runtime read using it. Preserve the actual reader and memo keys.
      (and (contains? routes slot-id)
           (unshadowed-env-readers? graph field #{slot-id})
           (unused-writer-routes? graph owner (disj routes slot-id)))))


(defn scoped-reader-witness
  "Verify one legacy environment writer and the readers it shadows. A scalar
   reference is one delayed value shared by those readers. Reject overlapping
   writers that could change the scope of that value or only some reads."
  [prepared owner roots]
  (let [rows (delay (owner-rows prepared owner))
        graph (delay (index-rows @rows))]
    (fn [field {:keys [id slot-id value-present ref-fn-id] :as binding}]
      (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
                registry/*per-org-rich-override* (atom {})]
        (let [original @graph
              [writer & more] (filter #(= field (:env-name %)) (bindings/collect-env-bindings owner original))
              expected (env-reader field binding)]
          (when (and writer (empty? more)
                     (or value-present (uuid? ref-fn-id))
                     (= binding (get-in original [:binding-by-fn-slot [owner slot-id]]))
                     (= expected writer))
            (let [free (index-rows (remove #(= id (:id %)) @rows))
                  installed (reader-ids (renames/deep-free-ext-entries owner free) field)
                  routes (if value-present
                           #{slot-id}
                           (set (lookups/env-binding-route-ids owner writer (bindings/collect-bindings owner original)
                                                               (lookups/fn-owned-slot-ids owner original) original)))]
              (and (= #{slot-id} installed)
                   (preserves-writer-reads? free owner field slot-id routes)))))))))


(defn- value-reader-witness*
  [{:keys [owner roots] :as provenance} legacy-graph]
  (when legacy-graph
    (let [rows (:rows provenance)
          indexed (:compiler provenance)]
      (fn [field {:keys [id slot-id ref-fn-id value-present value] :as binding}]
        (when (and (or (uuid? ref-fn-id) (and (true? value-present) (string? value)))
                   (= binding (get-in legacy-graph [:binding-by-fn-slot [owner slot-id]])))
          (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
                    registry/*per-org-rich-override* (atom {})]
            (let [writer (env-reader field binding)
                  full @indexed]
              (when (and (= binding (get-in full [:binding-by-fn-slot [owner slot-id]]))
                         (= [writer] (filter #(= field (:env-name %)) (bindings/collect-env-bindings owner full))))
                (let [free (index-rows (remove #(= id (:id %)) @rows))
                      entries (renames/deep-free-ext-entries owner free)
                      readers (reader-ids entries field)]
                  (when (and (next readers) (contains? readers slot-id)
                             (not-any? #(or (= field (:source-name %))
                                            (and (readers (:slot-id %)) (not= field (:ext-name %)))) entries)
                             (unshadowed-env-readers? free field readers)
                             (writers/closed-value-writer? legacy-graph owner field writer readers))
                    readers))))))))))


(defn value-reader-witness
  "Read the complete slot set supplied by one closed original value writer."
  [prepared owner roots legacy-graph]
  (value-reader-witness* (owner-provenance prepared owner roots) legacy-graph))


(defn- routed-value-reader-witness*
  [{:keys [owner roots] :as provenance} legacy-graph]
  (when legacy-graph
    (let [compiler (:compiler provenance)]
      (memoize (fn [field {:keys [slot-id ref-fn-id] :as binding}]
                 (when (and (uuid? ref-fn-id) (= binding (get-in legacy-graph [:binding-by-fn-slot [owner slot-id]])))
                   (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
                             registry/*per-org-rich-override* (atom {})]
                     (let [graph @compiler writer (env-reader field binding)]
                       (when (= [writer] (filter #(= field (:env-name %)) (bindings/collect-env-bindings owner graph)))
                         (let [{:keys [readers all-reader-ids]}
                               (try (env-routes/reader-ownership graph owner writer @(:origins provenance))
                                    (catch clojure.lang.ExceptionInfo error
                                      (when-not (#{::env-routes/unsupported :compile/ambiguous-lambda-params} (:type (ex-data error)))
                                        (throw error))
                                      nil))
                               physical (into #{} (map :slot-id) readers)
                               separate (when-not (contains? physical slot-id)
                                          (when (= readers (writers/separate-writer-occurrences legacy-graph owner writer)) readers))]
                           (when (and (seq readers) (every? #(= field (:name %)) readers)
                                      (or separate (writers/closed-routed-writer? legacy-graph owner field writer physical all-reader-ids)))
                             (cond-> {:owner owner :readers physical :overridable #{} :closed-owner? true :routed? true
                                      :callback-readers (reduce (fn [result {:keys [callbacks slot-id]}]
                                                                  (reduce #(update %1 %2 (fnil assoc {}) slot-id field) result callbacks))
                                                                {} readers)}
                               separate (assoc :writer-occurrences separate)))))))))))))


(defn routed-value-reader-witness
  "Authenticate closed env-writer fanout using actual original read keys,
   including captured callback inputs and callable-producing value refs."
  [prepared owner roots legacy-graph]
  (routed-value-reader-witness* (owner-provenance prepared owner roots) legacy-graph))


(defn restored-owner-input
  "Match a caller-supplied initializer input separately from the downstream
   callback readers of that initializer. They may share a stored slot UUID."
  [graph owner roots field {:keys [slot-id ref-fn-id] :as row}]
  (when (and graph (uuid? ref-fn-id) (= row (get-in graph [:binding-by-fn-slot [owner slot-id]]))
             (= [field] (mapv keyword (get-in graph [:fn-map owner :lambda-params])))
             (empty? (get-in graph [:children-by-fn owner])))
    (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
              registry/*per-org-rich-override* (atom {})]
      (let [writer (env-reader field row)
            writers (bindings/collect-env-bindings owner graph)]
        (when (= [writer] writers)
          (let [target {:fn-id ref-fn-id :name field :slot-id slot-id}
                producer (surface/surface-entries ref-fn-id graph)
                readers (fn [f argument]
                          (try (:readers (f graph owner argument))
                               (catch clojure.lang.ExceptionInfo error
                                 (when-not (#{::env-routes/unsupported :compile/ambiguous-lambda-params} (:type (ex-data error)))
                                   (throw error)))))
                aliases (into #{} (comp (filter #(= slot-id (:slot-id %))) (mapcat (juxt :ext-name :source-name))
                                        (filter (:accepted (surface/surface-names owner graph)))) (surface/surface-entries owner graph))
                supplied (readers env-routes/supplied-reader-ownership field)
                current (readers env-routes/reader-ownership writer)]
            (when (and (= #{field} aliases) (= #{(assoc target :callbacks [])} (set (map #(select-keys % [:fn-id :name :slot-id :callbacks]) supplied))) (seq current)
                       (= #{target} (set (map #(select-keys % [:fn-id :name :slot-id]) current)))
                       (every? (comp seq :callbacks) current)
                       (= #{field} (:accepted (surface/surface-names ref-fn-id graph)))
                       (= #{slot-id} (set (map :slot-id producer))))
              {:owner owner :readers #{slot-id} :overridable #{} :closed-owner? true :restored? true
               :callback-readers (reduce (fn [m {:keys [callbacks]}]
                                           (reduce #(update %1 %2 (fnil assoc {}) slot-id field) m callbacks))
                                         {} current)})))))))


(defn restored-public-input
  "Prove the public caller cell and its initializer separately from every
   value-reader cell supplied by the selected original environment writer."
  [prepared graph owner roots field {:keys [slot-id ref-fn-id] :as row}]
  (when (and graph (uuid? ref-fn-id) (= row (get-in graph [:binding-by-fn-slot [owner slot-id]]))
             (empty? (get-in graph [:children-by-fn owner])))
    (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
              registry/*per-org-rich-override* (atom {})]
      (let [writer (env-reader field row)
            target {:fn-id ref-fn-id :name field :slot-id slot-id :callbacks []}
            supplied (:readers (env-routes/supplied-reader-ownership graph owner field))
            current (:readers (env-routes/reader-ownership graph owner writer))
            public (public-input-receipt prepared owner roots field)
            producer (surface/surface-entries ref-fn-id graph)
            physical (set (map #(select-keys % [:fn-id :name :slot-id :callbacks]) current))]
        (when (and (= [writer] (bindings/collect-env-bindings owner graph))
                   (= #{(assoc target :uses [(:id row)])} supplied)
                   (= (set (map #(dissoc % :required) (:readers public))) supplied)
                   (= #{target} physical) (seq current) (every? (comp seq :uses) current)
                   (not-any? #(= [(:id row)] (:uses %)) current)
                   (= #{field} (:accepted (surface/surface-names ref-fn-id graph)))
                   (= #{slot-id} (set (map :slot-id producer))))
          {:owner owner :readers #{slot-id} :overridable #{} :closed-owner? true :restored? true :callback-readers {}
           :public-identity {:field field :type (:type public) :required false
                             :binding-id (:id row) :target-fn-id ref-fn-id :supplied supplied :current current
                             :lambda-params (when-let [params (get-in graph [:fn-map owner :lambda-params])] (mapv keyword params))}})))))


(defn with-routed-callback-readers
  "Extend only an existing exact legacy callback witness with the physical
   reads independently observed in this writer's original callback frame."
  [snapshot {writer-owner :owner readers-by-edge :callback-readers}]
  (update snapshot :source-callback-readers
          (fn [reader]
            (when reader
              (fn [slot target id & mode]
                (when-let [witness (apply reader slot target id mode)]
                  (let [matches (for [[[owner field fn-id binding] captured] readers-by-edge
                                      :when (and (= owner writer-owner) (= [slot target id] [field fn-id binding]))]
                                  captured)]
                    (when (<= (count matches) 1)
                      (update witness :captured merge (first matches))))))))))


(defn- locally-shadowed-reader-routes?
  "The old compiler writes local environment routes before any free native
   argument reads them. Check the evaluated reference and list-item frames
   separately, because their initializers may restore the caller's cells."
  [graph owner routes]
  (loop [pending [owner] seen #{}]
    (if-let [id (peek pending)]
      (if (seen id)
        (recur (pop pending) seen)
        (let [native (bindings/collect-bindings id graph)
              env (bindings/collect-env-bindings id graph)
              arguments (concat native env)
              owned (lookups/fn-owned-slot-ids id graph)
              reads (into #{} (comp (filter #(= :free (:kind %)))
                                    (map #(lookups/effective-reader-slot-id id (:slot-id %) graph))
                                    (filter routes))
                          native)
              writes (into #{} (mapcat #(lookups/env-binding-route-ids id % native owned graph)) env)
              positional (for [{:keys [kind binder-fn-id items]} arguments
                               :when (= :seq kind)
                               item items]
                           (positional-reader-id graph (or binder-fn-id id) item))
              targets (reduce (fn [result {:keys [kind ref-id items]}]
                                (case kind
                                  :ref (conj result ref-id)
                                  :seq (into result (keep :ref-fn-id) items)
                                  result))
                              #{} arguments)]
          (when (and (contains? (:fn-map graph) id) (every? writes reads)
                     (every? uuid? targets)
                     (not-any? routes positional)
                     (not-any? #(= :resolved-value (:kind %)) arguments))
            (recur (into (pop pending) targets) (conj seen id)))))
      true)))


(defn independent-owner-inputs?
  "Check the environment passed to an original scalar initializer. Its
   public inputs must receive the same caller UUIDs, including explicit nil.
   Sibling writes and aliases must not supply any of its cache/read keys."
  [graph owner field {:keys [slot-id ref-fn-id] :as binding}]
  (when graph
    (let [source (surface/surface-entries ref-fn-id graph)
          caller (surface/surface-entries owner graph)
          source-names (:accepted (surface/surface-names ref-fn-id graph))
          caller-names (:accepted (surface/surface-names owner graph))
          reads (set (renames/cache-projection-frees ref-fn-id graph))
          native (bindings/collect-bindings owner graph)
          owned (lookups/fn-owned-slot-ids owner graph)
          writers (bindings/collect-env-bindings owner graph)
          writer (env-reader field binding)
          sibling-writes (mapcat (fn [sibling]
                                   (cons (:env-name sibling)
                                         (lookups/env-binding-route-ids owner sibling native owned graph)))
                                 (remove #{writer} writers))]
      (and (uuid? ref-fn-id)
           (= binding (get-in graph [:binding-by-fn-slot [owner slot-id]]))
           (= [writer] (filter #(= field (:env-name %)) writers))
           (empty? (renames/build-ref-renames ref-fn-id owner graph))
           (empty? (renames/compute-rename-aliases owner graph))
           (not-any? reads sibling-writes)
           (seq source-names) (every? caller-names source-names)
           (every? (set caller) source)))))


(defn- returned-lookup-reader?
  [graph field slot-id {:keys [from origin-fn-id binding-id target-fn-id returned-callable-edge]}]
  (let [reader-id (first (second from))
        row (get-in graph [:binding-by-fn-slot [origin-fn-id reader-id]])
        producer (get-in graph [:fn-map target-fn-id])
        alias-slot (get-in graph [:slot-map slot-id])
        native (ids/fn-id "core.collections" :get)]
    (and returned-callable-edge (= :callable-producer (:mode returned-callable-edge))
         (uuid? binding-id) (= target-fn-id (:target-fn-id returned-callable-edge) (:ref-fn-id row))
         (= binding-id (:binding-id returned-callable-edge) (:id row))
         (= from (:from returned-callable-edge)) (= origin-fn-id (:fn-id row))
         (= [native] (:parent-ids producer)) (uuid? (:return-type-fn-id producer))
         (= (:return-type-fn-id producer) (:type-override-fn-id row))
         (= slot-id (ids/slot-id target-fn-id field) (:id alias-slot))
         (= (name field) (:name alias-slot)) (= (ids/slot-id native :coll) (:source-slot-id alias-slot)))))


(defn- value-reader-policy-witness*
  [{:keys [owner roots] :as provenance} legacy-graph include-closed?]
  (when legacy-graph
    (let [rows (:rows provenance)
          indexed (:compiler provenance)]
      (fn [field {:keys [id slot-id ref-fn-id] :as binding} & [edge]]
        (when (and (or (uuid? ref-fn-id) (and (true? (:value-present binding)) (string? (:value binding))))
                   (= binding (get-in legacy-graph [:binding-by-fn-slot [owner slot-id]])))
          (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
                    registry/*per-org-rich-override* (atom {})]
            (let [full @indexed
                  writer (env-reader field binding)
                  native (bindings/collect-bindings owner full)]
              (when (and (= binding (get-in full [:binding-by-fn-slot [owner slot-id]]))
                         (= [writer] (filter #(= field (:env-name %)) (bindings/collect-env-bindings owner full))))
                (let [free (index-rows (remove #(= id (:id %)) @rows))
                      entries (renames/deep-free-ext-entries owner free)
                      returned? (and edge (returned-lookup-reader? full field slot-id edge))
                      readers (cond-> (reader-ids entries field) returned? (conj slot-id))
                      written (set (lookups/env-binding-route-ids owner writer native (lookups/fn-owned-slot-ids owner full) full))
                      overridable (into #{} (remove written) readers)
                      aliases (into #{} (remove readers) written)
                      public (surface/surface-entries owner full)
                      translated (surface/translate-arguments public {field true})]
                  (when (and (or (nil? edge) returned?) (or include-closed? (seq overridable)) (readers slot-id) (written slot-id)
                             (= overridable (reader-ids public field) (disj (set (keys translated)) field))
                             (not-any? #(or (= field (:source-name %))
                                            (and (readers (:slot-id %)) (not= field (:ext-name %)))) entries)
                             (unshadowed-env-readers? free field readers)
                             (or (empty? aliases)
                                 (and (locally-shadowed-reader-routes? free owner aliases)
                                      (or (nil? ref-fn-id) (locally-shadowed-reader-routes? full ref-fn-id aliases))))
                             (or (nil? ref-fn-id) (not-any? (conj readers field) (renames/cache-projection-frees ref-fn-id full))))
                    (cond-> {:readers readers :overridable overridable}
                      (and include-closed? (= #{slot-id} readers) (empty? overridable)
                           (writers/closed-value-writer? legacy-graph owner field writer readers))
                      (assoc :closed-owner? true))))))))))))


(defn value-reader-policy-witness
  "Identify readers that take a text literal or computed initializer when
   the caller supplies no value at their physical UUID."
  [prepared owner roots legacy-graph include-closed?]
  (value-reader-policy-witness* (owner-provenance prepared owner roots) legacy-graph include-closed?))


(defn overridable-value-reader-witness
  [prepared owner roots legacy-graph]
  (value-reader-policy-witness prepared owner roots legacy-graph false))


(defn captured-input-witness
  "Verify the exact environment slot used by a root callback. Other bindings
   may share a native source slot while addressing distinct renamed readers."
  [prepared owner roots]
  (let [rows (delay (owner-rows prepared owner))
        graph (delay (index-rows @rows))]
    (fn [field {:keys [id slot-id value-present ref-fn-id type-override-fn-id] :as row}
         {:keys [from binding-id target-fn-id captured-input]}]
      (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
                registry/*per-org-rich-override* (atom {})]
        (let [original @graph
              [native-field] (second from)
              callback (when (and (= [owner []] (first from)) (uuid? native-field))
                         (callback-reader original owner roots native-field target-fn-id binding-id :direct))
              writers (filterv #(= field (:env-name %)) (bindings/collect-env-bindings owner original))]
          (and (= [slot-id] (second captured-input)) (= field (get (:captured callback) slot-id))
               (uuid? slot-id) (= id (ids/binding-id owner slot-id))
               (= row (get-in original [:binding-by-fn-slot [owner slot-id]]))
               (not-any? some? [type-override-fn-id (:resolver-fn-id row) (:required row) (:description row)])
               (false? value-present)
               (if ref-fn-id
                 (and (= [(env-reader field row)] writers)
                      (unshadowed-env-readers? (index-rows (remove #(= id (:id %)) @rows)) field #{slot-id}))
                 (and (empty? writers) (unshadowed-env-readers? original field #{slot-id})))))))))


(defn- shared-reader-uses
  [compiler roots owner proofs]
  (let [{:keys [source-address target-field-id source-path]} (first proofs)
        field (peek source-path)
        index @compiler
        rows (into {} (map (juxt :id identity)) (vals (:binding-by-fn-slot index)))
        source-slot (get-in index [:slot-map (first (second source-address))])
        traverses? (fn [proof]
                     (let [[[root uses] fields] (:target-address proof)
                           target (reduce (fn [from binding-id]
                                            (let [row (get rows binding-id)]
                                              (if (and (= from (:fn-id row)) (uuid? (:ref-fn-id row))
                                                       (value-edge? compiler roots from row))
                                                (:ref-fn-id row)
                                                (reduced nil))))
                                          owner uses)]
                       (and target (= root owner) (= fields [target-field-id]) (seq uses)
                            (= #{target-field-id} (reader-ids (surface/surface-entries target index) field)))))]
    (when (and (> (count proofs) 1) (every? :multiple-readers? proofs)
               (= source-address [[owner []] [(ids/slot-id owner field)]])
               (= target-field-id (:source-slot-id source-slot))
               (every? #(= target-field-id (:target-field-id %)) proofs))
      (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
                registry/*per-org-rich-override* (atom {})]
        (when (and (= #{target-field-id} (reader-ids (surface/surface-entries owner index) field)
                      (reader-ids (renames/deep-free-ext-entries owner index) field))
                   (not-any? (fn [id] (some #(= field (:env-name %)) (bindings/collect-env-bindings id index))) (keys (:fn-map index)))
                   (every? traverses? proofs))
          (into {} (map #(vector (:target-address %) source-address)) proofs))))))


(defn shared-forwarded-readers
  "Authenticate each source path against the V1 value edges, its public UUID and
   every lexical writer before treating separate free addresses as one input in the migration baseline."
  [prepared owner proofs]
  (when-let [reader (::shared-reader-uses prepared)]
    (into {} (mapcat #(reader owner %)) (vals (group-by :source-address proofs)))))


(defn- named-leaf-readers
  [graph incoming compiler roots owner field slot]
  (when (and (= slot (get-in graph [:slot-map (:id slot)]))
             (or (not (contains? @incoming owner))
                 (let [children (get-in graph [:children-by-fn owner])]
                   (and (::writers/incoming graph) (seq children)
                        (every? #(let [row (get-in graph [:binding-by-fn-slot [% (:id slot)]])]
                                   (or (uuid? (:ref-fn-id row)) (true? (:value-present row)))) children)))))
    (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
              registry/*per-org-rich-override* (atom {})]
      (let [closure @compiler
            public (surface/surface-entries owner closure)
            targets (reader-ids public field)]
        (when (and (> (count targets) 1) (contains? targets (:source-slot-id slot)) (every? uuid? targets)
                   (contains? (set (:names (surface/surface-names owner closure))) field)
                   (= targets (reader-ids (renames/deep-free-ext-entries owner closure) field))
                   (every? (fn [{:keys [slot-id ext-name source-name]}]
                             (or (not (contains? targets slot-id))
                                 (and (= field ext-name) (or (nil? source-name) (= field source-name)))))
                           public)
                   ;; An inner env write can intercept only some UUIDs even if
                   ;; the outermost named invocation populated all of them.
                   (not-any? #(seq (bindings/collect-env-bindings % closure)) (keys (:fn-map closure))))
          (cond
            (not (contains? @incoming owner)) {:targets targets}
            (and (::writers/incoming graph) (writers/inherited-writer? graph (::writers/incoming graph) roots owner field slot targets))
            {:targets targets :inherited-reader-slot (:source-slot-id slot)}))))))


(defn- private-callback
  [index roots graph [scope]]
  (let [[owner path] scope
        [edge & more] (filter (fn [{[root prefix] :to :keys [mode]}]
                                (and (= :graph-callable mode) (= owner root)
                                     (<= (count prefix) (count path))
                                     (= prefix (subvec path 0 (count prefix)))))
                              (:dependencies graph))
        {:keys [from target-fn-id binding-id]} edge
        binding (get-in graph [:public-input :bindings from])
        current (get-in graph [:closures from])]
    (when (and edge (empty? more) (= binding-id (:binding-id binding)))
      (let [original (callback-reader index (:origin-fn-id binding) roots
                                      (first (second from)) target-fn-id binding-id :direct)
            positions (set (map (fn [{[_ [field]] :target :keys [parameter]}] [field parameter]) (:call-sites current)))]
        (when (and original (= 1 (count (:parameters current)))
                   (= (:parameters original) (:parameters current))
                   (= (set (:positional original)) positions)
                   (every? (comp empty? :value-path) (:call-sites current)))
          [current original])))))


(defn- independent-callback-reader?
  [compiler roots graph [scope [field] :as address]]
  (let [index @compiler
        node (get-in graph [:scopes (second scope)])
        {:keys [binding-id origin-fn-id expression reference]} (get-in node [:bindings address])
        raw (get-in index [:binding-by-fn-slot [origin-fn-id field]])]
    (and (uuid? field) (= [field] (second address))
         (= origin-fn-id (:fn-id node) (:fn-id raw)) (= binding-id (:id raw))
         (not-any? #(= address (:address %)) (vals (get-in graph [:public-input :routes])))
         (when-let [[current original] (private-callback index roots graph address)]
           (case (:kind expression)
             :ref (and (= :value (:mode reference))
                       (= (:ref-fn-id raw) (:fn-id expression))
                       (value-edge? compiler roots origin-fn-id raw))
             :projection
             (let [{source-scope :scope [alias-id :as path] :path} expression
                   source [scope path]
                   uses (filter #(= source (:target %)) (:call-sites current))
                   [parameter] (:parameters original)]
               (and (= scope source-scope) (= [alias-id] path)
                    (= alias-id (ids/slot-id origin-fn-id parameter))
                    (= field (get-in index [:slot-map alias-id :source-slot-id]))
                    (= binding-id (ids/binding-id origin-fn-id field))
                    (= :projection (:mode reference)) (= source (:source reference))
                    (= [parameter] (mapv :parameter uses))
                    (= parameter (get-in original [:positional alias-id]))))
             false)))))


(defn independent-reader-witness
  "Return the original compiler witness for callback readers closed over their own parameters."
  [prepared]
  (::independent-callback-reader? prepared))


(defn prepare
  "Keep the legacy compiler's registry reads inside this trusted source replay.
   The compiler index is lazy and private to this exact forwarding baseline."
  ([prepared owner roots] (prepare prepared owner roots nil nil))
  ([prepared owner roots graph incoming]
   (if (seq roots)
     (let [compiler (delay (index-rows (owner-rows prepared owner)))
           incoming (or incoming (delay (incoming-targets graph)))]
       (cond-> (assoc prepared ::frozen-roots roots ::shared-reader-uses (partial shared-reader-uses compiler roots)
                      ::forward/value-edge? (partial value-edge? compiler roots)
                      ::forward/captured-reader? (partial nullary-capture? compiler roots)
                      ::independent-callback-reader? (partial independent-callback-reader? compiler roots))
         graph (assoc ::forward/named-leaf-readers (partial named-leaf-readers graph incoming compiler roots))))
     prepared)))


(defn check-shared-input!
  "Authenticate the two free V1 readers, their types and all compiler writes
   reachable from this owner before introducing explicit forwarding fields."
  [prepared owner source]
  (let [graph (owner-index prepared owner)
        roots (::frozen-roots prepared)]
    (when-not (and (= shared/uri-reader owner) (seq roots)
                   (not-any? #(contains? (:args source) (first %)) shared/fields))
      (throw (ex-info "Missing original public input" {:type :input/source-surface :code :unproved-shared-input})))
    (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
              registry/*per-org-rich-override* (atom {})]
      (let [public (surface/surface-entries owner graph)
            frees (renames/deep-free-ext-entries owner graph)]
        (doseq [[field module reader type-module type required] shared/fields
                :let [id (ids/slot-id (ids/fn-id module reader) field)
                      expected {:id id :name (name field) :type-fn-id (ids/fn-id type-module type) :required required}
                      entries #(filterv (fn [entry] (= field (:ext-name entry))) %)]]
          (when-not (and (= expected (select-keys (get-in graph [:slot-map id]) (keys expected)))
                         (= [id] (mapv :slot-id (entries public)) (mapv :slot-id (entries frees)))
                         (every?
                           (fn [callee]
                             (and (not-any? #(or (= field (:env-name %)) (= id (:slot-id %)))
                                            (bindings/collect-env-bindings callee graph))
                                  (every? #(or (not= :free (:kind %)) (= id (lookups/effective-reader-slot-id callee (:slot-id %) graph)))
                                          (entries (bindings/collect-bindings callee graph)))
                                  (every? (fn [{:keys [ref-id]}]
                                            (let [changes (when ref-id (renames/build-ref-renames ref-id callee graph))]
                                              (not-any? #{field} (concat (keys changes) (vals changes)))))
                                          (bindings/collect-bindings callee graph))))
                           (keys (:fn-map graph))))
            (throw (ex-info "Ambiguous original public input" {:type :input/source-surface :code :unproved-shared-input}))))))))


(defn- captured-default-witness*
  [{:keys [owner roots] :as provenance}]
  (let [original (:compiler provenance)]
    (fn [binding field outer-slot caller edge]
      (let [graph @original
            slot (:slot-id binding)
            writer (filterv #(= field (:env-name %)) (bindings/collect-env-bindings owner graph))
            stored (get-in graph [:binding-by-fn-slot [owner slot]])
            parents (get-in graph [:fn-map owner :parent-ids])
            required (into #{} (comp (mapcat #(renames/deep-free-ext-entries % graph))
                                     (filter #(= field (:ext-name %))) (map :slot-id)) parents)
            callable-slot (ids/slot-id (ids/fn-id "core.hof" :map) :func)
            abi (callback-reader graph caller roots callable-slot (:target-fn-id edge) (:binding-id edge) :direct)
            captured (:captured abi)
            [reader] (keys captured)]
        (when (and (= binding stored) (= (:id binding) (ids/binding-id owner slot))
                   (= 1 (count writer)) (= :ref (:kind (first writer)))
                   (= slot (:slot-id (first writer))) (uuid? (:ref-fn-id binding))
                   (= (:ref-fn-id binding) (:ref-id (first writer)))
                   (= required (set [slot outer-slot])) (= 1 (count parents)) (not= slot outer-slot)
                   (= #{field outer-slot} (set (keys (surface/translate-arguments (surface/surface-entries owner graph) {field true}))))
                   (= {reader field} captured) (uuid? reader) (= 1 (count (:parameters abi)))
                   (= (set (:parameters abi)) (set (vals (:positional abi))))
                   (= [callable-slot] (second (:from edge))))
          (let [written (set (lookups/env-binding-route-ids owner (first writer) (bindings/collect-bindings owner graph)
                                                            (lookups/fn-owned-slot-ids owner graph) graph))]
            (when (and (written slot) (not (written reader)) (not (written outer-slot)) (not= reader outer-slot))
              {:physical reader :positional (:positional abi) :parameters (:parameters abi)})))))))


(defn captured-default-witness
  "Identify a captured map input whose physical UUID overrides the same
   original environment writer that supplies a separately overridable collection."
  [prepared owner roots]
  (captured-default-witness* (owner-provenance prepared owner roots)))


(defn owner-witnesses
  "Share only original rows, graph and omission dispatch within this frozen
   owner proof. Every invocation creates a new private provenance bundle."
  [prepared owner roots legacy-graph]
  (let [bundle (owner-provenance prepared owner roots)
        local (memoize (fn [id] (if (= id owner) bundle (owner-provenance prepared id roots))))]
    {:source-original-callable-contract (originals/witness prepared (:compiler bundle) roots)
     :source-original-operand-roots roots
     :source-callable-entry-coverage (delay (callable-entries/callable-entry-coverage (assoc prepared ::frozen-roots roots) owner legacy-graph))
     :source-any-value-carrier (memoize (partial original-any-writer bundle legacy-graph))
     :source-named-allocation-profiles
     (delay (when legacy-graph
              (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
                        registry/*per-org-rich-override* (atom {})]
                (env-routes/named-allocation-profiles legacy-graph owner
                                                      (callable-entries/named-value-frames (assoc prepared ::frozen-roots roots) owner legacy-graph)))))
     :source-allocation-read
     (memoize (fn [row reader]
                (when legacy-graph
                  (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
                            registry/*per-org-rich-override* (atom {})]
                    (env-routes/original-allocation-read legacy-graph owner row reader {})))))
     :source-callable-allocations
     (delay (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
                      registry/*per-org-rich-override* (atom {})]
              (let [graph (or legacy-graph @(:compiler bundle))]
                (into {} (keep (fn [{:keys [kind ref-id is-fn produces-callable? slot-id]}]
                                 (let [row (get-in graph [:binding-by-fn-slot [owner slot-id]])]
                                   (when (and (= :ref kind) is-fn (not produces-callable?) (uuid? ref-id)
                                              (= ref-id (:ref-fn-id row)) (= owner (:fn-id row)))
                                     [(:id row) row]))))
                      (bindings/collect-env-bindings owner graph)))))
     :source-origin-cells (:origins bundle)
     :source-positional-origin-cells (:positional-origins bundle)
     :source-callback-readers (callback-readers* bundle)
     :source-env-callback-readers (env-callback-readers* bundle)
     :source-value-readers (value-reader-witness* bundle legacy-graph)
     :source-overridable-value-readers (value-reader-policy-witness* bundle legacy-graph false)
     :source-owner-value-readers (value-reader-policy-witness* bundle legacy-graph true)
     :source-literal-override?
     (fn [field slot row]
       (when (and legacy-graph (= row (get-in legacy-graph [:binding-by-fn-slot [owner (:slot-id row)]])))
         (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
                   registry/*per-org-rich-override* (atom {})]
           (let [graph @(:compiler bundle)
                 entries (surface/surface-entries owner graph)]
             (and (= row (get-in graph [:binding-by-fn-slot [owner (:slot-id row)]]))
                  (= #{slot} (reader-ids entries field))
                  (= {field true slot true} (surface/translate-arguments entries {field true})))))))
     :source-public-input-names (delay (public-input-names* bundle))
     :source-public-input-readers (memoize (partial public-input-receipt* bundle))
     :source-local-public-input-readers (memoize (fn [id field] (public-input-receipt* (local id) field)))
     :source-routed-value-readers (routed-value-reader-witness* bundle legacy-graph)
     :source-captured-default-witness (captured-default-witness* bundle)}))
