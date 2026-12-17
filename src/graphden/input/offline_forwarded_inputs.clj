(ns graphden.input.offline-forwarded-inputs
  "Verify archived named inputs whose physical projections are already stored."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.migration :as migration]
    [graphden.input.offline-forwarded-defaults :as defaults]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]))


(defn- aliases
  [graph index owner]
  (let [lineage (lookups/inheritance-chain* owner graph)
        paths (into #{} (keep (fn [{:keys [expression-kind projection-scope-path projection-path]}]
                                (when (and (= "projection" expression-kind) (= [] projection-scope-path))
                                  projection-path)))
                    (mapcat (:bindings index) lineage))
        ports (for [parent lineage
                    {:keys [slot-id]} (get-in graph [:fn-slots-by-fn parent])
                    :let [{:keys [name source-slot-id]} (get-in graph [:slot-map slot-id])
                          copy (defaults/optional-field-id slot-id)
                          current (if (get-in index [:fields copy]) copy slot-id)]
                    :when source-slot-id]
                [slot-id current (keyword name)])]
    (when (and (seq ports) (= (count ports) (count (set (map peek ports))))
               (every? #(paths [(second %)]) ports))
      (vec (sort-by first ports)))))


(defn- supplied
  [marker origin]
  (and (= :supplied (:kind origin)) (identical? marker (:value origin))))


