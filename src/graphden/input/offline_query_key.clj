(ns graphden.input.offline-query-key
  "Preserve the nullable keyword lookup of the archived three-way query reader."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.migration :as migration]
    [graphden.input.offline-revisions :as revisions]
    [graphden.packages.records.ids :as ids]))


(def ^:private query (ids/fn-id "web.crud" :query-param))
(def ^:private lookup (ids/fn-id "web.crud" :_query-param-keyword-key))
(def ^:private nullable (ids/fn-id "web.crud" :_query-param-nullable-key))
(def ^:private params (ids/fn-id "web.crud" :_query-params-whole))
(def ^:private get-id (ids/fn-id "core.collections" :get))
(def ^:private get-in-id (ids/fn-id "core.collections" :get-in))
(def ^:private choice (ids/fn-id "core.logic" :coalesce))
(def ^:private cast-id (ids/fn-id "core.strings" :str-to-keyword))
(def ^:private string-port (ids/slot-id cast-id :string))
(def ^:private request-port (ids/slot-id lookup :request))
(def ^:private path-id (ids/binding-id lookup (ids/slot-id get-in-id :path)))
(def ^:private item (ids/binding-list-item-id path-id 1))
(def ^:private key-edge (ids/binding-id nullable (ids/slot-id get-id :key)))
(def ^:private params-edge (ids/binding-id nullable (ids/slot-id get-id :coll)))


(defn- projection
  [scope target source]
  {:id (migration/derived-id :query-projection query scope [target])
   :fn-id query :scope-path scope :target-path [target] :expression-kind "projection"
   :projection-scope-path [] :projection-path [source] :value-present false})


(defn- operands
  "Use two ordinary get calls. The nullable key remains a key, never a path segment."
  [namespace-id]
  (let [definition (fn [id name]
                     {:id id :name name :namespace-id namespace-id :parent-ids [get-id]
                      :input-type-fn-id (:id (migration/input-type-record {:id id}))})
        inner (definition params "_query-params-whole")
        outer (definition nullable "_query-param-nullable-key")
        record (:input-type-fn-id inner)
        row (fn [owner k expression]
              (let [slot (ids/slot-id get-id k)]
                (merge {:id (ids/binding-id owner slot) :fn-id owner :scope-path [] :target-path [slot]
                        :value-present (= "value" (:expression-kind expression))} expression)))
        absent {:expression-kind "value" :value nil}]
    {:fn [outer inner (migration/input-type-record outer) (migration/input-type-record inner)]
     :fn-slot [{:id (ids/fn-slot-id record request-port) :fn-id record :slot-id request-port :position 0}]
     :input-binding [(row nullable :coll {:expression-kind "ref" :ref-fn-id params})
                     (row nullable :key {:expression-kind "ref" :ref-fn-id cast-id})
                     (row nullable :default absent)
                     (row params :coll {:expression-kind "projection" :projection-scope-path [] :projection-path [request-port]
                                        :type-override-fn-id (ids/primitive-fn-id :any)})
                     (row params :key {:expression-kind "value" :value :query-params})
                     (row params :default absent)]}))


(defn- born-together?
  [stamp [version & later]]
  (and version (empty? later) (nil? (:deleted-at version))
       (= (mapv stamp [:branch-id :change-id :change-revision])
          (mapv version [:branch-id :change-id :change-revision]))))


