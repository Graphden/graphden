(ns graphden.input.offline-forwarded-inputs
  "Verify archived named inputs whose physical projections are already stored."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]))


(defn- one
  [rows]
  (let [[row & others] rows]
    (when (empty? others) row)))


(defn- shape
  [graph index owner]
  (when-let [{declared :fn-id alias :slot-id :as member}
             (one (for [parent (lookups/inheritance-chain* owner graph)
                        entry (get-in graph [:fn-slots-by-fn parent])
                        :when (get-in graph [:slot-map (:slot-id entry) :source-slot-id])]
                    entry))]
    (let [{field :source-slot-id label :name} (get-in graph [:slot-map alias])
          rows (get-in index [:bindings declared])
          reader (one (filter (fn [row]
                                (and (= "projection" (:expression-kind row))
                                     (= 1 (count (:scope-path row)))
                                     (= [[] [alias] [field]]
                                        ((juxt :projection-scope-path :projection-path :target-path) row))))
                              rows))
          edge (get-in index [:by-id (first (:scope-path reader))])
          caller (get-in graph [:binding-by-fn-slot [declared (first (:target-path edge))]])
          callee (:ref-fn-id edge)]
      (when (and reader (= label (get-in graph [:slot-map field :name]))
                 (= declared (:fn-id edge)) (= [] (:scope-path edge))
                 (= "ref" (:expression-kind edge)) (= [(:id edge) callee] ((juxt :id :ref-fn-id) caller))
                 (not-any? some? (map reader [:required :description :type-override-fn-id :resolver-fn-id :terminal :public-name]))
                 (some #(= field (:slot-id %)) (get-in graph [:fn-slots-by-fn callee])))
        {:declared declared :member (:id member) :alias alias :name (keyword label)
         :field field :scope (:scope-path reader) :callee callee :projection (:id reader)}))))


(defn- read-origin
  [graph owner entries {:keys [field scope callee name]} args]
  (let [{:keys [complete? reads]} (routes/forwarding-origin-index graph owner (surface/translate-arguments entries args))]
    (when complete?
      (some->> reads
               (filter (fn [{:keys [reader]}]
                         (= [callee field scope [] nil name]
                            ((juxt :fn-id :slot-id :uses :callbacks :item-id :name) reader))))
               one :origin))))


(defn- proven-origin?
  [graph index owner {:keys [alias name field] :as proof} analysis]
  (let [names (surface/surface-names owner graph)
        actual (mapv :name (get-in analysis [:public-input :root :fields]))
        entries (surface/surface-entries owner graph)
        end [[owner []] [alias]]
        bound (get-in analysis [:scopes [] :bindings end])
        public (get-in analysis [:public-input :routes [name]])
        markers (zipmap (:names names) (repeatedly #(Object.)))
        old (get-in graph [:binding-by-fn-slot [owner alias]])
        stored (get-in index [:by-id (:id old)])
        unchanged [:id :fn-id :ref-fn-id :value-present :value :type-override-fn-id :resolver-fn-id :required :terminal]
        origin (partial read-origin graph owner entries proof)]
    (and (= (:names names) actual)
         (if old
           (and stored (= [(:id old) (:fn-id old)] ((juxt :binding-id :origin-fn-id) bound))
                (= [[] [alias]] ((juxt :scope-path :target-path) stored))
                (migration/same-edn? (mapv old unchanged) (mapv stored unchanged))
                (every? (fn [args]
                          (= [:writer (:id old) (:fn-id old) alias []]
                             ((juxt :kind :binding-id :fn-id :slot-id :uses) (origin args))))
                        [{} markers (update-vals markers (constantly nil))]))
           (and (= [:input-field true end] ((juxt :kind :whole-bindable? :address) public))
                (= :absent (:kind (origin {})))
                (= :absent (:kind (origin (dissoc markers name))))
                (identical? (markers name) (:value (origin markers)))
                (every? (fn [value]
                          (let [cell (origin {name value})]
                            (and (= [:supplied field] ((juxt :kind :input-key) cell))
                                 (identical? value (:value cell)))))
                        [nil (markers name)]))))))


(defn- checked?
  [graph index owner proof with-original trusted]
  (try
    (let [{:keys [field scope alias callee projection]} proof
          analysis (:analysis (compile/compile-stored (view/collect-frozen owner index) owner trusted))
          from [[owner scope] [field]]
          end [[owner []] [alias]]
          native (get-in analysis [:scopes scope])
          root (get-in native [:signature-source :root-entry :fn-id])]
      (and (contains? trusted root) (= callee (:fn-id native)) (= :checked (:status analysis))
           (not-any? (comp seq :external-captures) (vals (:closures analysis)))
           (= [end] (mapv :source (filter #(= from (:from %)) (:projections analysis))))
           (= projection (get-in native [:bindings from :binding-id]))
           (with-original #(proven-origin? graph index owner proof analysis))))
    (catch clojure.lang.ExceptionInfo error
      (if (contains? #{"input" "compile" "types" "graphden.input.source-env-routes"}
                     (some-> error ex-data :type namespace))
        false
        (throw error)))))


(defn replay
  "Discharge a single archived alias when every version already forwards its
   only native reader to the original named input or the original writer."
  [source plan {:keys [graph latest cuts births]} with-original trusted]
  (let [pending (into #{} (keep (fn [{:keys [code id]}]
                                  (when (and (= :rename-projection-required code) (get births id)) id)))
                      (:exceptions plan))]
    (if (and graph (seq pending))
      (let [resolved (revisions/structured-target-at source plan)
            target (ordinary/index-target (resolved latest) {})
            latest-graph (graph latest)
            candidates (into {} (keep #(when-let [proof (shape latest-graph target %)] [% proof])) pending)
            accepted (reduce (fn [left cut]
                               (let [g (graph cut)
                                     index (if (= latest cut) target (ordinary/index-target (resolved cut) {}))]
                                 (into {}
                                       (filter (fn [[owner proof]]
                                                 (or (< cut (births owner))
                                                     (and (= proof (shape g index owner))
                                                          (checked? g index owner proof with-original trusted)))))
                                       left)))
                             candidates
                             (when (seq candidates) (subseq cuts >= (apply min (map births (keys candidates))))))]
        (if (seq accepted)
          (update plan :exceptions
                  #(filterv (fn [{:keys [code id]}]
                              (not (and (= :rename-projection-required code) (accepted id)))) %))
          plan))
      plan)))
