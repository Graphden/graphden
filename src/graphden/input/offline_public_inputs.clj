(ns graphden.input.offline-public-inputs
  "Recover public input names and shared reads at the package revision.
   Storage, binding and execution use
   the complete reference path and field identity."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-aliases :as aliases]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.rows :as rows]
    [graphden.input.source-env-routes :as env]))


(defn- fields
  [analysis]
  (for [[path route] (get-in analysis [:public-input :routes])
        :when (and (= :input-field (:kind route)) (= 1 (count (second (:address route)))))]
    (assoc (select-keys route [:address :type :required :required-now? :whole-bindable?]) :path path)))


(defn- index-ports
  [entries]
  (let [ports (into {} (map (juxt :slot-id :ext-name)) entries)]
    (when (and (seq entries) (= (count entries) (count ports) (count (set (vals ports))))
               (every? uuid? (keys ports)) (every? simple-keyword? (vals ports))
               (not-any? :captured? entries))
      ports)))


(defn labels
  "Never collapse multiple uses of one physical field. A local field must
   already have its public name and a record must retain its entire subtree."
  [owner ports analysis]
  (let [routes (fields analysis)
        by-slot (into {} (map (fn [{[_ [id]] :address :as route}] [id route])) routes)]
    (when (and (uuid? owner) (= :checked (:status analysis))
               (= (count ports) (count (set (vals ports))))
               (every? simple-keyword? (vals ports))
               (= (count ports) (count routes) (count by-slot))
               (= (set (keys ports)) (set (keys by-slot)))
               (every? (fn [[id {[[root via] target] :address :keys [path whole-bindable?]}]]
                         (and (= owner root) whole-bindable? (= target [id])
                              (if (seq via)
                                (and (= (inc (count via)) (count path)) (rows/public-name? (name (ports id))))
                                (= path [(ports id)]))))
                       by-slot))
      (into []
            (keep (fn [[id {[[_ via] target] :address}]]
                    (when (seq via)
                      {:id (migration/derived-id :public-root owner via target)
                       :fn-id owner :scope-path via :target-path target
                       :public-root true :public-name (name (ports id)) :value-present false})))
            (sort-by key by-slot)))))


(defn- shared-readers
  "Only the original compiler can establish whether distinct occurrences
   were supplied by one argument. Lower that evidence to explicit projections
   whose scope is the public call, leaving nested callers independent."
  [owner ports analysis {:keys [original uses]}]
  (let [groups (group-by (comp first second :address) (fields analysis))
        links (into {} (map (juxt :from :source)) (:projections analysis))]
    (when (and original (= :checked (:status analysis))
               (= (set (keys groups)) (set (keys ports))) (some next (vals groups)))
      (into []
            (mapcat
              (fn [[slot routes]]
                (let [[leader & readers] (sort-by :path routes)
                      [[_ source] path] (:address leader)
                      sites (:readers (env/supplied-reader-ownership original owner (ports slot)))
                      targets (set (map (partial aliases/terminal links uses owner) sites))]
                  (paths/prove! (and (= targets (set (map :address routes)))
                                     (= (count routes) (count targets))
                                     (every? :whole-bindable? routes)
                                     (apply = (map #(dissoc % :path :address) routes))
                                     (every? (fn [{[[root via] target] :address :keys [path]}]
                                               (and (= owner root) (= [slot] target) (seq via)
                                                    (= (inc (count via)) (count path)))) routes)))
                  (for [{[[_ via] target] :address} readers]
                    {:id (migration/derived-id :public-reader owner via target)
                     :fn-id owner :scope-path via :target-path target
                     :public-root true :value-present false :expression-kind "projection"
                     :projection-scope-path source :projection-path path}))))
            (sort-by key (filter (comp next val) groups))))))


(defn- propose
  [target owner trusted ports evidence]
  (try
    (let [frozen (view/collect-frozen owner target)
          analyze #(:analysis (compile/analyze-stored % owner trusted))
          before (when (every? (:fields frozen) (keys ports)) (analyze frozen))
          readers (shared-readers owner ports before evidence)
          frame (if (seq readers) (update frozen :bindings into (map (juxt :id identity)) readers) frozen)
          projected (if (seq readers) (analyze frame) before)
          markers (labels owner ports projected)
          additions (when (seq markers) (into markers readers))
          existing (set (map (juxt :scope-path :target-path) (get-in target [:bindings owner])))]
      (when (and (seq additions)
                 (not-any? #(or (get-in target [:by-id (:id %)])
                                (existing [(:scope-path %) (:target-path %)])) additions))
        (let [after (analyze (update frozen :bindings into (map (juxt :id identity)) additions))
              expected (set (map (fn [{[_ [id]] :address :as route}]
                                   (assoc route :path [(ports id)])) (fields projected)))]
          (when (and (= :checked (:status after)) (= expected (set (fields after)))
                     (= (set (vals ports)) (set (map :name (get-in after [:public-input :root :fields])))))
            additions))))
    (catch clojure.lang.ExceptionInfo error
      (when-not (or (= ::paths/unsupported (:type (ex-data error)))
                    (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"} (some-> error ex-data :type namespace)))
        (throw error)))))


(defn- candidate
  [target original latest stamp]
  (let [owner (:fn-id stamp)
        definition (get-in target [:fns owner])
        members (get-in target [:members (:input-type-fn-id definition)])]
    (when (and (= latest (:change-revision stamp)) (nil? (:deleted-at stamp))
               (:name definition) (:namespace-id definition) (nil? (:org-id definition))
               (seq (:parent-ids definition)) (seq members)
               (some :ref-fn-id (get-in target [:bindings owner]))
               (not-any? :public-name (get-in target [:bindings owner])))
      (let [ports (index-ports (surface/public-free-entries owner original))
            local (set (map :slot-id members))]
        (when (and (seq ports) (not-every? local (keys ports))
                   (= (set (vals ports)) (:accepted (surface/surface-names owner original))))
          ports)))))


(defn replay
  [source plan history trusted]
  (let [target (ordinary/index-target source plan)
        latest (:latest history)
        original ((:graph history) latest)
        evidence {:original original
                  :uses (scoped/list-uses source (:by-id target)
                                          (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                          (get-in source [:branch 0 :id]))}]
    (reduce
      (fn [plan [owner [stamp & older]]]
        (if-let [ports (when-not older (candidate target original latest stamp))]
          (let [additions (propose target owner trusted ports evidence)]
            (if (seq additions)
              (-> plan
                  (update-in [:additions :input-binding] into additions)
                  (update-in [:additions :input-binding-version] into (map (partial ordinary/projection-version stamp) additions)))
              plan))
          plan))
      plan (sort-by key (group-by :fn-id (:fn-version source))))))
