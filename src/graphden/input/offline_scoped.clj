(ns graphden.input.offline-scoped
  "Find stored scoped paths for lexical literals using the original reader trace."
  (:require
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.sync :as sync]
    [graphden.packages.type-seed :as seed]
    [graphden.types.core :as types]))


(defn- literal?
  [binding]
  (and (bindings/value-binding? binding)
       (not-any? some? (map binding [:resolver-fn-id :list-append :list-closed :terminal]))))


(defn- reader-address
  [graph index binding]
  (when (:complete? index)
    (let [[reader & others]
          (into #{}
                (mapcat (fn [[origin readers]]
                          (when (= (:id binding) (:binding-id origin)) readers)))
                (:readers-by-origin index))
          {:keys [uses callbacks slot-id fn-id]} reader]
      (when (and reader (empty? others) (seq uses) (empty? callbacks)
                 (= slot-id (:slot-id binding))
                 (= #{slot-id} (routes/native-reader-slots graph reader))
                 (routes/writer-at-native-read? index (:id binding) reader))
        [uses [slot-id] fn-id]))))


(defn- historical-identity
  [row versions]
  (let [keys [:fn-id :slot-id :ref-fn-id :type-override-fn-id :value-present :list-append :list-closed]
        identity (select-keys row keys)
        stamps (map :change-revision versions)]
    (when (and (seq versions) (every? pos-int? stamps)
               (every? #(and (= identity (select-keys % keys)) (nil? (:deleted-at %))) versions))
      (reduce min stamps))))


(defn- stable-path?
  [{:keys [graph bindings-by-id versions versions-by-field root-branch]} binding [uses [slot-id] reader]]
  (let [writer-versions (versions (:id binding))
        birth (historical-identity binding writer-versions)]
    (and birth
         (every? literal? writer-versions)
         (some #(and (= root-branch (:branch-id %)) (= birth (:change-revision %))) writer-versions)
         (not-any? (fn [version]
                     (or (bindings/value-binding? version) (bindings/ref-binding? version)
                         (bindings/list-binding? version)))
                   (mapcat #(versions-by-field [% slot-id]) (lookups/inheritance-chain* reader graph)))
         (every? (fn [id]
                   (let [{:keys [fn-id slot-id ref-fn-id] :as edge} (bindings-by-id id)
                         history (versions id)
                         first-revision (when ref-fn-id (historical-identity edge history))]
                     (and first-revision (<= first-revision birth)
                          (some #(and (= root-branch (:branch-id %)) (= first-revision (:change-revision %))) history)
                          (every? #(= id (:binding-id %)) (versions-by-field [fn-id slot-id])))))
                 uses))))


(defn- literal-addresses
  [source literals]
  (let [[root & other-roots] (filter #(nil? (:base-branch-id %)) (:branch source))
        branch-ids (into #{} (map :id) (:branch source))]
    (when (and root (empty? other-roots) (empty? (:branch-merge source))
               (every? #(contains? branch-ids (:branch-id %)) (:binding-version source)))
      (let [graph (lookups/build-lookups {:fns (:fn source) :slots (:slot source) :fn-slots (:fn-slot source)
                                          :bindings (:binding source) :list-items (:binding-list-item source)})
            candidates (set (map :fn-id literals))
            descendants (reduce (fn [owners {:keys [id]}]
                                  (reduce #(update %1 %2 (fnil conj []) id)
                                          owners (filter candidates (lookups/inheritance-chain* id graph))))
                                {} (:fn source))
            index (memoize (fn [id]
                             (select-keys (routes/origin-cell-index graph id)
                                          [:complete? :readers-by-origin :graph :owner])))
            context {:graph graph :bindings-by-id (into {} (map (juxt :id identity)) (:binding source))
                     :versions (group-by :binding-id (:binding-version source))
                     :versions-by-field (group-by (juxt :fn-id :slot-id) (:binding-version source))
                     :root-branch (:id root)}]
        (into {}
              (keep (fn [{:keys [id fn-id] :as binding}]
                      (try
                        (when-let [address (reader-address graph (index fn-id) binding)]
                          (when (and (stable-path? context binding address)
                                     (every? #(= address (reader-address graph (index %) binding))
                                             (remove #{fn-id} (descendants fn-id))))
                            [id (subvec address 0 2)]))
                        (catch clojure.lang.ExceptionInfo _ nil))))
              literals)))))


(defn- seed-packages!
  [{:keys [fn-defs base-fn-defs] :as packages}]
  (let [base (mapv (fn [[name definition]] (assoc definition :name name)) base-fn-defs)
        expanded (:fn-defs (parse/prepare-module fn-defs (sync/compute-all-fn-name-ids packages) base-fn-defs))]
    (sync/register-type-aliases! fn-defs)
    (seed/seed! base)
    (seed/seed! fn-defs)
    (seed/assert-callable-returns! expanded (seed/seed! expanded))))


(defn addresses
  "Replay a literal at one unchanged reference path. Require the exact same
   native reader for every definition inheriting the writer."
  [source cross-references packages]
  (when-let [literals (seq (filter #(and (cross-references (:id %)) (literal? %)) (:binding source)))]
    (binding [types/*type-aliases-override* (atom {})
              registry/*rich-types-override* (atom {:by-id {} :by-name {}})
              registry/*per-org-rich-override* (atom {})]
      (when packages (seed-packages! packages))
      (literal-addresses source literals))))
