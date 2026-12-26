(ns graphden.input.offline-registry-dependencies
  "Restore the original Registry dependency list and its exact collection readers."
  (:refer-clojure :exclude [selector])
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-shared-readers :as shared]
    [graphden.input.offline-types :as offline-types]
    [graphden.input.persisted-type :as persisted]
    [graphden.input.read-view :as view]
    [graphden.input.source-alias-shadow :as aliases]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.field-history :as history]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as types]))


(def ^:private owner (ids/fn-id "app.registry" :missing-package-dependencies))
(def ^:private dependencies (ids/slot-id owner :dependencies))
(def ^:private producer (ids/fn-id "app.registry" :_registry-present-names))
(def ^:private present (ids/slot-id (ids/fn-id "app.registry" :_anon-77360ac96318012a) :present-names))


(defn- write
  [fn-id scope path expression]
  (merge {:id (migration/derived-id :archived-dependency-input fn-id scope path)
          :fn-id fn-id :scope-path scope :target-path path :value-present false}
         expression))


(defn- birth
  [stamps id]
  (let [[version & later] (get-in stamps [:functions id])]
    (when (and version (empty? later) (nil? (:deleted-at version)) (uuid? (:change-id version))
               (pos-int? (:change-revision version)) (= (:branch stamps) (:branch-id version)))
      version)))


