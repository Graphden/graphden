(ns graphden.input.offline-registry-hub
  "Restore the archived Registry hub requests at their original readers."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.field-default :as defaults]
    [graphden.input.migration :as migration]
    [graphden.input.offline-form-aliases :as form-aliases]
    [graphden.input.offline-form-captures :as forms]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private base (ids/fn-id "app.registry" :_hub-base))
(def ^:private push-response (ids/fn-id "app.registry" :_hub-push-response))
(def ^:private http-request (ids/fn-id "web.http-client" :http-request))
(def ^:private headers (ids/slot-id http-request :headers))


(defn- only
  [[one & more]]
  (when (empty? more) one))


(defn- projection
  [writer owner scope target field]
  {:id (migration/derived-id :archived-hub-request-reader writer scope target)
   :fn-id owner :scope-path scope :target-path target :expression-kind "projection"
   :projection-scope-path [] :projection-path [field] :value-present false})


(defn- valid-reader?
  [row index]
  (try
    (inputs/validate-row! (assoc index :bindings (:by-id index)) row)
    true
    (catch clojure.lang.ExceptionInfo error
      (when-not (= :input/invalid-row (:type (ex-data error)))
        (throw error)))))


(defn- base-reader
  [graph owner writer]
  (let [reader (only (:readers (routes/supplied-reader-ownership graph owner :hub-url)))]
    (when (and reader (= (:slot-id writer) (:slot-id reader)) (= :source (:name reader))
               (nil? (:item-id reader)) (empty? (:callbacks reader)) (= 1 (count (:uses reader))))
      reader)))


