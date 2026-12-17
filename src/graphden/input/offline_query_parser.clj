(ns graphden.input.offline-query-parser
  "Restore the archived parser's named inputs through its native string readers."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.callback-map :as callback-map]
    [graphden.input.callback-storage :as callback-storage]
    [graphden.input.compile :as compile]
    [graphden.input.field-default :as defaults]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-readers :as readers]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.types.nominal :as nominal]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private parser (ids/fn-id "core.strings" :parse-query-string))
(def ^:private query-params (ids/fn-id "app.branches" :_query-params))
(def ^:private string-slot (ids/slot-id parser :string))
(def ^:private blank (ids/fn-id "core.strings" :blank?))
(def ^:private coalesce-value (ids/slot-id (ids/fn-id "core.logic" :coalesce) :value))
(def ^:private split (ids/fn-id "core.strings" :str-split))
(def ^:private limit (ids/slot-id split :limit))
(def ^:private getter (ids/fn-id "core.collections" :get))
(def ^:private constant (ids/fn-id "core.logic" :const))
(def ^:private ring-shape (ids/fn-id "web.ring-adapter" :ring-request-shape))
(def ^:private ring-query (ids/fn-id "web.ring-adapter" :ring-query-string))
(def ^:private ring-field (ids/fn-id "web.ring-adapter" :ring-request-field))
(def ^:private ring-holder (ids/fn-id "web.ring-adapter" :ring-request))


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


(defn- string-projection
  [{:keys [uses slot-id] :as reader}]
  (assoc (projection parser string-slot reader)
         :id (migration/derived-id :forwarded-field parser uses slot-id)))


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
        replacement (fn [id-key rows]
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
          (update-in [:additions :fn-slot] (partial replacement :id))
          (update-in [:additions :fn-slot-version] (partial replacement :fn-slot-id))))))


