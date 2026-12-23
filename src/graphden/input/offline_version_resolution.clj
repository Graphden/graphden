(ns graphden.input.offline-version-resolution
  "Recover the archived version resolver's input and index reads."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-export-list-inputs :as lists]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(defn- versioned-id
  [name]
  (ids/fn-id "storage.versioned" name))


(def ^:private resolver (versioned-id :resolve-versioned-rows))
(def ^:private mapper (versioned-id :_rv-mapped-rows))
(def ^:private resolve-one (versioned-id :_rv-resolve-one))
(def ^:private resolve-branch (versioned-id :_rv-resolved-version-for-eid))
(def ^:private inputs #{:identities :version-rows :branch-chain :version-id-field :version-data-fields})
(def ^:private mapper-inputs [:branch-chain :version-data-fields])


(defn- unique
  [[value & others]]
  (when (empty? others) value))


(defn- writer
  [graph owner target]
  (unique (filter #(= target (:ref-fn-id %)) (get-in graph [:bindings-by-fn owner]))))


(defn- phase-readers
  [{:keys [graph latest cuts]} since trace]
  (when (pos-int? since)
    (let [readers (trace (graph latest))]
      (when (and (seq readers) (every? #(= readers (trace (graph %))) (subseq cuts >= since < latest)))
        readers))))


(defn- supplied
  [graph owner names]
  (let [markers (zipmap names (repeatedly #(Object.)))
        by-marker (into {} (map (juxt val key)) markers)
        accepted (:accepted (surface/surface-names owner graph))
        arguments (merge (apply dissoc markers accepted)
                         (surface/translate-arguments (surface/surface-entries owner graph)
                                                      (select-keys markers accepted)))
        {:keys [complete? reads]} (routes/forwarding-origin-index graph owner arguments)]
    (when complete?
      (reduce (fn [result {:keys [reader origin]}]
                (if-let [name (and (= :supplied (:kind origin)) (by-marker (:value origin)))]
                  (update result name (fnil conj #{}) reader)
                  result))
              {} reads))))


(defn- projection
  [uses kind owner prefix slot {:keys [slot-id] :as reader}]
  (let [[scope path] (scoped/replay-address uses [(into prefix (:uses reader)) [slot-id]])]
    {:id (migration/derived-id kind owner scope path)
     :fn-id owner :scope-path scope :target-path path
     :expression-kind "projection" :value-present false
     :projection-path [slot] :projection-scope-path []}))


(defn- descriptor-field
  [{:keys [fns fields members]} owner name]
  (unique (keep (fn [{:keys [slot-id]}]
                  (when (= (clojure.core/name name) (:name (fields slot-id))) slot-id))
                (members (:input-type-fn-id (fns owner))))))


(defn- writer-stamp
  [{:keys [raw stamps]} row]
  (some->> (:id row) raw (ordinary/archived-writer-stamp stamps)))


(defn- mapper-claim
  [{:keys [raw graph index history uses callback-edge] :as data} name]
  (let [declaration (get-in index [:fns mapper :input-type-fn-id])
        existing (get-in index [:members declaration])
        position (inc (reduce max -1 (keep :position existing)))
        stamped (unique (filter (fn [{:keys [slot-id]}]
                                  (= (clojure.core/name name) (get-in index [:fields slot-id :name])))
                                (get-in graph [:bindings-by-fn mapper])))
        original (raw (:id stamped))
        {:keys [id slot-id]} original
        stamp (writer-stamp data stamped)
        row (get-in index [:by-id id])
        outer (descriptor-field index resolver name)]
    (when (and stamp (uuid? declaration) (uuid? outer) (nil? (descriptor-field index mapper name))
               (uuid? (get-in index [:fields slot-id :source-slot-id]))
               (= [mapper [] [slot-id] nil false]
                  ((juxt :fn-id :scope-path :target-path :expression-kind :value-present) row))
               (not-any? original [:org-id :value :ref-fn-id :resolver-fn-id :required :description
                                   :terminal :type-override-fn-id :list-append :list-closed]))
      (when-let [readers (phase-readers history (:change-revision stamp)
                                        #(set (:readers (routes/supplied-reader-ownership % resolve-one name))))]
        (when (every? #(and (= slot-id (:slot-id %)) (seq (:uses %)) (empty? (:callbacks %))) readers)
          {:owner mapper :writer id :stamp stamp :name (clojure.core/name name)
           :member {:id (ids/fn-slot-id declaration slot-id) :fn-id declaration :slot-id slot-id}
           :position position
           :reads (mapv (partial projection uses :archived-version-resolver-callback-input
                                 mapper [callback-edge] slot-id) (sort-by :uses readers))
           :outer outer :alias slot-id})))))


(defn- index-reads
  [{:keys [graph history uses] :as data} owner target]
  (when-let [edge (writer graph owner target)]
    (when-let [stamp (writer-stamp data edge)]
      (when-let [readers
                 (phase-readers
                   history (:change-revision stamp)
                   (fn [snapshot]
                     (when-let [current (writer snapshot owner target)]
                       (when (= (:id edge) (:id current))
                         (let [{:keys [complete? readers-by-origin]}
                               (routes/reference-reader-index snapshot owner current {})]
                           (when complete?
                             (into #{}
                                   (comp (filter (fn [[origin]] (= (:id edge) (:binding-id origin))))
                                         (mapcat val))
                                   readers-by-origin)))))))]
        (when (every? #(and (= (:slot-id edge) (:slot-id %)) (seq (:uses %)) (seq (:callbacks %))) readers)
          (mapv (fn [reader]
                  [stamp (projection uses :archived-version-resolver-index-read owner [] (:slot-id edge) reader)])
                (sort-by :uses readers)))))))


(defn- resolver-reads
  [{:keys [graph history index uses] :as data} claims]
  (when-let [edge (writer graph resolver mapper)]
    (when-let [stamp (writer-stamp data edge)]
      (when-let [readers (phase-readers history (:change-revision stamp) #(supplied % resolver inputs))]
        (let [aliases (into {} (for [item claims] [(keyword (:name item)) item]))
              fields (sort (remove aliases inputs))]
          (when (and (= inputs (set (keys readers)))
                     (every? #(= 1 (count (readers %))) fields)
                     (every? (fn [[name {:keys [reads]}]]
                               (and (every? #(= (:id edge) (first (:uses %))) (readers name))
                                    (= (set (map (juxt :scope-path :target-path) reads))
                                       (into #{} (map (fn [{:keys [uses slot-id]}]
                                                        (scoped/replay-address (:uses data) [(subvec uses 1) [slot-id]])))
                                             (readers name))))) aliases)
                     (every? #(and (uuid? (descriptor-field index resolver %))
                                   (= (:id edge) (first (:uses (first (readers %)))))) fields))
            (into (mapv (fn [name]
                          [stamp (projection uses :archived-version-resolver-input resolver []
                                             (descriptor-field index resolver name) (first (readers name)))])
                        fields)
                  (map (fn [{:keys [outer] input-alias :alias}]
                         [stamp (projection uses :archived-version-resolver-input resolver [] outer
                                            {:uses [(:id edge)] :slot-id input-alias})]))
                  claims)))))))


(defn- wrapper-read
  [{:keys [graph history index uses] :as data} owner]
  (let [prefixed (writer graph resolver mapper)
        input (descriptor-field index owner :version-rows)
        field (descriptor-field index owner :branch-chain)
        edge (get-in graph [:binding-by-fn-slot [owner input]])
        stamp (writer-stamp data edge)]
    (when (and prefixed stamp (uuid? field) (uuid? (:ref-fn-id edge)))
      (when-let [readers (phase-readers history (:change-revision stamp)
                                        #(when (= #{:identities :branch-chain}
                                                  (:accepted (surface/surface-names owner %)))
                                           (set (:readers (routes/supplied-reader-ownership % owner :branch-chain)))))]
        (when-let [{path :uses callbacks :callbacks :as reader}
                   (unique (remove #(= (:id prefixed) (first (:uses %))) readers))]
          (when (and (= (:id edge) (first path)) (empty? callbacks))
            [stamp (projection uses :archived-version-query-input owner [] field reader)]))))))


(defn- checked-owners?
  [index trusted wrappers]
  (every? (fn [[owner fields]]
            (try
              (let [{:keys [analysis]} (compile/compile-stored (view/collect-frozen owner index) owner trusted)]
                (= fields (into #{} (map :name) (get-in analysis [:public-input :root :fields]))))
              (catch clojure.lang.ExceptionInfo error
                (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                  false
                  (throw error)))))
          (cons [resolver inputs] (for [item wrappers] [item #{:branch-chain :identities}]))))


(defn replay
  "Restore the resolver and its inherited queries as one checked archive cohort."
  [source plan {:keys [graph latest] :as history} trusted]
  (let [[root & siblings] (:branch source)
        branch (:id root)]
    (if (and (uuid? branch) (empty? siblings) (nil? (:base-branch-id root))
             (empty? (:branch-merge source)) graph latest
             (some #(= resolver (:id %)) (:fn source)))
      (let [graph (graph latest)
            index (ordinary/index-target source plan)
            raw (into {} (map (juxt :id identity)) (:binding source))
            list-writers (into #{} (keep #(when (:list-append %) (:id %))) (vals raw))
            data {:raw raw :graph graph :index index :history history
                  :callback-edge (:id (writer graph mapper resolve-one))
                  :stamps {:branch branch :writers (group-by :binding-id (:binding-version source))
                           :functions (group-by :fn-id (:fn-version source))}
                  :uses (scoped/list-uses source (:by-id index) list-writers branch)}
            wrappers (vec (sort (get-in graph [:children-by-fn resolver])))
            cohort (into #{} (map versioned-id) [:resolve-fn-rows :resolve-binding-rows :resolve-binding-list-item-rows])
            claims (when (:callback-edge data) (mapv (partial mapper-claim data) mapper-inputs))]
        (or (when (and (= cohort (set wrappers)) (seq claims) (every? some? claims))
              (let [read-groups [(resolver-reads data claims)
                                 (index-reads data mapper (versioned-id :_rv-versions-by-eid))
                                 (index-reads data resolve-branch (versioned-id :_rv-versions-grouped-by-bid))
                                 (mapv (partial wrapper-read data) wrappers)]]
                (when (and (every? seq read-groups) (every? some? (last read-groups)))
                  (when-let [declared (ordinary/install-group source plan claims (constantly true))]
                    (let [target (ordinary/index-target source declared)
                          candidate (reduce (fn [out [stamp row]]
                                              (let [following (ordinary/append-archived-projection out target stamp row)]
                                                (if (identical? following out) (reduced nil) following)))
                                            declared (mapcat identity read-groups))]
                      (when (and candidate (checked-owners? (ordinary/index-target source candidate) trusted wrappers))
                        candidate))))))
            plan))
      plan)))


(defn- installed-readers?
  [{:keys [stock target root projected origins]} owner]
  (let [expected (get-in stock [:bindings owner])
        columns [:fn-id :scope-path :target-path :expression-kind :ref-fn-id :projection-path :projection-scope-path]
        approved (set (map :id expected))
        additional (remove #(approved (:id %)) (get-in target [:bindings owner]))]
    (and (seq expected)
         (= (if (= owner mapper) {"version-rows" 1 "version-id-field" 1} {})
            (frequencies (map :public-name additional)))
         (every? #(nil? (:expression-kind %)) additional)
         (every? (fn [{:keys [id scope-path target-path] :as row}]
                   (let [live (get-in target [:by-id id])
                         event (revisions/historical-event root (projected id))]
                     (and live event (= id (origins [[owner scope-path] target-path]))
                          (= (mapv row columns) (mapv live columns) (mapv event columns)))))
                 expected))))


(defn- optional-list
  "Keep the original selector's slot in its own scope. Only the mapper
   accepts a missing list. The outer resolver still requires both fields."
  [{:keys [target projected root member-events memberships]} port element uses]
  (let [input (get-in target [:fns mapper :input-type-fn-id])
        member (unique (filter #(= port (get-in target [:fields (:slot-id %) :name])) (get-in target [:members input])))
        slot (:slot-id member)
        field (get-in target [:fields slot])
        local (migration/derived-id :version-list-input mapper slot)
        type-id (migration/derived-id :version-list-type local)
        declared (revisions/historical-event root (member-events (:id member)))
        consumers (filter #(= [slot] (:projection-path %)) (get-in target [:bindings mapper]))
        writers (filter #(and (= [slot] (:target-path %)) (<= (count (:scope-path %)) 1)) (mapcat (:bindings target) [mapper resolver]))
        direct (unique (filter #(empty? (:scope-path %)) writers))
        relay (unique (filter #(= resolver (:fn-id %)) writers))
        routes (mapv #(lists/normalized-reader (:id %) mapper slot local (:scope-path %)) (sort-by :id consumers))
        available? (fn [row]
                     (and (nil? (get-in target [:by-id (:id row)]))
                          (nil? (get-in target [:fns (:id row)]))))
        stamp (select-keys declared [:branch-id :change-id :change-revision :created-at :author-id :author-label])
        body [:union :null [:list element]]]
    (when (and member declared (nil? (memberships (:id member))) (nil? (:input-default member))
               (= (:id member) (ids/fn-slot-id input slot))
               (= [input slot (:position member) nil] (mapv declared [:fn-id :slot-id :position :input-default]))
               (= (ids/primitive-fn-id :sequence) (:type-fn-id field)) (false? (:required field))
               (uuid? (:source-slot-id field)) (nil? (:org-id field))
               (not (get-in target [:fields local])) (not (get-in target [:fns type-id]))
               (= 2 (count writers)) (= mapper (:fn-id direct)) (nil? (:expression-kind direct))
               (= (:created-at declared) (:created-at (first (projected (:id direct)))))
               (= "projection" (:expression-kind relay)) (= 1 (count (:scope-path relay)))
               (= uses (count consumers))
               (every? available? (mapcat rest routes))
               (every? #(and (= "projection" (:expression-kind %)) (= [] (:projection-scope-path %))
                             (= [slot] (:target-path %)) (seq (:scope-path %))) consumers))
      {:type {:id type-id :parent-ids [] :constraint body}
       :version (assoc stamp :fn-id type-id :constraint body
                       :id (migration/derived-id :version-list-type-event type-id (:id declared)))
       :writer (:id direct)
       :slots {local (assoc field :id local :type-fn-id type-id)}
       :defaults {(:id member) {:slot-id local :input-default {:value nil}}}
       :edits (into {(:id direct) {:target-path [local]} (:id relay) {:target-path [local]}}
                    (map (fn [[row]]
                           [(:id row) {:expression-kind "ref" :ref-fn-id (:ref-fn-id row)
                                       :projection-path nil :projection-scope-path nil}])) routes)
       :adapter-stamps (into {} (mapcat (fn [[row & nested]]
                                          (map #(vector (:id %) (first (projected (:id row)))) nested))) routes)
       :routes (vec (mapcat rest routes))})))


(defn replay-installed
  "Recover the two optional lists and the approved index callback together."
  [{:keys [target graph] :as ctx} plan {:keys [install resolve-plan analyze approved?]}]
  (let [pending (into {} (keep (fn [{:keys [id code] :as issue}]
                                 (when (and (= :cross-reference-input code) (= mapper (get-in target [:by-id id :fn-id])))
                                   [id issue]))) (:exceptions plan))]
    (or (when (and (= 3 (count pending)) (every? approved? [mapper resolver])
                   (every? (partial installed-readers? ctx) [mapper resolver]))
          (let [index (writer graph mapper (versioned-id :_rv-versions-by-eid))
                support [(optional-list ctx "branch-chain" :any 3) (optional-list ctx "version-data-fields" :keyword 1)]
                wrappers (get-in graph [:children-by-fn resolver])]
            (when (and (every? some? support) (= (set (keys pending)) (conj (set (map :writer support)) (:id index)))
                       (= 3 (count wrappers)))
              (let [result (-> (install target plan support (vals pending))
                               (update-in [:additions :fn] into (map :type support))
                               (update-in [:additions :fn-version] into (map :version support)))
                    current (:target (resolve-plan result))
                    fields (fn [t owner] (get-in (analyze t owner) [:public-input :root :fields]))
                    public (when current (fields current mapper))]
                (when (and (= inputs (set (map :name public))) (= (count inputs) (count public))
                           (every? #(false? (:required-now? %)) public)
                           (every? (fn [owner]
                                     (let [before (fields target owner)]
                                       (and (seq before) (= before (fields current owner)))))
                                   (cons resolver wrappers)))
                  result)))))
        plan)))
