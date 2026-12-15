(ns graphden.input.offline-query-parser
  "Restore the archived parser's named inputs through its native string readers."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.field-default :as defaults]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-readers :as readers]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private parser (ids/fn-id "core.strings" :parse-query-string))
(def ^:private query-params (ids/fn-id "app.branches" :_query-params))
(def ^:private string-slot (ids/slot-id parser :string))
(def ^:private blank (ids/fn-id "core.strings" :blank?))
(def ^:private coalesce-value (ids/slot-id (ids/fn-id "core.logic" :coalesce) :value))
(def ^:private split (ids/fn-id "core.strings" :str-split))
(def ^:private limit (ids/slot-id split :limit))


(defn- only
  [[one & more]]
  (when (empty? more) one))


(defn- physical-reads
  [sites]
  (when (and (seq sites)
             (every? #(and (seq (:uses %)) (empty? (:callbacks %)) (nil? (:item-id %))) sites))
    sites))


(defn- parser-readers
  [graph]
  (let [sites (readers/ownership graph parser)
        text (physical-reads (:string sites))
        limit-reader (only (physical-reads (:limit sites)))
        native (into #{} (map #(routes/native-reader-slots graph %)) text)]
    (when (and (= #{:string :limit} (set (keys sites)))
               (= 2 (count text)) (= #{#{(ids/slot-id blank :string)} #{coalesce-value}} native)
               (= limit (:slot-id limit-reader))
               (= #{limit} (routes/native-reader-slots graph limit-reader)))
      {:string text :limit [limit-reader]})))


(defn- projection
  [owner slot {:keys [uses slot-id]}]
  {:id (migration/derived-id :archived-query-parser-input owner uses slot-id)
   :fn-id owner :scope-path uses :target-path [slot-id] :expression-kind "projection"
   :projection-scope-path [] :projection-path [slot] :value-present false})


(defn- member-claim
  [index owner stamp slot rows]
  (let [input (get-in index [:fns owner :input-type-fn-id])
        members (get-in index [:members input])
        label (get-in index [:fields slot :name])]
    (when (and input (string? label)
               (not-any? #(= label (get-in index [:fields (:slot-id %) :name])) members))
      {:owner owner :name label :stamp stamp :reads rows
       :member {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot}
       :position (inc (reduce max -1 (keep :position members)))})))


(defn- validated-readers?
  [claims index]
  (try
    (doseq [row (mapcat :reads claims)]
      (inputs/validate-row! (assoc index :bindings (:by-id index)) row))
    true
    (catch clojure.lang.ExceptionInfo error
      (when-not (= :input/invalid-row (:type (ex-data error)))
        (throw error)))))


(defn- install-members
  [source plan claims]
  (ordinary/install-group source plan claims (partial validated-readers? claims)))


(defn- with-string-default
  [source plan members]
  (let [members (into {} (map (juxt :id identity)) members)
        versions (group-by :fn-slot-id (get-in plan [:additions :fn-slot-version]))
        rows (filterv (comp members :id) (get-in plan [:additions :fn-slot]))
        replace (fn [id-key rows]
                  (mapv #(cond-> % (members (id-key %)) (assoc :input-default {:value nil})) rows))]
    (when (and (= (set (vals members)) (set rows))
               (not-any? (comp members :id) (:fn-slot source))
               (every? (fn [row]
                         (let [version (only (versions (:id row)))
                               shape (juxt :fn-id :slot-id :position :org-id :input-default)]
                           (and version (nil? (:deleted-at version)) (nil? (:input-default row))
                                (= (shape row) (shape version)))))
                       rows))
      (-> plan
          (update-in [:additions :fn-slot] (partial replace :id))
          (update-in [:additions :fn-slot-version] (partial replace :fn-slot-id))))))


(defn- add-parser-inputs
  [source plan index stamp sites heirs]
  (let [members (mapv (fn [owner]
                        (let [input (get-in index [:fns owner :input-type-fn-id])]
                          (only (filter #(= string-slot (:slot-id %)) (get-in index [:members input])))))
                      heirs)
        limit-claim (member-claim index parser stamp limit (mapv (partial projection parser limit) (:limit sites)))
        rows (mapv (partial projection parser string-slot) (sort-by :uses (:string sites)))]
    (when (and (every? some? members)
               (= [defaults/nullable-text-id false (ids/slot-id blank :string)]
                  ((juxt :type-fn-id :required :source-slot-id) (get-in index [:fields string-slot]))))
      (when-let [candidate (install-members source plan [limit-claim])]
        (let [projected (reduce (fn [current row]
                                  (ordinary/append-archived-projection
                                    current (ordinary/index-target source current) stamp row))
                                candidate rows)
              installed (get-in projected [:mapping :binding-origins])]
          (when (every? (fn [{:keys [id fn-id scope-path target-path]}]
                          (= id (installed [[fn-id scope-path] target-path]))) rows)
            (with-string-default source projected members)))))))


(defn- checked-analysis
  [index owner trusted]
  (try
    (:analysis (compile/compile-stored (view/collect-frozen owner index) owner trusted))
    (catch clojure.lang.ExceptionInfo error
      (when-not (contains? #{"input" "types" "compile"} (some-> (ex-data error) :type namespace))
        (throw error)))))


(defn- query-claims
  [source plan {:keys [graph cuts latest]} with-original trusted stamp]
  (let [target-at (revisions/structured-target-at source plan)
        claim (fn [cut]
                (let [index (ordinary/index-target (target-at cut) {})
                      args (get-in (checked-analysis index query-params trusted) [:public-input :routes])
                      sites (with-original #(readers/ownership (graph cut) query-params))]
                  (mapv (fn [[field label]]
                          (let [{:keys [uses slot-id callbacks item-id] :as site} (only (get sites field))
                                route (get args label)]
                            (when (and site (seq uses) (empty? callbacks) (nil? item-id)
                                       (= :input-field (:kind route)) (:whole-bindable? route)
                                       (= [[query-params uses] [slot-id]] (:address route)))
                              (member-claim index query-params stamp slot-id [(projection query-params slot-id site)]))))
                        [[:request [:string :coll :request]] [:default [:string :default]]])))
        expected (claim latest)
        active (subseq cuts >= (:change-revision stamp))]
    (when (and (seq active) (every? some? expected) (every? #(= expected (claim %)) (butlast active)))
      expected)))


(defn- checked-family?
  [source plan {:keys [graph cuts births]} with-original trusted heirs]
  (let [target-at (revisions/structured-target-at source plan)]
    (every? (fn [cut]
              (let [index (ordinary/index-target (target-at cut) {})
                    original (graph cut)]
                (every? (fn [owner]
                          (let [old (with-original #(:accepted (surface/surface-names owner original)))
                                analysis (checked-analysis index owner trusted)
                                fields (get-in analysis [:public-input :root :fields])]
                            (and analysis (= old (into #{} (map :name) fields)))))
                        (filter #(<= (births %) cut) heirs))))
            (subseq cuts >= (births parser)))))


(defn replay
  [source plan {:keys [graph latest cuts births] :as history} with-original trusted]
  (let [pending (some #(= [:rename-projection-required parser] ((juxt :code :id) %)) (:exceptions plan))]
    (or (when (and pending (births parser) (= 1 (count (:branch source))) (empty? (:branch-merge source)))
          (let [original (graph latest)
                heirs (filterv #(some #{parser} (lookups/inheritance-chain* % original)) (keys (:fn-map original)))
                stamps (group-by :fn-id (:fn-version source))
                birth #(first (sort-by :change-revision (stamps %)))
                sites (with-original #(parser-readers original))]
            (when (and sites (= (births parser) (:change-revision (birth parser)))
                       (with-original #(every? (fn [cut] (= sites (parser-readers (graph cut))))
                                               (subseq cuts >= (births parser) < latest))))
              (let [index (ordinary/index-target source plan)]
                (when-let [parser-plan (add-parser-inputs source plan index (birth parser) sites heirs)]
                  (let [completed (if-let [stamp (birth query-params)]
                                    (when-let [claims (query-claims source parser-plan history with-original trusted stamp)]
                                      (install-members source parser-plan claims))
                                    parser-plan)]
                    (when (and completed (every? births heirs)
                               (checked-family? source completed history with-original trusted heirs))
                      ;; The Ring initializer still needs its original absent request behavior.
                      (let [verified (disj (set heirs) query-params)]
                        (update completed :exceptions
                                #(filterv (fn [{:keys [code id]}]
                                            (not (and (= code :rename-projection-required) (verified id)))) %))))))))))
        plan)))