(defn- original-path?
  [{:keys [original-items item-history rows list-uses]} stamp]
  (let [builder (:ref-fn-id (rows path-id))
        shape [:binding-id :position :value :ref-fn-id :literal :org-id :projection-slot-id]]
    (and (= [path-id item] (get-in list-uses [item :path]))
         (uuid? builder)
         (every? (fn [i]
                   (let [id (ids/binding-list-item-id path-id i)
                         prior (original-items id)
                         history (item-history id)
                         row (rows id)]
                     (and prior row (born-together? stamp history)
                          (= (mapv prior shape) (mapv (first history) shape))
                          (= [path-id i nil nil nil] (mapv prior [:binding-id :position :org-id :literal :projection-slot-id]))
                          (= [builder [] [(ids/slot-id builder (str "item-" i))]]
                             (mapv row [:fn-id :scope-path :target-path]))
                          (if (zero? i)
                            (and (= :query-params (:value prior) (:value row)) (= "value" (:expression-kind row))
                                 (:value-present row) (nil? (:ref-fn-id prior)))
                            (and (uuid? (:ref-fn-id prior)) (= (:ref-fn-id row) (:ref-fn-id prior))
                                 (= "ref" (:expression-kind row)) (nil? (:value prior)))))))
                 [0 1])
         (= 2 (count (filter #(= path-id (:binding-id %)) (vals original-items)))))))


(defn- matching-versions?
  [plan stamp selected]
  (let [history (group-by :input-binding-id
                          (filter #(contains? selected (:input-binding-id %)) (get-in plan [:additions :input-binding-version])))]
    (every? (fn [[id row]]
              (let [versions (history id)
                    columns (keys (dissoc row :id :org-id))]
                (and (born-together? stamp versions)
                     (migration/same-edn? (mapv row columns) (mapv (first versions) columns)))))
            selected)))


(defn- exact-originals?
  [{:keys [source-rows rows]} [via edge path string request absent :as ids] fallback input-alias]
  (let [source #(mapv (source-rows %) [:ref-fn-id :value-present :value :list-append :type-override-fn-id])
        shape #(mapv (rows %) [:expression-kind :value-present :value :type-override-fn-id])
        ring (ids/fn-id "web.ring-adapter" :ring-request-shape)
        text (ids/primitive-fn-id :text)]
    (and (every? (fn [id]
                   (let [row (source-rows id)]
                     (and (= id (ids/binding-id (:fn-id row) (:slot-id row)))
                          (not-any? some? (map row [:org-id :resolver-fn-id :required :description :terminal :list-closed])))))
                 ids)
         (= [query fallback lookup input-alias lookup lookup] (mapv #(:fn-id (source-rows %)) ids))
         (= [fallback false nil nil nil] (source via))
         (= [lookup false nil nil nil] (source edge))
         (= [nil false nil true nil] (source path))
         (= [nil false nil nil text] (source string))
         (= [nil false nil nil ring] (source request))
         (= [nil true nil nil nil] (source absent))
         (= ["ref" false nil nil] (shape via) (shape edge) (shape path))
         (= ["projection" false nil text] (shape string))
         (= ["projection" false nil (ids/primitive-fn-id :any)] (shape request))
         (= [] (:projection-scope-path (rows request)) (:projection-scope-path (rows string)))
         (= ["value" true nil nil] (shape absent)))))


(defn- vacant?
  [{:keys [rows by-port functions members]} additions projections]
  (let [available (fn [{:keys [id fn-id scope-path target-path]}]
                    (and (not (rows id)) (empty? (get by-port [fn-id scope-path target-path]))))]
    (and (not-any? #(or (functions (:id %)) (seq (get members (:id %)))) (:fn additions))
         (every? available (into projections (:input-binding additions))))))


(defn- query-birth?
  [{:keys [branch function-versions installed-history]} stamp]
  (let [versions (function-versions query)]
    (or (born-together? stamp versions)
        ;; An installed query can predate its keyword fallback. Require
        ;; the unchanged root declaration, never an inferred earlier edit.
        (when installed-history
          (when-let [event (revisions/single-root-event branch versions)]
            (and ((:reader-isolated? installed-history) query)
                 (neg? (compare (:created-at event) (:created-at stamp)))))))))


(defn- reader-projection
  [context scope target source]
  (let [row (projection scope target source)]
    (cond-> row
      (:installed-history context) (assoc :id (migration/derived-id :inherited-reader query scope [target])))))


(defn prepare
  "Verify immutable source rows, emitted paths and current versions before moving any reader."
  [{:keys [rows functions stored-fields source-rows function-versions] :as context} plan stable-version]
  (let [port (fn [owner native k] (ids/binding-id owner (ids/slot-id native k)))
        via (port query choice :default)
        fallback (:ref-fn-id (rows via))
        input-alias (:ref-fn-id (rows item))]
    (when (and (uuid? input-alias) (uuid? fallback)
               (or (::reuse? context) (and (not (functions nullable)) (not (functions params)))))
      (let [edge (port fallback choice :value)
            label (ids/slot-id input-alias :param-name)
            string (ids/binding-id input-alias string-port)
            request (port lookup get-in-id :map)
            absent (port lookup get-in-id :default)
            scope [via edge]
            req (reader-projection context scope request-port (ids/slot-id query :request))
            key (reader-projection context (into scope [path-id item]) label (ids/slot-id query :param-name))
            moved-req (projection (conj scope params-edge) request-port (ids/slot-id query :request))
            moved-key (projection (conj scope key-edge) string-port (ids/slot-id query :param-name))
            original [via edge path-id string request absent]
            selected (into original [item (ids/binding-list-item-id path-id 0) (:id req) (:id key)])
            stamp (stable-version context (source-rows edge))
            ring (ids/fn-id "web.ring-adapter" :ring-request-shape)
            text (ids/primitive-fn-id :text)
            additions (operands (:namespace-id (functions lookup)))]
        (when (and stamp (stored-fields request-port) (stored-fields label) (= 10 (count (select-keys rows selected)))
                   (query-birth? context stamp)
                   (every? #(born-together? stamp (function-versions %)) [fallback lookup input-alias])
                   (= [[choice] [choice] [get-in-id] [cast-id]]
                      (mapv #(:parent-ids (functions %)) [query fallback lookup input-alias]))
                   (every? source-rows original)
                   (exact-originals? context original fallback input-alias)
                   (= [fallback lookup] (mapv #(:ref-fn-id (rows %)) [via edge]))
                   (every? #(and (= [] (:scope-path (rows %)))
                                 (= (:fn-id (source-rows %)) (:fn-id (rows %)))
                                 (= [(:slot-id (source-rows %))] (:target-path (rows %)))
                                 (born-together? stamp [(stable-version context (source-rows %))])) original)
                   (= ["request" ring (ids/slot-id get-in-id :map) false]
                      (mapv (stored-fields request-port) [:name :type-fn-id :source-slot-id :required]))
                   (= ["param-name" text string-port false]
                      (mapv (stored-fields label) [:name :type-fn-id :source-slot-id :required]))
                   (= [[request-port] [label]] (mapv #(:projection-path (rows %)) [request string]))
                   (every? #(= % (dissoc (rows (:id %)) :author-id :author-label)) [req key])
                   (original-path? context stamp)
                   (matching-versions? plan stamp (select-keys rows selected))
                   (if (::reuse? context)
                     (and (every? (fn [[kind expected]]
                                    (let [installed (group-by :id (get-in plan [:additions kind]))]
                                      (every? #(= [%] (installed (:id %))) expected)))
                                  additions)
                          (vacant? context {} [moved-req moved-key]))
                     (vacant? context additions [moved-req moved-key])))
          {:stamp (if (:installed-history context) (first (get-in context [:projected (:id key)])) stamp)
           :additions additions :alias input-alias :label label
           :moves {edge (assoc (rows edge) :ref-fn-id nullable)
                   (:id req) moved-req (:id key) moved-key}})))))


(defn adapt
  "Reuse the original list item's birth revision and resolve its new physical edge."
  [context {:keys [label additions] input-alias :alias :as proof}]
  (-> context
      (assoc-in [:list-uses item :path] [key-edge])
      (update-in [:graph :fn-map] into (map (juxt :id identity) (:fn additions)))
      (assoc :query-proof proof :query-alias input-alias :query-label label
             :query-users (group-by (juxt :fn-id :projection-scope-path (comp first :projection-path))
                                    (filter :projection-path (vals (:rows context)))))))


(defn moved-reader
  [{:keys [query-alias query-label rows]} scope owner target field]
  (when (and query-alias query-label)
    (cond
      (and (= owner lookup) (= target nullable) (= field request-port)
           (= params (:ref-fn-id (rows params-edge))))
      [(conj scope params-edge) [request-port]]

      (and (= owner query-alias) (= target cast-id) (= field query-label) (= key-edge (peek scope)))
      [scope [string-port]])))


(defn ordered-label?
  [label [slot] field-keys]
  (let [original (if (= slot string-port) label slot)]
    (and (uuid? original) (or (= field-keys [original]) (= field-keys [original :param-name])))))


(defn- users
  [{:keys [graph query-users rows]} owner [scope [field]]]
  (set (for [n (range (inc (count scope)))
             :let [prefix (subvec scope 0 n) relative (subvec scope n)
                   frame (if-let [edge (peek prefix)] (:ref-fn-id (rows edge)) owner)]
             ancestor (lookups/inheritance-chain* frame graph)
             row (query-users [ancestor relative field])]
         [(into prefix (:scope-path row)) (:id row)])))


(defn- complete-readers?
  [context owner address claims]
  (let [edges (for [{:keys [steps]} claims
                    [[[scope] id] [source]] (partition 2 1 (concat steps [[address]]))]
                [source [scope id]])]
    (and (= 3 (count claims) (count (set (map :physical claims))))
         (every? (fn [[source readers]]
                   (= (into #{} (map second) readers) (users context owner source)))
                 (group-by first edges)))))


(defn unused-request
  "The three distinct selectors replace every direct and inherited reader.
   Preserve the original unused nil initializer in this callback occurrence."
  [{:keys [functions stored-fields members rows query-users] :as context} owner protected claims]
  (let [[scope [field] :as address] (:address (first claims))
        root (if-let [edge (peek scope)] (:ref-fn-id (rows edge)) owner)
        type-id (:input-type-fn-id (functions root))
        [member & others] (filter #(= field (:slot-id %)) (members type-id))
        template (ids/slot-id query :request)
        ring (ids/fn-id "web.ring-adapter" :ring-request-shape)
        slot (stored-fields field)]
    (when (and query-users (not (protected address)) (= "request" (:name slot))
               (or (and (= field template) (= ring (:type-fn-id slot)))
                   (and (or (= field (migration/derived-id :query-request-field root))
                            (and (= owner (ids/fn-id "app.editor" :_pv-handler))
                                 (= field (migration/derived-id :query-request-field (ids/fn-id "app.lookups" :fn-id-param)))
                                 (every? (fn [claim]
                                           (let [relay (rows (second (last (:steps claim))))]
                                             (and (= [field] (:target-path relay) (:projection-path relay))
                                                  (= (ids/fn-id "app.lookups" :fn-id-param)
                                                     (:ref-fn-id (rows (peek (:scope-path relay)))))))) claims)))
                        (= (migration/derived-id :query-request-type ring) (:type-fn-id slot))))
               (empty? others) (= {:value nil} (:input-default member))
               (every? #(and (= address (:address %)) (not (:writer %)) (seq (:steps %))
                             (= {:expression-kind "value" :value-present true :value nil} (:fallback %))) claims)
               (complete-readers? context owner address claims))
      {:id (migration/derived-id :closed-query owner scope field) :fn-id owner :scope-path scope
       :target-path [field] :expression-kind "value" :value-present true :value nil})))


(defn scoped-selection
  "Translate a proven reader from the temporary planning view to this
   handler's own reference. The shared query declaration stays untouched."
  [{:keys [query-proof]} owner [scope field :as address] local-projection]
  (let [{:keys [moves]} query-proof
        [prior moved] (some (fn [[id row]] (when (= local-projection (:id row)) [id row])) moves)]
    (if-not moved
      {:address address :projection local-projection}
      (let [[via edge operand :as suffix] (:scope-path moved)
            n (- (count scope) (count suffix))]
        (when (and (nat-int? n) (= suffix (subvec scope n)) (= field (:target-path moved))
                   (= nullable (:ref-fn-id (moves edge))) (#{key-edge params-edge} operand))
          (let [prefix (conj (subvec scope 0 n) via)
                id (migration/derived-id :callback-query-key owner prefix)]
            {:address [(conj prefix id operand) field] :projection prior
             :edges {id {:id id :fn-id owner :scope-path prefix :target-path (:target-path (moves edge))
                         :expression-kind "ref" :ref-fn-id nullable :value-present false}}
             :claims {id edge} :parts #{[id operand]}}))))))