(defn- restore-url
  [source plan history with-original]
  (let [target (ordinary/index-target source plan)
        alias (ids/slot-id base :hub-url)
        field (get-in target [:fields alias])
        slot (:source-slot-id field)
        id (when slot (ids/binding-id base slot))
        writer (only (filter #(= id (:id %)) (:binding source)))
        stamp (only (filter #(= id (:binding-id %)) (:binding-version source)))
        stored (get-in target [:by-id id])
        input (get-in target [:fns base :input-type-fn-id])
        graph ((:graph history) (:latest history))]
    (if (and writer stamp input
             (false? (:value-present writer))
             (not-any? some? (map writer [:ref-fn-id :value :resolver-fn-id :terminal :required :description
                                          :list-closed :list-append]))
             (= [base [] [slot] nil false] (mapv stored [:fn-id :scope-path :target-path :expression-kind :value-present]))
             (= [alias] (into [] (comp (map :slot-id) (filter #{alias})) (get-in target [:members input])))
             (= (:type-fn-id field) (get-in target [:fields slot :type-fn-id])
                (:type-override-fn-id writer) (:type-override-fn-id stamp) (:type-override-fn-id stored))
             (false? (:required field))
             (some #(= [:cross-reference-input id] ((juxt :code :id) %)) (:exceptions plan)))
      (or (with-original
            #(when-let [reader (base-reader graph base writer)]
               (when (revisions/same-readers? history base writer reader base-reader)
                 (let [row (projection id base (:uses reader) [slot] alias)]
                   (when-let [candidate (form-aliases/install plan target stored alias stamp {:input-binding [row]})]
                     (when (valid-reader? row (ordinary/index-target source candidate))
                       candidate))))))
          plan)
      plan)))


(defn- header-reader
  [graph owner writer]
  (let [origins (:readers-by-origin (routes/literal-reader-index graph owner writer {}))
        reader (only (mapcat val (filter (fn [[origin _]] (= (:id writer) (:binding-id origin))) origins)))]
    (when (and (= headers (:slot-id reader)) (= :headers (:name reader))
               (nil? (:item-id reader)) (= 1 (count (:uses reader))) (= 1 (count (:callbacks reader)))
               (= #{headers} (routes/native-reader-slots graph reader)))
      reader)))


(defn- header-literal?
  [row]
  (and (true? (:value-present row)) (= {:Content-Type "application/edn"} (:value row))
       (not-any? some? (map row [:ref-fn-id :resolver-fn-id :type-override-fn-id :required :terminal]))))


(defn- normalize-header
  [id rows]
  (mapv (fn [row] (cond-> row (= id (:input-binding-id row (:id row))) (update :value update-keys name))) rows))


(defn- restore-headers
  [source plan history with-original trusted]
  (let [id (ids/binding-id push-response headers)
        graph ((:graph history) (:latest history))
        writer (get-in graph [:binding-by-fn-slot [push-response headers]])
        stamps (sort-by :change-revision (filter #(= id (:binding-id %)) (:binding-version source)))
        target (ordinary/index-target source plan)
        stored (get-in target [:by-id id])
        stored-versions (filterv #(= id (:input-binding-id %)) (get-in plan [:additions :input-binding-version]))
        input (get-in target [:fns push-response :input-type-fn-id])
        signature (:signature (trusted http-request))]
    (if (and writer (= id (:id writer) (:id stored)) input (seq stamps)
             (header-literal? writer) (header-literal? stored)
             (every? header-literal? (concat stamps stored-versions))
             (= (set (map :id stamps)) (set (map :id stored-versions)))
             (= "value" (:expression-kind stored)) (= [headers] (:target-path stored)) (empty? (:scope-path stored))
             (= http-request (:fn-id signature)) (= #{:network} (:effects signature))
             (= [:map :text :text] (get-in signature [:args :headers]))
             (= headers (get-in signature [:physical-abi :arguments :headers :field-id]))
             (some #(= [:cross-reference-input id] ((juxt :code :id) %)) (:exceptions plan)))
      (or (with-original
            #(when-let [reader (header-reader graph push-response writer)]
               (when (revisions/same-readers? history push-response writer reader header-reader)
                 (let [row (projection id push-response (:uses reader) [headers] headers)
                       claim {:owner push-response :writer id :stamp (first stamps) :name "headers"
                              :reads [row]
                              :position (inc (reduce max -1 (keep :position (get-in target [:members input]))))
                              :member {:id (ids/fn-slot-id input headers) :fn-id input :slot-id headers}}]
                   ;; The authenticated native HTTP boundary names keyword keys before sending.
                   (when-let [candidate (ordinary/install-group source plan [claim] (partial valid-reader? row))]
                     (-> candidate
                         (update-in [:additions :input-binding] (partial normalize-header id))
                         (update-in [:additions :input-binding-version] (partial normalize-header id))))))))
          plan)
      plan)))


(defn replay-captures
  [source plan history with-original trusted]
  (let [registry (partial ids/fn-id "app.registry")
        roots (into [base push-response] (map registry) [:_hub-fetch-response :hub-fetch-bundle :hub-push-bundle!])
        restored (ordinary/replay-reachable-value-captures source plan history with-original trusted roots)
        url (restore-url source restored history with-original)]
    (restore-headers source url history with-original trusted)))


(defn- named-readers
  [graph owner]
  (when-let [{:keys [entries markers profiles]} (forms/public-arguments graph owner)]
    (let [readers (into {} (map (fn [field] [field (:readers (routes/supplied-reader-ownership graph owner field))]))
                        (keys markers))
          keys-by-field (into {} (map (fn [[field marker]]
                                       [field (set (keys (surface/translate-arguments entries {field marker})))]))
                              markers)
          checks (into {} (mapcat (fn [[field sites]] (map #(vector % field) sites))) readers)
          valid? (fn [[supplied translated]]
                   (let [{:keys [complete? reads]} (routes/forwarding-origin-index graph owner translated)
                         observed (filter #(contains? checks (:reader %)) reads)]
                     (and complete? (= (frequencies (keys checks)) (frequencies (map :reader observed)))
                          (every? (fn [{:keys [reader origin]}]
                                    (let [field (checks reader)]
                                      (if (contains? supplied field)
                                        (and (= :supplied (:kind origin)) ((keys-by-field field) (:input-key origin))
                                             (identical? (get supplied field) (:value origin)))
                                        (= :absent (:kind origin))))) observed))))]
      (when (and (seq profiles) (every? seq (vals readers))
                 (= (count checks) (reduce + (map count (vals readers))))
                 (every? valid? profiles))
        readers))))


(defn- physical-path
  [lists base-site reader]
  (when (and (seq (:uses reader)) (nil? (:item-id reader)))
    (let [[scope [field]] (scoped/replay-address lists [(:uses reader) [(:slot-id reader)]])]
      (if (= (select-keys base-site [:fn-id :slot-id :name]) (select-keys reader [:fn-id :slot-id :name]))
        (when (= (peek scope) (first (:uses base-site)))
          [(pop scope) [(ids/slot-id base :hub-url)]])
        [scope [field]]))))


(defn- public-reader
  [projections owner [scope fields]]
  (loop [address [[owner scope] fields]
         visited #{}]
    (when-not (visited address)
      (if-let [source (projections address)]
        (recur source (conj visited address))
        (when (= owner (ffirst address))
          [(second (first address)) (second address)])))))


(defn- checked-analysis
  [index owner trusted]
  (try
    (:analysis (compile/compile-stored (view/collect-frozen owner index) owner trusted))
    (catch clojure.lang.ExceptionInfo error
      (when-not (contains? #{"input" "types" "compile"} (some-> (ex-data error) :type namespace))
        (throw error)))))


(defn- named-paths
  [analysis names]
  (let [leaves (filter (fn [[_ route]] (= :input-field (:kind route))) (get-in analysis [:public-input :routes]))
        whole-arguments (filter (fn [[label _]] (names (peek label))) leaves)
        child? (fn [[label [scope fields]] [parent {:keys [address whole-bindable?]}]]
                 (let [[parent-scope parent-fields] address]
                   (and whole-bindable? (= scope parent-scope) (< (count parent-fields) (count fields))
                        (< (count parent) (count label))
                        (= parent-fields (subvec fields 0 (count parent-fields)))
                        (= parent (subvec label 0 (count parent))))))]
    (when (every? (fn [[label route]]
                    (or (names (peek label))
                        (some #(child? [label (:address route)] %) whole-arguments)))
                  leaves)
      (reduce (fn [m [label {[[_ scope] fields] :address}]]
                (update m (peek label) (fnil conj #{}) [scope fields]))
              {} whole-arguments))))


(defn- claims
  [source target-at history with-original trusted owner stamp cut]
  (let [index (ordinary/index-target (target-at cut) {})
        analysis (checked-analysis index owner trusted)
        projections (into {} (map (juxt :from :source)) (:projections analysis))
        graph ((:graph history) cut)
        names (with-original #(:accepted (surface/surface-names owner graph)))
        paths (when (seq names) (named-paths analysis names))
        alias (ids/slot-id base :hub-url)
        source-slot (get-in index [:fields alias :source-slot-id])
        writer (get-in graph [:binding-by-fn-slot [base source-slot]])
        appended (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
        lists (scoped/list-uses source (:by-id index) appended (get-in source [:branch 0 :id]))
        input (get-in index [:fns owner :input-type-fn-id])
        members (get-in index [:members input])
        position (inc (reduce max -1 (keep :position members)))
        physical (when (and analysis writer)
                   (with-original
                     #(when-let [base-site (base-reader graph base writer)]
                        (when-let [readers (named-readers graph owner)]
                          (update-vals readers
                                       (fn [sites]
                                         (into #{}
                                               (map (fn [reader]
                                                      (when-let [path (physical-path lists base-site reader)]
                                                        (public-reader projections owner path))))
                                               sites)))))))]
    (when (and input (seq physical) (= paths physical))
      (mapv (fn [[field addresses]]
              (let [slots (sort (into #{} (map (comp first second)) addresses))
                    slot (first slots)
                    field-info #(select-keys (get-in index [:fields %]) [:name :type-fn-id :required :org-id])
                    info (field-info slot)
                    branch? (= :branch field)]
                (when (and (= (name field) (:name info)) (every? #(= info (field-info %)) slots)
                           (not-any? #(= (:name info) (get-in index [:fields (:slot-id %) :name])) members)
                           (or (not branch?)
                               (= [defaults/nullable-text-id false] ((juxt :type-fn-id :required) info))))
                  {:owner owner :name (name field) :stamp stamp :position position
                   :member (cond-> {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot}
                             branch? (assoc :input-default {:value nil}))
                   :reads (mapv (fn [[scope path]] (projection owner owner scope path slot)) (sort addresses))})))
            (sort-by key physical)))))


(defn- closed-surface?
  [owner fields trusted index]
  (when-let [{:keys [closures public-input]} (checked-analysis index owner trusted)]
    (and (not-any? (comp seq :external-captures) (vals closures))
         (= fields (into #{} (map :name) (get-in public-input [:root :fields]))))))


(defn- historical-claims
  [source plan history with-original trusted owner]
  (when-let [stamp (first (sort-by :change-revision (filter #(= owner (:fn-id %)) (:fn-version source))))]
    (let [cuts (subseq (:cuts history) >= (:change-revision stamp))
          target-at (revisions/structured-target-at source plan)
          draft (partial claims source target-at history with-original trusted owner stamp)
          latest (draft (:latest history))]
      (when (and (seq latest) (every? some? latest) (every? #(= latest (draft %)) (butlast cuts)))
        {:owner owner :claims latest :cuts cuts :fields (set (map (comp keyword :name) latest))}))))


(defn- restore-names
  [source plan history with-original trusted owner]
  (or (when-let [{:keys [claims cuts fields]} (historical-claims source plan history with-original trusted owner)]
        (when-let [candidate (ordinary/install-group
                               source plan claims
                               (fn [target] (every? #(valid-reader? % target) (mapcat :reads claims))))]
          (let [target-at (revisions/structured-target-at source candidate)]
            (when (every? #(closed-surface? owner fields trusted (ordinary/index-target (target-at %) {})) cuts)
              candidate))))
      plan))


(defn replay
  [source plan history with-original trusted]
  (let [restored (replay-captures source plan history with-original trusted)
        roots (mapv (partial ids/fn-id "app.registry")
                    [:_hub-fetch-response :_hub-push-response :hub-fetch-bundle :hub-push-bundle!])]
    (reduce #(restore-names source %1 history with-original trusted %2) restored roots)))