(defn- readers
  [trace origin?]
  (when (:complete? trace)
    (into #{} (keep (fn [{:keys [reader origin]}] (when (origin? origin) reader))) (:reads trace))))


(defn- supplied-sites
  [trace marker]
  (when (:complete? trace)
    (into #{} (keep (fn [{:keys [reader origin]}]
                      (when (supplied marker origin) [reader (:input-key origin)])))
          (:reads trace))))


(defn- archived-reads
  [trace markers input-alias name original]
  (if original
    (let [accepts? #(= [:writer (:id original) (:fn-id original) input-alias []]
                       ((juxt :kind :binding-id :fn-id :slot-id :uses) %))
          omitted (readers (trace {}) accepts?)]
      (when (and (seq omitted)
                 (= omitted (readers (trace markers) accepts?)
                    (readers (trace (update-vals markers (constantly nil))) accepts?)))
        omitted))
    (when-let [marker (markers name)]
      ;; V1 can translate one name to several distinct physical input keys.
      ;; Check each reader with its own key, including an explicit nil.
      (let [selected (supplied-sites (trace markers) marker)
            absent (readers (trace {}) #(= :absent (:kind %)))
            nil-sites (supplied-sites (trace (update-vals markers (constantly nil))) nil)]
        (when (and (seq selected) absent nil-sites
                   (= selected (supplied-sites (trace {name marker}) marker)
                      (supplied-sites (trace {name nil}) nil))
                   (every? nil-sites selected) (every? (comp absent first) selected))
          (set (map first selected)))))))


(defn- native-port?
  [analysis trusted [[_ scope] path]]
  (let [{:keys [argument-paths root-entry]} (get-in analysis [:scopes scope :signature-source])]
    (and (contains? trusted (:fn-id root-entry))
         (some #{path} (vals argument-paths)))))


(defn- consumer-sites
  [projection-reads source]
  (loop [pending [source] seen #{}]
    (if-let [address (peek pending)]
      (recur (into (pop pending) (remove seen (projection-reads address))) (conj seen address))
      (disj seen source))))


(defn- item-site
  [graph index owner scope {:keys [fn-id item-id item-position slot-id list-slot-id item-owner name]}]
  (let [row (get-in index [:by-id item-id])
        [binding] (:scope-path row)
        holder (get-in index [:by-id binding])
        item (some #(when (= item-id (:id %)) %) (get-in graph [:items-by-binding binding]))
        input (get-in index [:fns (:ref-fn-id holder) :input-type-fn-id])
        operand (filter #(= item-position (:position %)) (get-in index [:members input]))]
    (when (and item (= item-position (:position item))
               (= fn-id item-owner (:fn-id row) (:fn-id holder))
               (= name (get-in item [:value :as]))
               (= ["ref" [] [list-slot-id]] (mapv holder [:expression-kind :scope-path :target-path]))
               (= 1 (count operand)) (= [(:slot-id (first operand))] (:target-path row))
               (= ["projection" [binding] [] [slot-id]]
                  (mapv row [:expression-kind :scope-path :projection-scope-path :projection-path])))
      [[owner (conj scope binding)] (:target-path row)])))


(defn- authored-site
  [graph analysis owner trusted list-uses candidates item-index {:keys [uses slot-id callbacks item-id fn-id] :as reader}]
  (let [[scope] (scoped/replay-address list-uses [uses [slot-id]])]
    (when (and (empty? callbacks) (= fn-id (get-in analysis [:scopes scope :fn-id])))
      (if item-id
        (when item-index (item-site graph item-index owner scope reader))
        (let [assignments
              (for [field (conj (set (routes/native-reader-slots graph reader)) slot-id)
                    :let [address [[owner scope] [field]]]
                    :when (and (candidates address) (native-port? analysis trusted address))]
                address)]
          (when (= 1 (count assignments)) (first assignments)))))))


(defn- same-writer?
  [index analysis address before]
  (let [stored (get-in index [:by-id (:id before)])
        bound (get-in analysis [:scopes [] :bindings address])
        fields [:id :fn-id :ref-fn-id :value-present :value :type-override-fn-id :resolver-fn-id :required :terminal]]
    (and stored (= [[] (second address)] ((juxt :scope-path :target-path) stored))
         (= [(:id before) (:fn-id before)] ((juxt :binding-id :origin-fn-id) bound))
         (migration/same-edn? (mapv before fields) (mapv stored fields)))))


(defn- checked-port?
  [graph index analysis owner trusted list-uses projection-reads trace markers complete? [input-alias current name]]
  (let [source [[owner []] [current]]
        before (get-in graph [:binding-by-fn-slot [owner input-alias]])
        original (archived-reads trace markers input-alias name before)
        reader-rows (cond-> (consumer-sites projection-reads source) complete? (conj source))
        compiled (set (filter #(or (empty? (projection-reads %)) (native-port? analysis trusted %)) reader-rows))
        wanted (set (map (partial authored-site graph analysis owner trusted list-uses reader-rows (when complete? index)) original))
        root-field (descriptor/find-node (get-in analysis [:scopes [] :configured-contract]) [current])
        public (get-in analysis [:public-input :routes [name]])]
    (and (seq original) (not (contains? wanted nil)) (= (count original) (count wanted)) (= compiled wanted)
         (if before
           (same-writer? index analysis source before)
           (and (= [:input-field true source] ((juxt :kind :whole-bindable? :address) public))
                (nil? (:default-source root-field)) (nil? (:default root-field)))))))


(defn- all-ports
  [graph owner analysis names replacements]
  (let [public (mapv (fn [name]
                       (let [field (get-in analysis [:public-input :routes [name] :origin-field-id])]
                         [field field name])) names)
        inherited (for [parent (rest (lookups/inheritance-chain* owner graph))
                        {:keys [slot-id]} (get-in graph [:fn-slots-by-fn parent])
                        :let [field (get-in graph [:slot-map slot-id])]
                        :when (:source-slot-id field)]
                    [slot-id (get replacements slot-id slot-id) (keyword (:name field))])]
    (into public inherited)))


(defn checked?
  "Check specific forwarded ports or pass a map of old to current field IDs
   to verify the full named interface and inherited writers. Use :public for
   named inputs when a separate proof already covers inherited writers."
  [graph index owner ports list-uses with-original trusted]
  (try
    (let [analysis (:analysis (compile/compile-stored (view/collect-frozen owner index) owner trusted))
          compiled (mapv :name (get-in analysis [:public-input :root :fields]))
          reads (into {} (map (fn [[source items]] [source (mapv :from items)]))
                      (group-by :source (:projections analysis)))]
      (and (= :checked (:status analysis))
           (not-any? (comp seq :external-captures) (vals (:closures analysis)))
           (with-original
             (fn []
               (let [names (:names (surface/surface-names owner graph))
                     complete? (or (map? ports) (= :public ports))
                     selected (cond
                                (map? ports) (all-ports graph owner analysis names ports)
                                (= :public ports) (take (count names) (all-ports graph owner analysis names {}))
                                :else ports)
                     entries (surface/surface-entries owner graph)
                     markers (zipmap names (repeatedly #(Object.)))
                     trace (memoize #(routes/forwarding-origin-index graph owner (surface/translate-arguments entries %)))]
                 (and (= names compiled)
                      (seq selected) (every? (comp uuid? first) selected)
                      (every? (partial checked-port? graph index analysis owner trusted list-uses reads trace markers complete?)
                              selected)))))))
    (catch clojure.lang.ExceptionInfo error
      (if (contains? #{"input" "compile" "types" "graphden.input.source-env-routes"}
                     (some-> error ex-data :type namespace))
        false
        (throw error)))))


(defn- checked-owners
  [source plan {:keys [graph latest cuts births]} with-original trusted pending]
  (let [resolved (revisions/structured-target-at source plan)
        target (ordinary/index-target (resolved latest) {})
        latest-graph (graph latest)
        lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
        uses (scoped/list-uses source (:by-id target) lists (get-in source [:branch 0 :id]))
        candidates (into {} (keep #(when (defaults/established? target %)
                                     (when-let [ports (aliases latest-graph target %)] [% ports]))) pending)
        matches (into {} (filter (fn [[owner ports]]
                                   (checked? latest-graph target owner ports uses with-original trusted))) candidates)]
    (reduce (fn [left cut]
              (let [g (graph cut)
                    index (ordinary/index-target (resolved cut) {})]
                (into {} (filter (fn [[owner ports]]
                                   (or (< cut (births owner))
                                       (and (defaults/established? index owner)
                                            (= ports (aliases g index owner))
                                            (checked? g index owner ports uses with-original trusted)))))
                      left)))
            matches
            (when (seq matches) (subseq cuts >= (apply min (map births (keys matches))) < latest)))))


(defn replay
  "Discharge a rename only when the original readers still receive the same
   input or writer through the installed projections at every archived cut."
  [source plan {:keys [graph births] :as history} with-original trusted]
  (let [pending (into #{} (keep #(when (and (= :rename-projection-required (:code %)) (get births (:id %)))
                                   (:id %))) (:exceptions plan))]
    (if (and graph (seq pending))
      (let [target (ordinary/index-target source plan)
            {candidate :plan owners :owners} (defaults/replay source plan target)
            verified (checked-owners source candidate history with-original trusted pending)
            [result verified] (if (every? verified owners)
                                [candidate verified]
                                [plan (checked-owners source plan history with-original trusted pending)])]
        (if (seq verified)
          (update result :exceptions
                  #(filterv (fn [{:keys [code id]}]
                              (not (and (= :rename-projection-required code) (verified id)))) %))
          plan))
      plan)))