(defn- declared-capture
  [source target history graph stamps]
  (let [[writer & others] (filter #(= [present producer] ((juxt :slot-id :ref-fn-id) %)) (:binding source))
        lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
        uses (scoped/list-uses source (:by-id target) lists (:branch stamps))
        occupied (into #{} (map (juxt :fn-id :scope-path :target-path)) (vals (:by-id target)))]
    (when (and writer (empty? others))
      (when-let [{:keys [reads] owner-id :owner :as claim} (ordinary/unary-hof-claim target history graph stamps uses occupied writer)]
        (let [[reader & others] reads
              scope (:scope-path reader)
              field (get-in target [:fields present])
              source-slot (:source-slot-id field)
              receiver (get-in target [:by-id (peek scope) :ref-fn-id])
              contains (ids/fn-id "core.collections" :contains?)]
          (when (and reader (empty? others) (= [present] (:target-path reader))
                     (= (:fn-id reader) owner-id) (= 2 (count scope))
                     (= (ids/slot-id receiver :present-names) present)
                     (= [contains] (get-in target [:fns receiver :parent-ids]))
                     (= source-slot (ids/slot-id contains :coll)))
            (update claim :reads conj
                    (write owner-id scope [source-slot]
                           {:expression-kind "projection" :projection-scope-path scope :projection-path [present]}))))))))


(defn- public-rows
  [graph target]
  (let [marker (Object.)
        entries (surface/surface-entries owner graph)
        translated (surface/translate-arguments entries {:dependencies marker})
        {:keys [complete? reads]} (routes/forwarding-origin-index graph owner translated)
        selected (into #{} (keep (fn [{:keys [reader origin]}]
                                   (when (identical? marker (:value origin)) reader))) reads)
        field (get-in target [:fields dependencies])
        map-id (ids/fn-id "core.hof" :map)]
    (when (and complete? (= #{:dependencies} (:accepted (surface/surface-names owner graph)))
               (= [4 6 9] (sort (map (comp count :uses) selected)))
               (every? (fn [{:keys [uses slot-id callbacks fn-id]}]
                         (and (empty? callbacks) (= slot-id (:source-slot-id field) (ids/slot-id fn-id :dependencies))
                              (= fn-id (get-in target [:by-id (peek uses) :ref-fn-id]))
                              (= [map-id] (get-in target [:fns fn-id :parent-ids])))) selected))
      (into [] (mapcat (fn [{:keys [uses slot-id]}]
                         (aliases/empty-list-default-rows (partial write owner) uses [slot-id] dependencies)))
            (sort-by :uses selected)))))


(defn- add-public-rows
  [source plan stamps {:keys [graph latest cuts]}]
  (let [target (ordinary/index-target source plan)
        version (birth stamps owner)
        rows (when version (public-rows (graph latest) target))]
    (when (and (seq rows)
               (every? #(= rows (public-rows (graph %) target)) (subseq cuts >= (:change-revision version))))
      (let [[candidate] (reduce (fn [[current index] row]
                                  (let [following (ordinary/append-archived-projection current index version row)]
                                    (if (identical? current following)
                                      [current index]
                                      [following (-> index
                                                     (assoc-in [:by-id (:id row)] row)
                                                     (update-in [:bindings (:fn-id row)] conj row))])))
                                [plan target] rows)]
        (when (every? (fn [{:keys [id fn-id scope-path target-path]}]
                        (= id (get-in candidate [:mapping :binding-origins [[fn-id scope-path] target-path]])))
                      rows)
          candidate)))))


(defn- producer-shape?
  [graph trusted]
  (let [to-set (ids/fn-id "web.crud" :to-set)
        map-id (ids/fn-id "core.hof" :map)
        get-id (ids/fn-id "core.collections" :get)
        storage (ids/fn-id "app.registry" :_registry-dependency-rows)
        bound (fn [owner-id base field]
                (get-in graph [:binding-by-fn-slot [owner-id (ids/slot-id base field)]]))
        mapper (:ref-fn-id (bound producer to-set :coll))
        reader (:ref-fn-id (bound mapper map-id :func))
        rows (:ref-fn-id (bound mapper map-id :coll))
        parent #(get-in graph [:fn-map % :parent-ids])]
    (and (= [to-set] (parent producer)) (= [map-id] (parent mapper))
         (= [get-id] (parent reader)) (= [storage] (parent rows))
         (= [true :name] ((juxt :value-present :value) (bound reader get-id :key)))
         (= [true nil] ((juxt :value-present :value) (bound reader get-id :default)))
         (= {:names [:list :text]} (get-in trusted [storage :signature :args]))
         (= [:list [:map :keyword :any]] (get-in trusted [storage :signature :return]))
         (= #{:db} (get-in trusted [storage :signature :effects])))))


(defn- revise-row
  [rows original key value]
  (if (some #(= (:id original) (:id %)) rows)
    (mapv #(cond-> % (= (:id original) (:id %)) (assoc key value)) rows)
    (conj (vec rows) (assoc original key value))))


(defn- original-return
  [target plan stamps names]
  (let [shape (:after (history/revision (get-in target [:fields present])))
        [expected & more] (types/inline-fn-type-rows-from-form shape)
        type-id (:id expected)
        type-row (get-in target [:fns type-id])
        type-version (birth stamps type-id)
        current (get-in target [:fns producer])
        version (birth stamps producer)
        columns [:id :name :anonymous-hash :base-fn-id :element-fn-id :return-type-fn-id :constraint]
        generation (juxt :branch-id :change-id :change-revision)]
    (when (and (= [:set :nullable-text] shape) expected (empty? more)
               type-version version (= (generation version) (generation type-version))
               (= (mapv expected columns) (mapv type-row columns) (mapv (assoc type-version :id type-id) columns))
               (nil? (:return-type-fn-id current)) (nil? (:return-type-fn-id version)))
      (let [encoded (:constraint (first (persisted/encode-rows [expected] names "app.registry")))]
        (-> plan
            (update-in [:changes :fn] revise-row type-row :constraint encoded)
            (update-in [:changes :fn] revise-row current :return-type-fn-id type-id)
            (update-in [:changes :fn-version] revise-row type-version :constraint encoded)
            (update-in [:changes :fn-version] revise-row version :return-type-fn-id type-id)
            (assoc-in [:mapping :return-type-origins producer]
                      {:source-type-fn-id nil :target-type-fn-id type-id :source-versions {(:id version) nil}}))))))


(defn replay
  "Recover the checked dependency set, preserving its original lazy database read."
  [source plan {:keys [graph latest cuts] :as revisions} field-domains trusted]
  (let [policies (offline-types/staged-field-aliases field-domains source :registry-dependencies)]
    (if (and graph (= 3 (count policies)))
      (let [original (graph latest)
            functions (group-by :fn-id (:fn-version source))
            stamps {:branch (get-in source [:branch 0 :id]) :functions functions
                    :writers (group-by :binding-id (:binding-version source))}
            index (ordinary/index-target source plan)
            version (birth stamps producer)
            claim (when (and version (every? #(producer-shape? (graph %) trusted)
                                             (subseq cuts >= (:change-revision version))))
                    (declared-capture source index revisions original stamps))
            extended (when claim (ordinary/install-group source plan [claim] (constantly true)))
            with-input (when extended (add-public-rows source extended stamps revisions))
            typed (when with-input (offline-types/attach-aliases with-input policies {:merge-receipts? true}))
            field (get-in index [:fields present])
            with-set (when typed
                       (offline-types/attach-aliases typed
                                                     {present {:type (history/token
                                                                       (with-meta field {::history/logical-type [:set :nullable-text]}))
                                                               :physical (:type-fn-id field) :declared-input? true}}
                                                     {:fields-only? true}))
            complete (when with-set
                       (original-return index with-set stamps (:names field-domains)))]
        (if complete
          (try
            (let [candidate (ordinary/index-target source complete)
                  {:keys [analysis]} (compile/compile-stored (view/collect-frozen owner candidate) owner trusted)]
              (if (= [:dependencies] (mapv :name (get-in analysis [:public-input :root :fields]))) complete plan))
            (catch clojure.lang.ExceptionInfo error
              (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                plan
                (throw error))))
          plan))
      plan)))


(defn- verified-input?
  [idx graph original trusted]
  (let [rows (original #(public-rows graph idx))
        field (get-in idx [:fields dependencies])]
    (and (= 9 (count rows))
         (= (set (get-in graph [:children-by-fn owner]))
            (set (map #(ids/fn-id "app.registry" %) [:_inst-i-missing :_pkgv-missing])))
         (= "dependencies" (:name field))
         (every? #(= % (select-keys (get-in idx [:by-id (:id %)]) (keys %))) rows)
         (let [a (:analysis (compile/compile-stored (view/collect-frozen owner idx) owner trusted))]
           (and (= :checked (:status a)) (not-any? (comp seq :external-captures val) (:closures a))
                (= [[:dependencies [[owner []] [dependencies]]]]
                   (mapv (juxt :name :address) (get-in a [:public-input :root :fields]))))))))


(defn verify-input
  "Confirm the archived dependency argument after both inheriting operations have been restored."
  [source plan {:keys [births graph cuts]} original trusted]
  (let [pending (set (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan)))
        local-birth (get births owner)]
    (if (and graph local-birth (contains? cuts local-birth) (= 1 (count (:branch source))) (pending owner)
             (not-any? pending (get-in (graph local-birth) [:children-by-fn owner])))
      (let [at (revisions/structured-target-at source plan)]
        (if (every? #(verified-input? (ordinary/index-target (at %) {}) (graph %) original trusted)
                    (subseq cuts >= local-birth))
          (update plan :exceptions #(filterv (fn [e]
                                               (not= [:rename-projection-required :fn owner]
                                                     ((juxt :code :entity :id) e))) %))
          plan))
      plan)))


(def ^:private lookup (ids/fn-id "app.registry" :_anon-77360ac96318012a))
(def ^:private selector (ids/fn-id "app.registry" :_anon-bb4e3d0cffbdf758))


(defn- move-receipt
  [member constraint]
  (let [matches? #(= (str (:id member)) (nth % 2))
        entry (one (filter matches? (second constraint)))]
    (prove! (and (= (str present) (first entry)) (= 1 (:position member) (nth entry 3))))
    (update constraint 1 #(mapv (fn [e] (if (matches? e) (assoc e 3 0) e)) %))))


(defn- lookup-inputs
  [idx graph]
  (let [input (get-in idx [:fns lookup :input-type-fn-id])
        member (fn [id] (one (filter #(= id (:slot-id %)) (get-in idx [:members input]))))
        item (paths/slot idx lookup "item")
        names (member present)
        key (member item)
        writer (paths/local-row idx lookup (get-in idx [:fields present :source-slot-id]))
        outer (one (filter #(and (= lookup (get-in idx [:by-id (peek (:scope-path %)) :ref-fn-id]))
                                 (= (:target-path writer) (:target-path %))) (get-in idx [:bindings selector])))]
    (prove! (and (= [:present-names :item] (:names (surface/surface-names lookup graph)))
                 (let [position (:position key)] (and (integer? position) (zero? position))) (= 1 (:position names))
                 (= (:id writer) (get-in graph [:binding-by-fn-slot [lookup (one (:target-path writer))] :id]))
                 (nil? (:expression-kind writer)) (not (:value-present writer))
                 (= ["projection" (:scope-path outer) [present] false]
                    (mapv outer [:expression-kind :projection-scope-path :projection-path :value-present]))))
    (doseq [[label field] [[:present-names present] [:item item]]]
      (let [reader (one (:readers (routes/supplied-reader-ownership graph lookup label)))]
        (prove! (= [lookup field [] []] (mapv reader [:fn-id :slot-id :uses :callbacks])))))
    {:input input :key (dissoc key :author-id :author-label) :names (dissoc names :author-id :author-label)
     :writer (:id writer) :outer (dissoc outer :author-id :author-label)}))


(defn- restore-lookup
  [source plan {:keys [births cuts graph latest]} original trusted]
  (let [idx (ordinary/index-target source plan)
        local-birth (one (set (map births [lookup selector owner])))
        {:keys [input key names writer outer] :as proof} (original #(lookup-inputs idx (graph latest)))
        project #(assoc % :expression-kind "projection" :projection-scope-path [] :projection-path [present])
        order #(update % :constraint (partial move-receipt names))
        candidate (-> (changes/install source (shared/prune plan [outer]) idx
                                       [{:move [(:id key) [key 1]]} {:move [(:id names) [names 0]]}]
                                       [lookup] :dependency-lookup)
                      (update-in [:additions :input-binding] changes/revise :id writer project)
                      (update-in [:additions :input-binding-version] changes/revise :input-binding-id writer project)
                      (update-in [:additions :fn] changes/revise :id input order)
                      (update-in [:additions :fn-version] changes/revise :fn-id input order))
        before (revisions/structured-target-at source plan)
        after (revisions/structured-target-at source candidate)]
    (prove! (and (contains? cuts local-birth) (not-any? #(= (:id outer) (:id %)) (:binding source))
                 (not-any? #(some #{(:id outer)} (concat (:scope-path %) (:projection-scope-path %))) (vals (:by-id idx)))))
    (doseq [cut (subseq cuts >= local-birth)]
      (let [current (ordinary/index-target (after cut) {})
            prior (ordinary/index-target (before cut) {})
            a (:analysis (compile/compile-stored (view/collect-frozen lookup current) lookup trusted))]
        (prove! (and (= proof (original #(lookup-inputs prior (graph cut))))
                     (= :checked (:status a))
                     (= [:present-names :item] (mapv :name (get-in a [:public-input :root :fields])))
                     (verified-input? current (graph cut) original trusted)))))
    (update candidate :exceptions #(filterv (fn [e]
                                              (not= [:rename-projection-required :fn lookup]
                                                    ((juxt :code :entity :id) e))) %))))


(defn replay-lookup
  "Keep the present-name set on the lookup's own typed row, including its archived order."
  [source plan history original trusted]
  (if (and (:graph history) (= 1 (count (:branch source)))
           (some #(= [:rename-projection-required lookup] ((juxt :code :id) %)) (:exceptions plan)))
    (try (restore-lookup source plan history original trusted)
         (catch clojure.lang.ExceptionInfo error
           (if (contains? #{"graphden.input.offline-reader-paths" "graphden.input.source-env-routes"
                            "input" "types" "compile"} (some-> error ex-data :type namespace))
             plan
             (throw error))))
    plan))


(def ^:private name-list (ids/fn-id "app.registry" :_registry-dependency-names))
(def ^:private sequence-id (ids/primitive-fn-id :sequence))
(def ^:private stamp-keys [:branch-id :change-id :change-revision :created-at :author-id :author-label])


(defn- installed-chain
  [{:keys [installed original target stock timeline]} override]
  (let [module (get-in target [:fns owner :namespace-id])
        local? #(and module (= module (get-in target [:fns % :namespace-id])))
        same? (fn [id]
                (let [frame (installed id)
                      prior (cond-> frame
                              (= id lookup)
                              (update 3 (fn [rows]
                                          (mapv #(if (= override (:id %))
                                                   (assoc % :type-override-fn-id (get-in stock [:by-id override :type-override-fn-id]))
                                                   %) rows))))]
                  (and frame ((:root-only? @timeline) id) (migration/same-edn? prior (original id)))))]
    (loop [seen #{} remaining [owner]]
      (if-let [id (peek remaining)]
        (if (seen id)
          (recur seen (pop remaining))
          (do
            (prove! (same? id))
            (recur (conj seen id)
                   (into (pop remaining) (comp (keep :ref-fn-id) (filter local?)) (nth (installed id) 3)))))
        (do
          (prove! (every? seen [lookup selector producer name-list]))
          (sort seen))))))


(defn- installation
  [{:keys [histories root installed target] :as ctx} chain]
  (let [ids (map :id (mapcat #(nth (installed %) 3) chain))
        events (mapv #(revisions/single-root-event root (get-in histories [:binding %])) ids)
        captured (one (filter #(= [selector producer present] ((juxt :fn-id :ref-fn-id :slot-id) %)) events))]
    (prove! (and (uuid? (:change-id captured)) (pos-int? (:change-revision captured))
                 (every? #(= (select-keys captured stamp-keys) (select-keys % stamp-keys)) events)
                 (every? #(= (:fn-id %) (get-in target [:by-id (:binding-id %) :fn-id])) events)
                 (every? #(= 1 (count (get-in ctx [:projected %]))) ids)))
    captured))


(defn- type-result
  [plan {:keys [target stock histories root source]} stamp id prior]
  (let [declaration (revisions/single-root-event root (get-in histories [:fn id]))
        result (get-in stock [:fns id :return-type-fn-id])
        row (get-in stock [:fns result])
        matches? #(= id (:fn-id %))
        change (fn [rows key]
                 (let [current (one (filter #(= key (:id %)) rows))]
                   (prove! (= prior (:return-type-fn-id current)))
                   (revise-row rows current :return-type-fn-id result)))]
    (prove! (and declaration (= (:change-id stamp) (:change-id declaration)) (uuid? result) (= result (:id row))
                 (= prior (:return-type-fn-id declaration) (get-in target [:fns id :return-type-fn-id]))
                 (nil? (get-in target [:fns result])) (empty? (get-in histories [:fn result]))
                 (not-any? #(= result (:id %)) (:fn source))
                 (not-any? matches? (get-in plan [:additions :fn-version]))
                 (nil? (get-in plan [:mapping :return-type-origins id]))
                 (not-any? row [:name :namespace-id :input-type-fn-id :return-type-fn-id :org-id :base-fn-id])
                 (empty? (:parent-ids row))
                 (if (= id producer)
                   (= [:set [:graphden.input/nominal (str (ids/fn-id "core.refinements" :nullable-text))]]
                      (:constraint row))
                   (and (= (ids/primitive-fn-id :text) (:element-fn-id row)) (nil? (:constraint row))))))
    (-> plan
        (update-in [:changes :fn] change id)
        (update-in [:changes :fn-version] change (:id declaration))
        (update-in [:additions :fn] conj (select-keys row [:id :parent-ids :element-fn-id :constraint :anonymous-hash]))
        (update-in [:additions :fn-version] conj
                   (merge (select-keys declaration stamp-keys) (select-keys row [:element-fn-id :constraint :anonymous-hash])
                          {:id (migration/derived-id :dependency-type result (:id declaration)) :fn-id result}))
        (assoc-in [:mapping :return-type-origins id]
                  {:source-type-fn-id prior :target-type-fn-id result :source-versions {(:id declaration) prior}}))))


(defn- reader-rows
  [{:keys [graph stock target]} id]
  (let [rows (if (= id owner)
               (public-rows graph target)
               (remove #(get-in target [:by-id (:id %)]) (get-in stock [:bindings id])))]
    (prove! (if (= id owner)
              (= 9 (count rows))
              (every? #(and (= id (:fn-id %)) (seq (:scope-path %))
                            (not-any? % [:value-present :ref-fn-id :resolver-fn-id :type-override-fn-id])
                            (or (= "projection" (:expression-kind %))
                                (and (nil? (:expression-kind %)) (:public-root %)
                                     (#{"dependencies" "item" "present-names"} (:public-name %))))) rows)))
    (vec rows)))


(defn- update-members
  [plan {:keys [target stock member-events root]} stamp id]
  (let [input (get-in target [:fns id :input-type-fn-id])
        approved (get-in stock [:members input])
        fields (if (= id lookup) #{present (ids/slot-id lookup :item)} #{dependencies})
        members (filter #(fields (:slot-id %)) (get-in target [:members input]))]
    (prove! (= (count fields) (count members) (count (set (map :slot-id members)))))
    (reduce
      (fn [result {:keys [id slot-id] :as member}]
        (let [row (one (filter #(= id (:id %)) approved))
              prior (revisions/single-root-event root (member-events id))
              key (if (= slot-id dependencies) :input-default :position)
              value (key row)]
          (prove! (and prior (= slot-id (:slot-id row) (:slot-id prior))
                       (= (key member) (key prior)) (neg? (compare (:created-at prior) (:created-at stamp)))
                       (if (= :input-default key)
                         (and (nil? (:input-default member)) (= {:value nil} value))
                         (= #{0 1} (set [(:position member) value])))))
          (-> result
              (update-in [:additions :fn-slot] revise-row member key value)
              (update-in [:additions :fn-slot-version] conj
                         (merge (select-keys member [:fn-id :slot-id :position :input-default])
                                (select-keys stamp stamp-keys)
                                {:id (migration/derived-id :dependency-member id (:id stamp))
                                 :fn-slot-id id key value})))))
      plan (sort-by :id members))))


(defn- annotation-version
  [event stamp writer type-id]
  (merge event (select-keys stamp stamp-keys)
         {:id (migration/derived-id :dependency-annotation writer (:id stamp))
          :type-override-fn-id type-id}))


(defn- annotation-step
  [{:keys [histories root projected target stock]} writer stamp]
  (let [[prior current & more] (sort-by :created-at (projected writer))
        binding (revisions/single-root-event root (get-in histories [:binding writer]))
        row (get-in target [:by-id writer])
        type-id (:type-override-fn-id row)]
    (when (and binding current (empty? more) (uuid? type-id)
               (= writer (:input-binding-id prior)) (= (:fn-id row) (:fn-id prior))
               (= (:ref-fn-id row) (:ref-fn-id prior)) (uuid? (:ref-fn-id row)) (= "ref" (:expression-kind prior))
               (= sequence-id (:type-override-fn-id prior)) (= [dependencies] (:target-path prior))
               (= [owner] (get-in target [:fns (:fn-id row) :parent-ids]))
               (= type-id (get-in stock [:by-id writer :type-override-fn-id]))
               (= [:union :null [:list [:union :keyword :text]]] (get-in target [:fns type-id :constraint]))
               (neg? (compare (:created-at prior) (:created-at stamp)))
               (migration/same-edn? prior (migration/path-binding {} binding true))
               (migration/same-edn? current (annotation-version prior stamp writer type-id)))
      current)))


(defn installed-annotation
  "Recognize only the additional annotation generated at the original
   dependency installation. A public projection can start at that cut."
  [{:keys [target] :as ctx} id]
  (let [[row & more] (get-in target [:bindings id])]
    (when (and row (empty? more) (get-in ctx [:installed selector]) (= [owner] (get-in target [:fns id :parent-ids])))
      (try
        (annotation-step ctx (:id row) (installation ctx [selector]))
        (catch clojure.lang.ExceptionInfo error
          (when-not (= ::paths/unsupported (:type (ex-data error))) (throw error)))))))


(defn- inherited-annotation
  [{:keys [target stock projected root]} stamp id]
  (let [row (one (get-in target [:bindings id]))
        writer (:id row)
        event (revisions/single-root-event root (projected writer))
        type-id (get-in stock [:by-id writer :type-override-fn-id])
        shape [:union :null [:list [:union :keyword :text]]]
        signature (juxt :fn-id :scope-path :target-path :expression-kind :ref-fn-id)]
    (prove! (and event (neg? (compare (:created-at event) (:created-at stamp)))
                 (= [id [] [dependencies] "ref" (:ref-fn-id row)]
                    (signature row) (signature event) (signature (get-in stock [:by-id writer])))
                 (= sequence-id (:type-override-fn-id row) (:type-override-fn-id event))
                 (uuid? type-id) (= shape (get-in stock [:fns type-id :constraint]))
                 (nil? (get-in target [:fns type-id]))))
    {:edits {writer {:type-override-fn-id type-id}}
     :transition (annotation-version event stamp writer type-id)}))


(defn- inherited-type
  [plan {:keys [source histories stock]} stamp frames]
  (let [id (one (set (keep #(get-in % [:transition :type-override-fn-id]) frames)))
        row (select-keys (get-in stock [:fns id]) [:id :constraint :parent-ids])]
    (prove! (and (empty? (:parent-ids row)) (empty? (get-in histories [:fn id]))
                 (not-any? #(= id (:id %)) (:fn source))))
    (-> plan
        (update-in [:additions :fn] conj row)
        (update-in [:additions :fn-version] conj
                   (merge (select-keys stamp stamp-keys)
                          {:id (migration/derived-id :dependency-annotation-type id (:id stamp))
                           :fn-id id :constraint (:constraint row)})))))


(defn- dependency-frame
  [{:keys [target stock input-events] :as ctx} stamp override id]
  (let [input (get-in target [:fns id :input-type-fn-id])
        current (get-in target [:fns input :constraint])
        approved (get-in stock [:fns input :constraint])
        inherited? (= [owner] (get-in target [:fns id :parent-ids]))
        rows (if inherited? [] (reader-rows ctx id))
        added (when (= id selector)
                (one (filter #(= present (:slot-id %)) (get-in stock [:members input]))))
        changed? (not= current approved)]
    (prove! (and (uuid? input) (= input (get-in stock [:fns id :input-type-fn-id]))
                 (or (not inherited?)
                     (and (nil? current) (= 1 (count (second approved)))
                          (= (str dependencies) (ffirst (second approved)))))
                 (or (not added) (and (= 2 (:position added)) (nil? (:input-default added))
                                      (not-any? #(= present (:slot-id %)) (get-in target [:members input]))))
                 (or (not changed?)
                     (and approved (seq (input-events input))
                          (every? #(neg? (compare (:created-at %) (:created-at stamp))) (input-events input))))))
    (cond-> {:owner id :input input :events [stamp] :routes rows
             :adapter-stamps (zipmap (map :id rows) (repeat stamp))}
      inherited? (merge (inherited-annotation ctx stamp id))
      added (assoc :members [added])
      (= id lookup) (assoc :edits {override {:type-override-fn-id (get-in stock [:fns producer :return-type-fn-id])}})
      changed? (assoc :constraint approved
                      :input-revision (merge (select-keys stamp stamp-keys)
                                             {:id (migration/derived-id :dependency-input input (:id stamp))
                                              :fn-id input :constraint approved})))))


(defn replay-installed
  "Restore the installed dependency readers only at their common writer event.
   The earlier public declaration retains its original contract and default."
  [{:keys [target stock graph timeline] :as ctx} plan trusted install check]
  (if (some #(= [:rename-projection-required owner] ((juxt :code :id) %)) (:exceptions plan))
    (try
      (let [row (one (filter #(= [present] (:projection-path %)) (get-in target [:bindings lookup])))
            override (:id row)
            chain (installed-chain ctx override)
            stamp (installation ctx chain)
            children (sort (get-in graph [:children-by-fn owner]))
            issues (filter #(or (= [:rename-projection-required :fn owner] ((juxt :code :entity :id) %))
                                (= [:cross-reference-input :binding (:binding-id stamp)] ((juxt :code :entity :id) %)))
                           (:exceptions plan))]
        (prove! (and (= 2 (count children))
                     (every? #(and ((:root-only? @timeline) %)
                                   (= [owner] (get-in target [:fns % :parent-ids]))
                                   ((:installed ctx) %)
                                   (migration/same-edn? ((:installed ctx) %) ((:original ctx) %))) children)
                     (= 2 (count issues)) (= sequence-id (:type-override-fn-id row))
                     (= (get-in stock [:by-id override :type-override-fn-id]) (get-in stock [:fns producer :return-type-fn-id]))
                     (contains? (:cuts @timeline) (:created-at stamp)) (producer-shape? graph trusted)))
        (let [frames (mapv (partial dependency-frame ctx stamp override) (concat chain children))
              candidate (-> plan
                            (type-result ctx stamp name-list sequence-id)
                            (type-result ctx stamp producer nil)
                            (inherited-type ctx stamp frames)
                            (as-> current (reduce #(update-members %1 ctx stamp %2) current (cons owner children)))
                            (update-members ctx stamp lookup)
                            (install frames issues))]
          (if (check candidate chain) candidate plan)))
      (catch clojure.lang.ExceptionInfo error
        (if (= ::paths/unsupported (:type (ex-data error))) plan (throw error))))
    plan))