(defn- add-parser-inputs
  [source plan index stamp sites heirs]
  (let [members (mapv (fn [owner]
                        (let [input (get-in index [:fns owner :input-type-fn-id])]
                          (only (filter #(= string-slot (:slot-id %)) (get-in index [:members input])))))
                      heirs)
        limit-claim (member-claim index parser stamp limit (mapv (partial projection parser limit) (:limit sites)))
        rows (mapv string-projection (sort-by :uses (:string sites)))]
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


(defn- original-binding
  [graph owner slot expected]
  (let [row (only (get-in graph [:bindings-by-fn owner]))
        columns [:ref-fn-id :value-present :value :type-override-fn-id]]
    (when (and (= owner (:fn-id row)) (= slot (:slot-id row))
               (= (ids/binding-id owner slot) (:id row))
               (= expected (mapv row columns))
               (not-any? some? (map row [:org-id :resolver-fn-id :terminal :required :list-closed :list-append])))
      row)))


(defn- query-lookup
  [graph request]
  (let [key-slot (ids/slot-id getter :key)
        coll-slot (ids/slot-id getter :coll)
        value-slot (ids/slot-id constant :value)
        entry (original-binding graph query-params string-slot [ring-query false nil nil])
        key (original-binding graph ring-query key-slot [nil true :query-string nil])
        read-coll (original-binding graph ring-field coll-slot [ring-holder false nil ring-shape])
        holder (original-binding graph ring-holder value-slot [nil false nil ring-shape])]
    (when (and entry key read-coll holder
               (= [[parser] [ring-field] [getter] [constant]]
                  (mapv #(get-in graph [:fn-map % :parent-ids]) [query-params ring-query ring-field ring-holder]))
               (= defaults/nullable-text-id (get-in graph [:fn-map ring-query :return-type-fn-id]))
               (= [(:id entry) (:id read-coll)] (:scope-path request))
               (= [ring-shape value-slot false]
                  ((juxt :type-fn-id :source-slot-id :required) (get-in graph [:slot-map (first (:target-path request))]))))
      {:entry entry :key key :collection read-coll :holder holder})))


(defn- caller-selector
  [index use-field suffix row]
  (let [{:keys [id fn-id scope-path target-path]} row
        prefix-length (- (count scope-path) (count suffix))
        prefix (when (pos? prefix-length) (subvec scope-path 0 prefix-length))
        [original] target-path]
    (when (and prefix (= suffix (subvec scope-path prefix-length))
               (= query-params (get-in index [:by-id (peek prefix) :ref-fn-id]))
               (= id (migration/derived-id :callback-envelope-lookup fn-id scope-path target-path))
               (= "ref" (:expression-kind row)) (= callback-map/selector-id (:ref-fn-id row))
               (false? (:value-present row))
               (not-any? some? (map row [:type-override-fn-id :required :resolver-fn-id :description :terminal]))
               (= [original] target-path))
      {:source row :input use-field :scope prefix :original original})))


(defn- rebase-packed-selectors
  [index versions [owner entries]]
  (let [original (get-in index [:fns owner])
        [receipt & extra] (callback-map/entries original)
        [binding enclosing carrier locals forwarded] receipt
        packed (get-in original [:constraint 2])
        ids (into {} (map (fn [[prior {:keys [row]}]] [prior (:id row)])) entries)
        all-ids (into ids (for [[before after] ids, port callback-storage/ports]
                            [(callback-storage/operand-id before port) (callback-storage/operand-id after port)]))
        exact (fn [[id {:keys [input original]}]]
                (let [name-key ["keyword" (name input)]
                      field-key ["uuid" (str original)]
                      [preferred secondary] (if (= :limit input) [field-key name-key] [name-key field-key])]
                  (= [(str id) preferred secondary nil]
                     (only (filter #(= (str id) (first %)) packed)))))
        active (only (versions owner))]
    (when (and receipt (empty? extra) (callback-map/packed? original)
               (= (:constraint original) (:constraint active)) (every? exact entries)
               (every? locals (keys all-ids)) (not-any? locals (vals all-ids))
               (not-any? all-ids (concat (keys forwarded) (vals forwarded))))
      (let [decl {:constraint (callback-map/declaration binding enclosing carrier
                                                        (map #(get all-ids % %) locals) forwarded)}
            encoded (mapv (fn [[id :as item]]
                            (if-let [following (ids (parse-uuid id))] (assoc item 0 (str following)) item)) packed)]
        [owner (:constraint (callback-map/pack decl encoded))]))))


(defn- rebase-caller-selectors
  [source plan index id coll request-field limit-uses]
  (let [default (ids/slot-id getter :default)
        parser-limit (projection parser limit {:uses limit-uses :slot-id limit})
        limit-reader? (fn [{:keys [scope-path target-path]}]
                        (and (= [limit] target-path)
                             (= limit-uses (vec (take-last (count limit-uses) scope-path)))))
        read-scopes (into [] (comp (remove #{parser-limit}) (filter #(or (some #{id} (:scope-path %)) (limit-reader? %))))
                          (vals (:by-id index)))
        requests (mapv (fn [row]
                         (cond
                           (limit-reader? row) (caller-selector index :limit limit-uses row)
                           (= [request-field] (:target-path row)) (caller-selector index :request [id coll] row)
                           (= [default] (:target-path row)) (caller-selector index :default [id] row)))
                       read-scopes)
        site-groups (group-by (juxt (comp :fn-id :source) :scope) requests)
        field (migration/derived-id :archived-query-parameter-request query-params)
        destinations {:request field :default default :limit limit}
        address (juxt :fn-id :scope-path :target-path)]
    (when (and (every? some? requests)
               (every? #(contains? #{{:request 1 :default 1} {:request 1 :default 1 :limit 1}}
                                   (frequencies (map :input %)))
                       (vals site-groups)))
      (let [rows (into {}
                       (map (fn [{:keys [source scope input original]}]
                              (let [path [(destinations input)]
                                    id (migration/derived-id :callback-envelope-lookup (:fn-id source) scope path)]
                                [(:id source) {:row (assoc source :id id :scope-path scope :target-path path)
                                               :input input :original original}])))
                       requests)
            new-addresses (map (comp address :row) (vals rows))
            domains (group-by (comp :fn-id :row val) rows)
            versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
            payload [:fn-id :scope-path :target-path :expression-kind :ref-fn-id :value-present]
            old (into {} (map (juxt :id identity)) read-scopes)
            origins (get-in plan [:mapping :binding-origins])
            fn-versions (group-by :fn-id (get-in plan [:changes :fn-version]))
            declarations (into {} (keep (partial rebase-packed-selectors index fn-versions)) domains)
            current-ids (into #{} (map :id) (get-in plan [:additions :input-binding]))
            original-ids (into #{} (map :id) (:input-binding source))
            original-address (fn [{:keys [fn-id scope-path target-path]}] [[fn-id scope-path] target-path])]
        (when (and (= (count domains) (count declarations))
                   (= (count new-addresses) (count (set new-addresses)))
                   (not-any? (set (map address (vals (:by-id index)))) new-addresses)
                   (not-any? (comp (:by-id index) :id :row) (vals rows))
                   (every? (fn [[prior row]]
                             (let [version (only (versions prior))]
                               (and (current-ids prior) (not (original-ids prior)) version (nil? (:deleted-at version))
                                    (= (mapv row payload) (mapv version payload))
                                    (= prior (get origins (original-address row) prior)))))
                           old))
          (let [replacement (fn [id-key entries]
                              (mapv (fn [entry]
                                      (let [prior (id-key entry)]
                                        (if-let [{:keys [row]} (rows prior)]
                                          (assoc entry id-key (:id row) :scope-path (:scope-path row) :target-path (:target-path row))
                                          entry)))
                                    entries))
                constraint (fn [id-key rows]
                             (mapv #(if-let [value (declarations (id-key %))] (assoc % :constraint value) %) rows))]
            (-> plan
                (update-in [:additions :input-binding] (partial replacement :id))
                (update-in [:additions :input-binding-version] (partial replacement :input-binding-id))
                (update-in [:changes :fn] (partial constraint :id))
                (update-in [:changes :fn-version] (partial constraint :fn-id))
                (update-in [:mapping :binding-origins]
                           #(into (apply dissoc % (map original-address read-scopes))
                                  (map (fn [{:keys [row]}] [(original-address row) (:id row)]))
                                  (vals rows))))))))))


(defn- preserve-callback-string-inputs
  "Keep the original callback selection when its fallback is the restored string input."
  [source plan reads]
  (let [index (ordinary/index-target source plan)
        bindings (vals (:by-id index))
        claims (for [{:keys [id scope-path target-path]} (map string-projection reads)
                     {:keys [fn-id] :as row} bindings
                     :when (= target-path (:target-path row))
                     :let [path (:scope-path row)
                           scope-end (- (count path) (count scope-path))]
                     :when (and (pos? scope-end) (= scope-path (subvec path scope-end)))
                     :let [scope (subvec path 0 scope-end)]
                     :when (= query-params (get-in index [:by-id (peek scope) :ref-fn-id]))]
                 {:owner fn-id :row row :reader id :scope scope})
        versions (group-by :fn-id (get-in plan [:changes :fn-version]))
        declarations
        (into {}
              (keep (fn [[owner entries]]
                      (let [original (get-in index [:fns owner])
                            version (only (versions owner))
                            packed (get-in original [:constraint 2])
                            matching? (fn [{:keys [row scope]}]
                                        (or (and (callback-map/original-capture? row)
                                                 (callback-map/exact-projection-fallback? scope [string-slot] row))
                                            (and (= callback-map/selector-id (:ref-fn-id row))
                                                 (= [(str (:id row)) ["uuid" (str (first (:target-path row)))]
                                                     nil [(count scope) (str string-slot)]]
                                                    (only (filter #(= (str (:id row)) (first %)) packed))))))
                            pairs (into {} (map (juxt (comp :id :row) :reader)) entries)]
                        (when (and version (callback-map/packed? original)
                                   (= (:constraint original) (:constraint version))
                                   (every? matching? entries))
                          (let [updated (callback-map/with-forwarding-claims original pairs)]
                            (when-not (= updated original)
                              [owner (:constraint (callback-map/pack updated packed))]))))))
              (group-by :owner claims))]
    (when (= (set (map :owner claims)) (set (keys declarations)))
      (let [revise (fn [id-key rows]
                     (mapv #(if-let [value (declarations (id-key %))]
                              (assoc % :constraint value)
                              %) rows))]
        (-> plan
            (update-in [:changes :fn] (partial revise :id))
            (update-in [:changes :fn-version] (partial revise :fn-id)))))))


(defn- redirect-query
  [source plan {:keys [graph cuts latest]} with-original trusted stamp [request default] limit-uses]
  (let [field (migration/derived-id :archived-query-parameter-request query-params)
        nullable (migration/derived-id :query-request-type ring-shape)
        [reader] (:reads request)
        proof (with-original #(query-lookup (graph latest) reader))
        writer (:entry proof)
        id (:id writer)
        index (ordinary/index-target source plan)
        current (get-in index [:by-id id])
        [version & later] (filter #(= id (:input-binding-id %)) (get-in plan [:additions :input-binding-version]))
        history (group-by :binding-id (:binding-version source))
        original-stamps {:branch (get-in source [:branch 0 :id]) :writers history
                         :functions (group-by :fn-id (:fn-version source))}
        exact (ordinary/archived-writer-stamp original-stamps writer)
        stamp-keys [:branch-id :change-id :change-revision]
        signature? (fn [owner] (= [owner #{}] ((juxt :fn-id :effects) (:signature (trusted owner)))))
        stored-shape [:fn-id :scope-path :target-path :expression-kind :value-present :ref-fn-id
                      :type-override-fn-id :resolver-fn-id :terminal :required :value]
        usage [id]
        coll-path [(ids/slot-id getter :coll)]
        key-path [(ids/slot-id getter :key)]]
    (when (and proof exact version (empty? later)
               (= (mapv stamp stamp-keys) (mapv exact stamp-keys) (mapv version stamp-keys))
               (= current (only (filter #(= id (:id %)) (get-in plan [:additions :input-binding]))))
               (= [query-params [] [string-slot] "ref" false ring-query nil nil nil nil nil]
                  (mapv current stored-shape) (mapv version stored-shape))
               (= [:union :null [nominal/tag (str ring-shape)]] (get-in index [:fns nullable :constraint]))
               (nil? (get-in index [:fields field]))
               (signature? getter) (signature? constant)
               (with-original #(every? (fn [cut] (= proof (query-lookup (graph cut) reader)))
                                       (subseq cuts >= (:change-revision stamp) < latest))))
      (when-let [rebased (rebase-caller-selectors source plan index id (:id (:collection proof))
                                                  (first (:target-path reader)) limit-uses)]
        (let [key {:id (migration/derived-id :archived-query-parser-input query-params usage (first key-path))
                   :fn-id query-params :scope-path usage :target-path key-path
                   :expression-kind "value" :value-present true :value (get-in proof [:key :value])}
              project (projection query-params field {:uses usage :slot-id (first coll-path)})
              member (:member request)
              claim (assoc request :member (assoc member :id (ids/fn-slot-id (:fn-id member) field)
                                                  :slot-id field :input-default {:value nil})
                           :reads [project key])
              retarget (fn [id-key rows] (mapv #(cond-> % (= id (id-key %)) (assoc :ref-fn-id getter)) rows))
              prepared (-> rebased
                           (update-in [:additions :slot] conj {:id field :name "request" :type-fn-id nullable :required false})
                           (update-in [:additions :input-binding] (partial retarget :id))
                           (update-in [:additions :input-binding-version] (partial retarget :input-binding-id)))]
          (install-members source prepared [claim default]))))))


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
                  (let [query-stamp (birth query-params)
                        claims (when query-stamp
                                 (query-claims source parser-plan history with-original trusted query-stamp))
                        checked? #(and % (every? births heirs)
                                       (checked-family? source % history with-original trusted heirs))
                        redirected (when claims
                                     (when-let [candidate (redirect-query source parser-plan history with-original trusted
                                                                          query-stamp claims (:uses (only (:limit sites))))]
                                       (preserve-callback-string-inputs source candidate (:string sites))))
                        nullable? (checked? redirected)
                        completed (cond
                                    nullable? redirected
                                    claims (install-members source parser-plan claims)
                                    (nil? query-stamp) parser-plan)]
                    (when (or nullable? (checked? completed))
                      (let [verified (cond-> (set heirs) (not nullable?) (disj query-params))]
                        (update completed :exceptions
                                #(filterv (fn [{:keys [code id]}]
                                            (not (and (= code :rename-projection-required) (verified id)))) %))))))))))
        plan)))
