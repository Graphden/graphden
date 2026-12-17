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
