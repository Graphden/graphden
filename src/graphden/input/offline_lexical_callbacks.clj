(ns graphden.input.offline-lexical-callbacks
  "Recover archived branch-owned readers inside mounted request callbacks."
  (:require
    [clojure.set :as set]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]))


(defn- index-rows
  [rows]
  (into {} (map (juxt :id identity)) rows))


(defn- index-target
  [target]
  {:fns (index-rows (:fn target))
   :fields (index-rows (:slot target))
   :members (group-by :fn-id (:fn-slot target))
   :bindings (group-by :fn-id (:input-binding target))})


(defn- prefix?
  [prefix path]
  (and (vector? prefix) (vector? path)
       (<= (count prefix) (count path)) (= prefix (subvec path 0 (count prefix)))))


(defn- bound-node
  [analysis [[_ path] :as address]]
  (get-in analysis [:scopes path :bindings address]))


(defn- terminal-reader
  [analysis from]
  (loop [address from seen #{}]
    (when-not (seen address)
      (let [{:keys [kind scope path]} (:expression (bound-node analysis address))]
        (if (= :projection kind)
          (recur [scope path] (conj seen address))
          address)))))


(defn- target-address
  [root handler-path list-uses uses fields]
  (let [[steps fields] (scoped/replay-address list-uses [uses fields])]
    [[root (into handler-path steps)] fields]))


(defn- request-reads
  [graph handler]
  (let [surface (surface/surface-entries handler graph)
        trace #(routes/origin-cell-index graph handler (surface/translate-arguments surface %))
        [present & other :as traces] (mapv trace [{:request (Object.)} {} {:request nil}])
        writers (fn [trace]
                  (group-by (comp :binding-id :origin)
                            (filter #(= :writer (get-in % [:origin :kind])) (:reads trace))))]
    (when (and (= #{:request} (:accepted (surface/surface-names handler graph)))
               (every? :complete? traces))
      (let [reads (update-vals (writers present) set)
            alternatives (mapv writers other)]
        (into {} (filter (fn [[id expected]]
                           (every? #(= expected (set (get % id))) alternatives)))
              reads)))))


(defn- relative-reader
  [{:keys [origin reader]}]
  (when (and (prefix? (:uses origin) (:uses reader))
             (prefix? (:callbacks origin) (:callbacks reader)))
    (-> reader
        (update :uses subvec (count (:uses origin)))
        (update :callbacks subvec (count (:callbacks origin))))))


(defn- local-readers
  [graph owner writer]
  (let [entries (surface/surface-entries owner graph)
        accepted (:accepted (surface/surface-names owner graph))
        trace (fn [inputs]
                (let [values (surface/translate-arguments entries inputs)
                      literal? (true? (:value-present writer))
                      index (if literal?
                              (routes/literal-reader-index graph owner writer values)
                              (routes/reference-reader-index graph owner writer values))
                      own #(= (:id writer) (:binding-id (key %)))
                      readers (into #{} (comp (filter own) (mapcat val)) (:readers-by-origin index))
                      modes (into #{} (comp (filter own) (mapcat val) (map :mode)) (:initializers index))]
                  (when (and (:complete? index) (seq readers) (or literal? (= #{:value} modes)))
                    readers)))
        absent (trace {})]
    (when (and absent (= absent (trace (zipmap (sort accepted) (repeatedly #(Object.))))
                         (trace (zipmap (sort accepted) (repeat nil)))))
      absent)))


(defn original-handler?
  "Verify the original request callback allocation on one historical cut."
  [graph root {:keys [fn-id slot-id ref-fn-id] :as binding}]
  (let [current (get-in graph [:binding-by-fn-slot [root slot-id]])
        path [(:id binding)]
        trace (when (= (select-keys binding [:id :fn-id :slot-id :ref-fn-id])
                       (select-keys current [:id :fn-id :slot-id :ref-fn-id]))
                (routes/reference-initializer-index graph root current {}))]
    (and (= root fn-id) (nil? (:org-id current))
         (nil? (get-in graph [:fn-map root :org-id])) (nil? (get-in graph [:fn-map ref-fn-id :org-id]))
         (= ["request"] (get-in graph [:fn-map ref-fn-id :lambda-params]))
         (:complete? trace)
         (some #(= [ref-fn-id path] (subvec % 0 2)) (:original-frames trace)))))


(defn- handler-history
  [{:keys [graph cuts births]} root allocation]
  (when-let [birth (births root)]
    (let [slices (mapv graph (subseq cuts >= birth))]
      (when (and (seq slices) (every? #(original-handler? % root allocation) slices))
        slices))))


(defn exact-stored-writer?
  "Check the declaration, occupied field and physical archived writer identity."
  [index rows {:keys [id fn-id slot-id ref-fn-id value value-present org-id]}]
  (let [input (get-in index [:fns fn-id :input-type-fn-id])
        members (filter #(= slot-id (:slot-id %)) (get-in index [:members input]))
        [stored & others] members]
    (and (nil? org-id) (uuid? input) stored (empty? others) (nil? (:org-id stored))
         (= [id fn-id [] [slot-id] ref-fn-id value (boolean value-present)
             (if value-present "value" "ref")]
            (mapv (rows id) [:id :fn-id :scope-path :target-path :ref-fn-id :value
                             :value-present :expression-kind])))))


(defn- transported-reader
  [analysis root handler-path list-uses edges owner-path {:keys [reader] :as occurrence}]
  (when-let [{:keys [callbacks]} (relative-reader occurrence)]
    (let [physical (target-address root handler-path list-uses (:uses reader) [(:slot-id reader)])
          path (get-in physical [0 1])
          terminal (terminal-reader analysis physical)]
      (when (and (= (:fn-id reader) (get-in analysis [:scopes path :fn-id]))
                 (prefix? owner-path (get-in terminal [0 1]))
                 (every? (fn [[_ _ target binding-id]]
                           (some #(edges [binding-id target [root (subvec path 0 %)]])
                                 (range (inc (count owner-path)) (inc (count path)))))
                         callbacks))
        terminal))))


(defn- projection
  [writer [path fields]]
  {:id (migration/derived-id :archived-ordinary-lexical-reader (:id writer) path fields)
   :fn-id (:fn-id writer) :scope-path path :target-path fields :expression-kind "projection"
   :projection-scope-path [] :projection-path [(:slot-id writer)] :value-present false})


(defn- claim
  [{:keys [root handler-path analysis history original slices list-uses edges index rows
           raw stamps occupied external]} [id occurrences]]
  (let [{:keys [fn-id slot-id] :as writer} (raw id)
        origin (get-in original [:binding-by-fn-slot [fn-id slot-id]])
        owner-scopes (set (map #(first (target-address root handler-path list-uses (get-in % [:origin :uses]) []))
                               occurrences))
        [scope & others] owner-scopes
        path (second scope)]
    (when (and writer origin (empty? others) (= fn-id (get-in analysis [:scopes path :fn-id]))
               (exact-stored-writer? index rows writer)
               (some (comp seq :callbacks relative-reader) occurrences))
      (let [transport (partial transported-reader analysis root handler-path list-uses edges path)
            targets (set (keep transport occurrences))
            locals (mapv (fn [[[_ at] fields]] [(subvec at (count path)) fields]) (sort targets))]
        (when (and (= (count targets) (count occurrences)) (seq targets) (set/subset? targets external)
                   (not-any? (fn [[at fields]] (occupied [fn-id at fields])) locals))
          (let [relative (set (keep relative-reader occurrences))
                stamp (ordinary/archived-writer-stamp stamps writer)]
            (when (and stamp (= (count relative) (count occurrences))
                       (every? #(= occurrences (get % id)) slices)
                       (revisions/same-readers? history fn-id writer relative local-readers))
              {:writer id :stamp stamp :source [scope [slot-id]] :targets targets
               :rows (mapv (partial projection writer) locals)})))))))


(defn- allocation
  [{:keys [raw rows stamps]} root analysis {:keys [from to mode binding-id target-fn-id]}]
  (let [{:keys [fn-id slot-id ref-fn-id] :as original} (raw binding-id)
        stored (rows binding-id)
        closure (get-in analysis [:closures from])]
    (when (and (= :graph-callable mode) (= [:request] (:parameters closure))
               (seq (:external-captures closure))
               (= [root [slot-id] target-fn-id "ref"]
                  [fn-id (:target-path stored) ref-fn-id (:expression-kind stored)])
               (= fn-id (:fn-id stored)) (= ref-fn-id (:ref-fn-id stored))
               (ordinary/archived-writer-stamp stamps original))
      {:original original :from from :to to :external-captures (:external-captures closure)})))


(defn- group-claims
  [context root analysis {:keys [original from to external-captures]}]
  (let [slices (handler-history (:history context) root original)
        reads (mapv #(request-reads % (:ref-fn-id original)) slices)]
    (when (and (seq reads) (every? some? reads))
      (let [edges (set (map (juxt :binding-id :target-fn-id :to) (:dependencies analysis)))
            match (assoc context :root root :handler-path (second to) :slices reads
                         :analysis analysis :edges edges :external (set (map :target external-captures)))]
        (when-let [claims (seq (keep (partial claim match) (last reads)))]
          {:address from :claims claims :external-captures external-captures})))))


(defn- edge-identities
  [analysis]
  (into #{} (map (juxt :from :to :target-fn-id :mode :binding-id)) (:dependencies analysis)))


(defn- callback-abis
  [analysis]
  (update-vals (:closures analysis) #(select-keys % [:parameters :call-sites :callable-type])))


(defn- leaf-routes
  [analysis]
  (let [routes (get-in analysis [:public-input :routes])
        containers (into #{} (mapcat (fn [[path]] (map #(subvec path 0 %) (range 1 (count path))))) routes)]
    (into {} (filter (fn [[path route]]
                       (and (= :input-field (:kind route)) (not (containers path))))) routes)))


(defn surviving-leaves-match?
  "Compare all public leaf routes outside the proved internal addresses."
  [before after removed]
  (= (into {} (remove (fn [[_ {:keys [address]}]] (removed address))) (leaf-routes before))
     (leaf-routes after)))


(defn- same-public-surface?
  [before after removed]
  (let [root-fields (fn [analysis] (mapv #(dissoc % :fields :type) (get-in analysis [:public-input :root :fields])))]
    (and (= (root-fields before) (root-fields after))
         (surviving-leaves-match? before after removed))))


(defn- writer-expression
  [analysis address]
  (select-keys (bound-node analysis address) [:binding-id :expression :origin-fn-id :scope :reference]))


(defn- projection-source?
  [analysis {:keys [source targets]}]
  (let [[scope path] source]
    (every? #(= {:kind :projection :scope scope :path path} (:expression (bound-node analysis %))) targets)))


(defn preserved-callbacks?
  "Check the entire mounted graph after replacing proved external inputs.
   All other routes, callback sites and dependency edges must survive."
  [before after removed]
  (and (= :checked (:status after))
       (= (edge-identities before) (edge-identities after))
       (= (callback-abis before) (callback-abis after))
       (if (seq removed)
         ;; A closed mount loses the synthetic reference containers once
         ;; their final external leaf has been proven internal.
         (and (every? #(= :reference-inputs (:kind %)) (get-in before [:public-input :root :fields]))
              (= removed (set (map :address (vals (leaf-routes before)))))
              (empty? (get-in after [:public-input :root :fields]))
              (empty? (leaf-routes after)))
         (same-public-surface? before after removed))
       (every? (fn [[address {:keys [external-captures]}]]
                 (= (filterv (complement (comp removed :target)) external-captures)
                    (get-in after [:closures address :external-captures])))
               (:closures before))))


(defn- checked-remainder
  [before after groups]
  (let [claims (mapcat :claims groups)
        sources (set (map :source claims))
        targets (set (mapcat :targets claims))
        remaining (into {} (map (fn [{:keys [address external-captures]}]
                                  [address (filterv (fn [{:keys [target]}] (not (targets target))) external-captures)]))
                        groups)]
    (when (and (= :checked (:status after))
               (= (edge-identities before) (edge-identities after))
               (= (callback-abis before) (callback-abis after))
               (same-public-surface? before after targets)
               (every? #(= (writer-expression before %) (writer-expression after %)) sources)
               (every? (partial projection-source? after) claims)
               (every? (fn [[address expected]]
                         (= expected (get-in after [:closures address :external-captures]))) remaining)
               (not-any? targets (mapcat (comp (partial map :target) :external-captures) (vals (:closures after)))))
      remaining)))


(defn- install
  [plan root claims remainder]
  (let [rows (vec (sort-by :id (mapcat :rows claims)))
        versions (into [] (mapcat (fn [{:keys [stamp rows]}]
                                    (map (partial ordinary/projection-version stamp) rows))) claims)
        writers (set (map :writer claims))]
    (-> plan
        (update-in [:additions :input-binding] into rows)
        (update-in [:additions :input-binding-version] into (sort-by :id versions))
        (update-in [:mapping :binding-origins] into
                   (map (fn [{:keys [fn-id scope-path target-path id]}]
                          [[[fn-id scope-path] target-path] id])) rows)
        (assoc-in [:mapping :lexical-callback-captures root] {:writers writers :remaining remainder})
        (update :exceptions #(filterv (fn [{:keys [code id]}]
                                        (not (and (= :cross-reference-input code) (writers id)))) %)))))


(defn- independent?
  [context claims]
  (let [rows (mapcat :rows claims)
        versions (mapcat (fn [{:keys [stamp rows]}] (map (partial ordinary/projection-version stamp) rows)) claims)
        addresses (map (juxt :fn-id :scope-path :target-path) rows)
        row-ids (map :id rows)
        version-ids (map :id versions)]
    (and (= (count rows) (count (set addresses)) (count (set row-ids)) (count (set version-ids)))
         (not-any? (:rows context) row-ids)
         (not-any? (:version-ids context) version-ids))))


(defn- replay-root
  [source plan history trusted root]
  (let [target (migration/target-snapshot source plan)
        original ((:graph history) (:latest history))
        index (index-target target)
        rows (index-rows (:input-binding target))
        branch (get-in source [:branch 0 :id])
        lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
        context {:history history :original original :index index :rows rows
                 :raw (index-rows (:binding source))
                 :list-uses (scoped/list-uses source rows lists branch)
                 :occupied (into #{} (map (juxt :fn-id :scope-path :target-path)) (vals rows))
                 :version-ids (into #{} (map :id) (:input-binding-version target))
                 :stamps {:branch branch :writers (group-by :binding-id (:binding-version source))
                          :functions (group-by :fn-id (:fn-version source))}}
        before (:analysis (compile/analyze-stored (view/collect-frozen root index) root trusted))
        allocations (keep (partial allocation context root before) (:dependencies before))
        groups (keep (partial group-claims context root before) allocations)
        claims (vec (mapcat :claims groups))]
    (if (and (seq claims) (independent? context claims))
      (let [candidate (install plan root claims {})
            after-target (migration/target-snapshot source candidate)
            after (:analysis (compile/analyze-stored (view/collect-frozen root (index-target after-target)) root trusted))]
        (if-let [remainder (checked-remainder before after groups)]
          (assoc-in candidate [:mapping :lexical-callback-captures root :remaining] remainder)
          plan))
      plan)))


(defn replay
  "Install complete lexical writer cohorts for proved mounted roots. Hold
   the source invocation and its dependency edges fixed through checking."
  [source plan history trusted roots]
  (if (and (:graph history) (seq roots))
    (reduce (fn [current root]
              (try (replay-root source current history trusted root)
                   (catch clojure.lang.ExceptionInfo error
                     (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                       current
                       (throw error)))))
            plan (sort roots))
    plan))


(defn preserved-partial-captures?
  "A reusable child may still need inputs after its lexical reads are bound.
   Require exactly the proposed leaves to disappear and every other route,
   dependency and callback contract to remain unchanged."
  [before after removed]
  (and (= :checked (:status before) (:status after))
       (= (edge-identities before) (edge-identities after))
       (= (callback-abis before) (callback-abis after))
       (= removed (set/difference (set (map :address (vals (leaf-routes before))))
                                  (set (map :address (vals (leaf-routes after))))))
       (surviving-leaves-match? before after removed)
       (every? (fn [[address {:keys [external-captures]}]]
                 (= (filterv (complement (comp removed :target)) external-captures)
                    (get-in after [:closures address :external-captures])))
               (:closures before))))
