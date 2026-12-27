(ns graphden.input.stored-request-program
  "Reuse a checked request extraction at authenticated boot-time callback sites."
  (:require
    [graphden.input.callback-map :as callback-map]
    [graphden.input.callback-storage :as callback-storage]
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.migration :as migration]
    [graphden.input.package-identity :as package-identity]
    [graphden.input.read-view :as view]
    [graphden.input.rows :as rows]
    [graphden.input.runtime :as input]
    [graphden.packages.records.ids :as ids]))


(def ^:private extractor (ids/fn-id "web.crud" :_create-extracted))
(def ^:private extractor-parent (ids/fn-id "web.crud" :extract-entity-params))
(def ^:private return-type {:type-str :any :id-str :any :entity-type [:union :keyword :null]})


(def ^:private routes
  {(ids/fn-id "app.routes" :entity-create) [(ids/fn-id "web.crud" :create-entity-handler) 20]
   (ids/fn-id "app.routes" :entity-update) [(ids/fn-id "web.crud" :update-entity-handler) 58]
   (ids/fn-id "app.routes" :entity-by-id) [(ids/fn-id "web.crud" :update-entity-handler) 58]})


(defn- selector-profile
  [{:keys [bindings fields] :as ctx} owner receipt prefix field rows]
  (let [selectors (filterv #(= callback-map/selector-id (:ref-fn-id %)) rows)
        operand-ids (mapcat (fn [{:keys [id]}]
                              (map (partial callback-storage/operand-id id) [:envelope :preferred :secondary :fallback]))
                            selectors)
        row-ids (set (map :id rows))]
    (when (and (= 12 (count selectors)) (= 60 (count row-ids))
               (= row-ids (into (set (map :id selectors)) operand-ids)))
      (let [entries
            (mapv (fn [{:keys [id scope-path target-path] :as selection}]
                    (when-let [encoded (callback-storage/encode-selector ctx owner receipt selection)]
                      (let [[envelope primary secondary fallback]
                            (map #(bindings (callback-storage/operand-id id %)) [:envelope :preferred :secondary :fallback])
                            [port] target-path]
                        (when (and (= [field] (callback-map/forwarding-source envelope))
                                   (= :request (:value primary)) (= port (:value secondary))
                                   (= "request" (get-in fields [port :name]))
                                   (= ["value" true nil]
                                      ((juxt :expression-kind :value-present :value) fallback)))
                          [(subvec scope-path (count prefix)) target-path (subvec encoded 1)]))))
                  selectors)]
        (when (every? some? entries)
          {:shape (vec (sort-by pr-str entries)) :rows rows :ids row-ids})))))


(defn- covered-projections
  "Each selector in a shared extraction must replace the same generated
   request projection at the exact relative address, across every use."
  [bindings profiles forwarded removed]
  (let [claims (select-keys forwarded removed)
        request (ids/slot-id extractor-parent :request)
        covered (for [[prefix {:keys [rows]}] profiles
                      {:keys [id ref-fn-id scope-path target-path]} rows
                      :when (= callback-map/selector-id ref-fn-id)]
                  (let [relative (subvec scope-path (count prefix))
                        projection (claims id)
                        row (bindings projection)]
                    (when (and (uuid? projection) (= projection (:id row))
                               (or (= projection (migration/derived-id :forwarded-field extractor-parent relative (first target-path)))
                                   (and (not (:public-root row))
                                        (= projection (migration/derived-id :inherited-reader extractor-parent relative target-path))))
                               (= [extractor-parent relative target-path]
                                  (mapv row [:fn-id :scope-path :target-path]))
                               (= [request] (callback-map/forwarding-source row)))
                      projection)))]
    (cond
      (empty? claims) #{}
      (and (= (count claims) (count covered)) (every? some? covered) (= 12 (count (set covered))))
      (set covered))))


(defn- candidate
  [{:keys [fns bindings members fields] :as ctx} owner handler occurrences]
  (let [[receipt & extras] (callback-map/entries (fns handler))
        [entry _ carrier locals forwarded] receipt
        [member & other-fields] (members carrier)
        arg (:slot-id member)
        references (into #{} (keep (fn [{:keys [id ref-fn-id expression-kind]}]
                                     (when (and (= extractor ref-fn-id) (= "ref" expression-kind)) id)))
                         (vals bindings))]
    (when (and (every? package-identity/known? [owner handler extractor extractor-parent])
               (= [extractor-parent] (:parent-ids (fns extractor)))
               receipt (empty? extras) member (empty? other-fields) (= "arg" (:name (fields arg)))
               (contains? bindings entry) (seq references))
      (let [by-site (group-by (fn [{:keys [scope-path]}]
                                (some (fn [size]
                                        (when (references (nth scope-path (dec size))) (subvec scope-path 0 size)))
                                      (range 1 (inc (count scope-path)))))
                              (filter #(= handler (:fn-id %)) (vals bindings)))
            profiles (into {} (map (fn [[prefix rows]] [prefix (selector-profile ctx handler receipt prefix arg rows)]))
                           (dissoc by-site nil))]
        (when (and (= occurrences (count profiles)) (= references (into #{} (map peek) (keys profiles)))
                   (every? some? (vals profiles)) (apply = (map :shape (vals profiles))))
          (let [removed (into #{} (mapcat :ids) (vals profiles))]
            (when (every? locals removed)
              (when-let [covered (covered-projections bindings profiles forwarded removed)]
                {:receipt receipt :handler handler :carrier carrier :arg arg :profiles profiles
                 :removed removed :covered covered}))))))))


(defn- metadata-only?
  [{:keys [scope-path target-path value-present] :as row} field]
  (and (= [field] target-path) (empty? scope-path) (false? value-present)
       (not-any? some? (map row [:expression-kind :value :ref-fn-id :resolver-fn-id :type-override-fn-id
                                 :required :terminal :projection-path :projection-scope-path :public-name]))))


(defn- prepare-extractor
  [{:keys [fns fields members bindings]} {:keys [carrier arg profiles covered]} trusted compile-stored]
  (let [[prefix {:keys [rows]}] (first (sort-by key profiles))
        descriptors (set (map #(get-in fns [% :input-type-fn-id]) [extractor extractor-parent]))
        request-slots (into #{} (comp (mapcat members) (map :slot-id) (filter #(= "request" (:name (fields %))))) descriptors)
        [request & extra] request-slots
        [meta-binding & others] (filter #(and (= extractor (:fn-id %)) (metadata-only? % request)) (vals bindings))]
    (when (and request (empty? extra) meta-binding (empty? others)
               (every? #(nil? (:constraint (fns %))) descriptors))
      (let [wrapped (random-uuid)
            row {:id wrapped :name "extract-prepared-request" :parent-ids [extractor] :input-type-fn-id carrier}
            rows (mapv #(-> % (assoc :fn-id wrapped) (update :scope-path subvec (count prefix))) rows)
            without-request (fn [members id] (update members id #(filterv (fn [member] (not= request (:slot-id member))) %)))
            working {:fns (assoc fns wrapped row) :fields fields
                     :members (reduce without-request members descriptors)
                     :bindings (assoc (group-by :fn-id (vals (reduce dissoc bindings (conj covered (:id meta-binding))))) wrapped rows)}
            frozen (view/collect-frozen wrapped working)
            prepared (compile-stored frozen wrapped trusted [[wrapped []] [arg]])
            {:keys [analysis]} prepared
            {:keys [args return effects execution lambda-params]} (get-in analysis [:scopes [] :signature])]
        (when (and (= {:arg [:map :any :any]} args) (= return-type return) (= #{} effects) (empty? lambda-params)
                   (= [[:arg true [:map :any :any]]]
                      (mapv (juxt :name :required :type) (get-in analysis [:public-input :root :fields]))))
          {:invoke (:invoke prepared)
           :signature {:fn-id extractor :name :_create-extracted :args args :return return
                       :execution execution :effects effects}})))))


(defn- result-descriptor
  [{:keys [fns fields members] :as ctx}]
  (let [original (get-in fns [extractor-parent :return-type-fn-id])
        domain (:type (descriptor/resolve-descriptor ctx original))
        copied (members original)]
    (when (and (= {:type-str [:union :null :text] :id-str [:union :null :text]
                   :entity-type [:union :keyword :null]} domain)
               (= (count return-type) (count copied)))
      (let [descriptor (random-uuid)
            entries (mapv (fn [{:keys [slot-id] :as member}]
                            (let [{:keys [name] :as field} (fields slot-id)
                                  new-id (random-uuid)]
                              [(cond-> (assoc field :id new-id)
                                 (#{"type-str" "id-str"} name) (assoc :type-fn-id (ids/primitive-fn-id :any)))
                               (assoc member :id (random-uuid) :fn-id descriptor :slot-id new-id)])) copied)]
        {:id descriptor :fields (into {} (map (fn [[field]] [(:id field) field])) entries)
         :members (mapv second entries)}))))


(defn- extracted-request-relays
  "The prepared extractor takes only the envelope. Retire a generated
   request relay only on a caller edge covered by the extraction proof."
  [bindings profiles]
  (let [field (ids/slot-id extractor-parent :request)]
    (into #{}
          (keep (fn [edge]
                  (let [{:keys [fn-id ref-fn-id]} (bindings edge)
                        id (migration/derived-id :installed-request-reader fn-id [edge] field)
                        relay (bindings id)]
                    (when (and (= extractor ref-fn-id) (= id (:id relay))
                               (= fn-id (:fn-id relay)) (= [edge] (:scope-path relay))
                               (not (:public-root relay))
                               (= [field] (:target-path relay) (callback-map/forwarding-source relay)))
                      id))))
          (set (map peek (keys profiles))))))


(defn- replace-extractor
  [{:keys [fns bindings] :as ctx} {:keys [receipt handler carrier arg profiles removed]} result]
  (let [[edge owner _ locals forwarded] receipt
        projected (mapv (fn [prefix]
                          {:id (migration/derived-id :captured-request-cut handler prefix [arg])
                           :fn-id handler :scope-path prefix :target-path [arg]
                           :expression-kind "projection" :value-present false
                           :projection-path [arg] :projection-scope-path []}) (sort (keys profiles)))
        occupied (into #{} (map (juxt :scope-path :target-path))
                       (filter #(= handler (:fn-id %)) (vals bindings)))]
    (when-not (some (fn [{:keys [id scope-path target-path]}]
                      (or (contains? bindings id) (occupied [scope-path target-path]))) projected)
      (let [{:keys [id fields members]} result
            local-ids (into (reduce disj locals removed) (map :id) projected)
            relays (extracted-request-relays bindings profiles)
            physical (into {} (remove (fn [[id row]] (or (removed id) (relays id) (= extractor (:fn-id row))))) bindings)]
        (-> ctx
            (assoc :snapshot-id (random-uuid) :bindings (into physical (map (juxt :id identity)) projected))
            (assoc-in [:fns extractor] (assoc (fns extractor) :parent-ids [] :input-type-fn-id carrier :return-type-fn-id id))
            (assoc-in [:fns handler :constraint] (callback-map/declaration edge owner carrier local-ids (reduce dissoc forwarded removed)))
            (assoc-in [:fns id] {:id id :parent-ids []})
            (assoc-in [:members id] members)
            (update :fields into fields)
            context/build-context)))))


(defn prepare
  "Keep one checked program for equivalent extraction bodies in a boot snapshot."
  [ctx owner trusted compile-stored]
  (when-let [[handler occurrences] (routes owner)]
    (try
      (let [ctx (update ctx :bindings #(update-vals % rows/normalize))]
        (when-let [proof (candidate ctx owner handler occurrences)]
          (when-let [result (context/call-with-types ctx #(result-descriptor ctx))]
            (when-let [{:keys [invoke signature]} (prepare-extractor ctx proof trusted compile-stored)]
              (when-let [prepared (replace-extractor ctx proof result)]
                {:context prepared
                 :private-field (:arg proof)
                 :trusted (assoc trusted extractor
                                 {:signature signature
                                  :impl (fn [thunks runtime]
                                          (invoke (input/record-view {:arg (input/field-cell (:arg thunks))}) runtime))})})))))
      (catch clojure.lang.ExceptionInfo error
        (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
          (throw error))))))
