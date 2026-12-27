(ns graphden.input.callback-map
  "Carry a dictionary only at an authenticated callback occurrence."
  (:require
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.host-callable :as host]
    [graphden.input.inheritance :as inheritance]
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.reference :as reference]))


(def ^:private tag "graphden.input/callback-envelope/2")
(def ^:private packed-tag "graphden.input/callback-envelope/3")
(def ^:private domain [:map :any :any])
(def selector-id (ids/fn-id "core.collections" :_callback-envelope-value))


(defn- canonical-id
  [text]
  (when (string? text)
    (let [id (parse-uuid text)]
      (when (= text (str id)) id))))


(defn declaration
  [binding owner carrier local-ids forwarded]
  [tag [(cond-> [(str binding) (str owner) (str carrier) (mapv str (sort local-ids))]
          (seq forwarded) (conj (mapv #(mapv str %) (sort-by key forwarded))))]])


(defn- forwarding-receipt
  [locals entries]
  (when (vector? entries)
    (let [pairs (mapv #(when (and (vector? %) (= 2 (count %))) (mapv canonical-id %)) entries)
          selectors (into #{} (map first) pairs)]
      (when (and (= (count pairs) (count selectors))
                 (every? (fn [[selection projection]]
                           (and (locals selection) projection (not (locals projection)))) pairs))
        (into {} pairs)))))


(defn- receipt-entry
  [item]
  (when (and (vector? item) (<= 4 (count item) 5) (vector? (get item 3)))
    (let [[binding owner carrier local-ids forwarded] item
          ids (mapv canonical-id [binding owner carrier])
          local-ids (mapv canonical-id local-ids)
          locals (set local-ids)
          forwarded (forwarding-receipt locals (if (= 4 (count item)) [] forwarded))]
      (when (and (every? some? ids) (seq locals) (every? some? locals)
                 (= (count locals) (count local-ids)) (some? forwarded))
        (conj ids locals forwarded)))))


(defn entries
  "Read occurrence identities without opening their generated operands."
  [{:keys [constraint]}]
  (when (and (vector? constraint) (vector? (second constraint))
             (or (= [tag 2] [(first constraint) (count constraint)])
                 (= [packed-tag 3] [(first constraint) (count constraint)])))
    (into [] (keep receipt-entry) (second constraint))))


(defn- relay-index
  [bindings]
  (group-by (juxt :fn-id :scope-path :projection-scope-path :projection-path)
            (into [] (comp (filter #(= "projection" (:expression-kind %))) (map rows/normalize)) (vals bindings))))


(defn with-receipt-index
  "Parse occurrence receipts once for the current immutable declarations."
  [{:keys [fns] :as ctx}]
  (assoc ctx ::receipts {:source fns
                         :bindings (:bindings ctx)
                         :relays (delay (relay-index (:bindings ctx)))
                         :by-owner (into {} (keep (fn [[owner row]]
                                                    (when-let [claims (seq (entries row))]
                                                      [owner claims]))) fns)}))


(defn- owner-entries
  [{:keys [fns] {:keys [source by-owner]} ::receipts} owner]
  (if (and by-owner (identical? fns source))
    (get by-owner owner)
    (entries (get fns owner))))


(defn packed?
  [{:keys [constraint]}]
  (and (vector? constraint) (= packed-tag (first constraint))))


(defn pack
  "Store the generated selector operands alongside the existing receipt."
  [row selectors]
  (assoc row :constraint [packed-tag (second (:constraint row)) selectors]))


(defn unpack
  [row]
  (assoc row :constraint [tag (second (:constraint row))]))


(defn references
  [row]
  ;; A public reader stores its selector inside the packed constraint.
  ;; The read view must collect its executable before expanding the rows.
  (cond-> (map #(nth % 2) (entries row))
    (and (packed? row) (vector? (get-in row [:constraint 2]))
         (some #(and (vector? %) (= 5 (count %))) (get-in row [:constraint 2])))
    (conj selector-id)))


(defn- expected-dictionary?
  [expected]
  (and (types/fn-type? expected)
       (= #{:arg} (set (keys (types/fn-args expected))))))


(defn callback-edge?
  [row binding owner target]
  (and row (seq (:target-path row))
       (= [binding owner "ref" target]
          (mapv row [:id :fn-id :expression-kind :ref-fn-id]))))


(defn occurrence
  [ctx target [root uses] {:keys [binding-id expected-type address origin-fn-id] :as incoming} contract]
  (let [claims (owner-entries ctx target)
        row (some-> (get-in ctx [:bindings binding-id]) rows/normalize)
        use? (and (= :graph-callable (get-in incoming [:reference :mode]))
                  (expected-dictionary? (reference/expected-callable expected-type))
                  (= binding-id (peek uses))
                  (callback-edge? row binding-id origin-fn-id target)
                  (= [root (pop uses)] (first address))
                  (= (:target-path row) (second address)))
        accepted (when use?
                   (filter (fn [[binding owner]]
                             (and (= binding-id binding) (= owner origin-fn-id (:fn-id row))))
                           claims))
        active (when (= 1 (count accepted)) (first accepted))
        excluded (into #{} (mapcat #(nth % 3)) (remove #{active} claims))]
    {:excluded excluded
     :contract (if-let [[_ _ carrier] active]
                 (let [{t :type [arg :as fields] :fields} (descriptor/resolve-descriptor ctx carrier)]
                   (when-not (and (= {:arg domain} t) (= 1 (count fields)) (= :arg (:name arg))
                                  (not-any? #(= :arg (:name %)) (:fields contract)))
                     (context/reject! :invalid-callback-envelope {:fn-id target}))
                   (-> contract (update :fields conj arg) (assoc-in [:type :arg] domain)))
                 contract)}))


(defn forwarding-source
  "A projection with no independent expression or metadata."
  [{:keys [target-path projection-path projection-scope-path] :as row}]
  (when (and (= "projection" (:expression-kind row)) (= [] projection-scope-path)
             (= 1 (count target-path) (count projection-path)) (uuid? (first projection-path))
             (false? (:value-present row))
             (not-any? some? (map row [:type-override-fn-id :required :description :terminal :public-name
                                       :value :ref-fn-id :resolver-fn-id :org-id])))
    projection-path))


(defn- covered-row
  [ctx path {:keys [id origin-fn-id origin-use-path] :as row}]
  (let [stored (some-> (get-in ctx [:bindings id]) rows/normalize)
        columns [:id :target-path :expression-kind :ref-fn-id :projection-path :projection-scope-path]]
    (when (and stored (= origin-fn-id (:fn-id stored)) (vector? origin-use-path)
               (= path (into origin-use-path (:scope-path stored)))
               (= (mapv stored columns) (mapv row columns)))
      stored)))


(defn- plain-reference?
  [row owner scope path target]
  (and (= [owner scope path "ref" target false]
          (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id :value-present]))
       (not-any? some? (map row [:type-override-fn-id :required :description :terminal :public-name
                                 :value :resolver-fn-id :org-id :projection-path :projection-scope-path]))))


(defn original-capture?
  "Recognize a projected read of the original writer inside a callback."
  [{:keys [id fn-id scope-path target-path projection-scope-path projection-path] :as row}]
  (and (= "projection" (:expression-kind row)) (false? (:value-present row))
       (= 1 (count target-path) (count projection-path))
       (vector? scope-path) (vector? projection-scope-path)
       (< (count projection-scope-path) (count scope-path))
       (= projection-scope-path (subvec scope-path 0 (count projection-scope-path)))
       (not-any? some? (map row [:type-override-fn-id :required :description :terminal :public-name
                                 :value :ref-fn-id :resolver-fn-id :org-id]))
       (= id (migration/derived-id :callback-envelope-original-read fn-id scope-path target-path))))


(defn- selector?
  [row]
  (and (= "ref" (:expression-kind row)) (= selector-id (:ref-fn-id row))))


(defn inactive-callback?
  "A pinned subset may omit the caller and its binding together. Only the
   local carrier can be checked in that subset. Runtime activation always
   requires the actual edge and its caller in occurrence."
  [{:keys [bindings fns members]} [writer caller carrier] owner]
  (and (every? uuid? [writer caller carrier owner])
       (not (contains? bindings writer))
       (not (contains? fns caller))
       (= carrier (migration/derived-id :callback-envelope-input owner writer))
       (= [[carrier (migration/derived-id :callback-envelope-field owner writer)]]
          (mapv (juxt :fn-id :slot-id) (get members carrier)))))


(defn- claim-for
  "The callback edge, caller and local binding must all belong to one
   occurrence. A nested use of the same declaration has its own receipts."
  [structural? ctx {:keys [id origin-fn-id origin-use-path]}]
  (let [binding (peek origin-use-path)
        [claim & extra] (filter (fn [[edge _ _ locals forwarded]]
                                  (and (= binding edge) (locals id) (contains? forwarded id)))
                                (owner-entries ctx origin-fn-id))]
    (when (and claim (empty? extra))
      (let [[_ owner] claim
            edge (some-> (get-in ctx [:bindings binding]) rows/normalize)]
        (when (or (callback-edge? edge binding owner origin-fn-id)
                  (and structural? (inactive-callback? ctx claim origin-fn-id)))
          claim)))))


(defn- prefix?
  [prefix path]
  (and (vector? prefix) (vector? path)
       (<= (count prefix) (count path)) (= prefix (subvec path 0 (count prefix)))))


(defn- local-reference
  [ctx path {:keys [id scope-path origin-fn-id] :as row}]
  (when (and (= "ref" (:expression-kind row)) (not (selector? row)))
    (when-let [[_ _ _ _ forwarded] (claim-for false ctx row)]
      (let [direct (covered-row ctx (into path scope-path) row)
            old (some-> (get-in ctx [:bindings (forwarded id)]) rows/normalize)]
        (when (and direct old (seq (:scope-path direct)) (= [] (:scope-path old))
                   (= (:target-path direct) (:target-path old))
                   (plain-reference? direct origin-fn-id (:scope-path direct) (:target-path direct) (:ref-fn-id direct))
                   (plain-reference? old (:fn-id old) [] (:target-path old) (:ref-fn-id old))
                   (= (:fn-id old) (get-in ctx [:bindings (peek (:scope-path direct)) :ref-fn-id])))
          [direct old forwarded])))))


(defn local-query-reader?
  "A reference replacing a local call evaluates inside that call's frame."
  [ctx [_ path] row]
  (and (= [] (:scope-path row)) (some? (local-reference ctx path row))))


(defn- displaced
  [ctx path row]
  (when-let [[direct old forwarded] (local-reference ctx path row)]
    (let [relative (:scope-path row)]
      (if (empty? relative)
        [(:id old)]
        (let [before (conj relative (:id old))
              after (conj (:scope-path direct) (:id direct))]
          (keep (fn [[replacement original]]
                  (let [reader (get-in ctx [:bindings replacement])
                        source (get-in ctx [:bindings original])]
                    (when (and reader source (= (:fn-id reader) (:fn-id direct))
                               (prefix? after (rows/uuid-path (:scope-path reader)))
                               (prefix? before (rows/uuid-path (:scope-path source))))
                      original)))
                forwarded))))))


(defn with-query-readers
  "Remove only the call and descendant readers explicitly displaced at
   this occurrence. The underlying declaration is shared and unchanged."
  [ctx [_ path] owned]
  (let [removed (into #{} (mapcat (partial displaced ctx path)) owned)]
    (if (seq removed)
      (filterv #(not (and (= path (:origin-use-path %)) (removed (:id %))
                          (covered-row ctx (into path (:scope-path %)) %))) owned)
      owned)))


(defn- simple-value?
  [row]
  (and (= "value" (:expression-kind row)) (true? (:value-present row)) (nil? (:value row))
       (not-any? some? (map row [:public-name :public-root :required :description :type-override-fn-id
                                 :resolver-fn-id :ref-fn-id :terminal]))))


(defn- claimed-forwarding
  [structural? ctx path {:keys [id] :as row}]
  (when (or (selector? row) (= "projection" (:expression-kind row)) (= "value" (:expression-kind row)))
    (when-let [[_ _ _ _ forwarded] (claim-for structural? ctx row)]
      (when-let [{:keys [fn-id scope-path target-path] :as stored} (covered-row ctx path row)]
        (when (and (seq scope-path)
                   (or (and (selector? stored)
                            (= id (migration/derived-id :callback-envelope-lookup fn-id scope-path target-path)))
                       (simple-value? stored)
                       (original-capture? stored)))
          (forwarded id))))))


(defn- redundant-default?
  "A callback can relay the default to a nested input. Retire the duplicate
   only if one projection connects the same source to the same field."
  [{:keys [bindings fields] :as ctx} path replacement reader default]
  (let [origin (:origin-use-path replacement)
        donor (:origin-use-path default)
        receiver (:origin-use-path reader)]
    (when (and (prefix? origin donor) (prefix? donor receiver)
               (selector? replacement) (forwarding-source (covered-row ctx path reader))
               (= (:target-path replacement) (:target-path default)))
      (when-let [{:keys [target-path projection-path] :as stored} (covered-row ctx path default)]
        (when (and (rows/default-source? stored) (false? (:value-present stored))
                   (= [] (:projection-scope-path stored)) (= 1 (count projection-path) (count target-path))
                   (not-any? some? (map stored [:org-id :type-override-fn-id :required :description
                                                :terminal :public-name :resolver-fn-id :ref-fn-id])))
          (let [index (if (identical? bindings (get-in ctx [::receipts :bindings]))
                        @(get-in ctx [::receipts :relays])
                        (relay-index bindings))
                relative #(subvec % (count origin))
                key [(:origin-fn-id replacement) (relative receiver) (relative donor) projection-path]
                [relay & more] (filter #(= (:projection-path reader)
                                           [(get-in fields [(first (:target-path %)) :source-slot-id])])
                                       (index key))]
            (and relay (empty? more) (= 1 (count (:target-path relay))) (false? (:value-present relay))
                 (not-any? some? (map relay [:org-id :type-override-fn-id :required :description
                                             :terminal :public-name :resolver-fn-id :ref-fn-id])))))))))


(defn- captured-omission?
  [ctx path local {:keys [id origin-fn-id target-path terminal required] :as omission}]
  (when (and terminal (false? required) (seq path) (= 1 (count target-path))
             (= id (migration/derived-id :omitted-callback-input origin-fn-id (peek path) (first target-path)))
             (not-any? some? (map omission [:expression-kind :value :public-name :public-root :description
                                            :projection-path :projection-scope-path :type-override-fn-id]))
             (= origin-fn-id (get-in ctx [:bindings (peek path) :fn-id])))
    (some (fn [{:keys [origin-use-path] :as row}]
            (and (= target-path (:target-path row)) (prefix? origin-use-path path)
                 (< (count origin-use-path) (count path)) (selector? row)
                 (claimed-forwarding false ctx path row)))
          local)))


(defn- replaces?
  [ctx path replacement old]
  (let [stored (covered-row ctx path old)
        origin (:origin-use-path replacement)
        donor (:origin-use-path old)]
    (and stored (prefix? origin donor)
         (or (forwarding-source stored) (simple-value? stored))
         (or (< (count origin) (count donor))
             (some #{(:origin-fn-id old)}
                   (butlast (inheritance/declaration-order ctx (:origin-fn-id replacement))))))))


(defn- forwarded-rows
  [structural? ctx [_ path] local]
  (let [claims (into {} (keep (fn [row]
                                (when-let [id (claimed-forwarding structural? ctx path row)]
                                  [(:id row) id]))) local)]
    (if (seq claims)
      (let [by-field (group-by :target-path (filter rows/occupied? local))
            defaults (group-by :target-path (filter rows/default-source? local))
            removed (into #{}
                          (mapcat (fn [{:keys [id target-path] :as replacement}]
                                    (when-let [projection (claims id)]
                                      (let [[old & extra] (remove #(= id (:id %)) (by-field target-path))]
                                        (when (and (= projection (:id old)) (empty? extra)
                                                   (replaces? ctx path replacement old))
                                          (into [projection]
                                                (comp (filter (partial redundant-default? ctx path replacement old))
                                                      (map :id))
                                                (defaults target-path)))))))
                          local)]
        (filterv #(not (removed (:id %))) local))
      local)))


(defn with-forwarding
  "An executable callback requires a live, matching incoming route."
  [ctx scope local]
  (forwarded-rows false ctx scope
                  (if (some :terminal local)
                    (filterv #(not (captured-omission? ctx (second scope) local %)) local)
                    local)))


(defn effective-action-rows
  "Use the same inherited action reader as compilation for structural
   collision checks. Every declared callback use must select the same
   local operand. Extra writers and unproved overlaps remain conflicts."
  [ctx owner inherited own]
  (let [all (concat inherited own)]
    (if-let [uses (seq (entries (get-in ctx [:fns owner])))]
      (let [by-address (group-by (juxt :scope-path :target-path) (filter rows/occupied? all))
            covered? (fn [{:keys [scope-path target-path id] :as row}]
                       (when (forwarding-source row)
                         (let [peers (by-address [scope-path target-path])
                               [replacement] (remove #(= id (:id %)) peers)]
                           (and (= 2 (count peers)) (= owner (:fn-id replacement))
                                (= (count uses) (count (get-in ctx [:fns owner :constraint 1])))
                                (plain-reference? replacement owner scope-path target-path selector-id)
                                (every? (fn [[edge parent]]
                                          (let [local (mapv #(assoc % :scope-path [] :origin-fn-id (:fn-id %)
                                                                    :origin-use-path [edge]) peers)]
                                            (= [(:id replacement)]
                                               (mapv :id (forwarded-rows true ctx [parent (into [edge] scope-path)] local)))))
                                        uses)))))]
        (concat (remove covered? inherited) own))
      all)))


(defn parameters
  [ctx {:keys [binding-id target-fn-id]} original declarations expected]
  (let [row (some-> (get-in ctx [:bindings binding-id]) rows/normalize)
        {:keys [origin-field-id type kind]} (get declarations :arg)]
    (when (and (expected-dictionary? expected) (= "ref" (:expression-kind row))
               (= target-fn-id (:ref-fn-id row)) (= domain type) (= :input-field kind)
               (vector? original) (< 1 (count original)) (every? simple-keyword? original)
               (some (fn [[binding owner carrier]]
                       (and (= binding-id binding) (= (:fn-id row) owner)
                            (some #(= origin-field-id (:slot-id %)) (get-in ctx [:members carrier]))))
                     (owner-entries ctx target-fn-id)))
      original)))


(defn private-source-record
  "Resolve only the authorized selector's own projection into its envelope."
  [{:keys [bindings members fields] :as ctx} {:keys [fn-id id projection-scope-path projection-path]}]
  (when (and (= [] projection-scope-path) (= 1 (count projection-path)))
    (let [[field] projection-path
          candidates (into #{}
                           (keep (fn [[binding owner carrier local-ids]]
                                   (let [row (some-> (get bindings binding) rows/normalize)
                                         [member & more] (get members carrier)]
                                     (when (and (local-ids id) (callback-edge? row binding owner fn-id)
                                                (= field (:slot-id member)) (empty? more)
                                                (= "arg" (get-in fields [field :name])))
                                       carrier))))
                           (owner-entries ctx fn-id))]
      (when (= 1 (count candidates)) (first candidates)))))


(defn- selector-operand
  [ctx locals selection port]
  (let [id (migration/derived-id :callback-envelope-operand (:id selection) port)
        row (some-> (get-in ctx [:bindings id]) rows/normalize)]
    (when (and (locals id)
               (= [id (:fn-id selection) (conj (:scope-path selection) (:id selection))
                   [(ids/slot-id selector-id port)]]
                  (mapv row [:id :fn-id :scope-path :target-path]))
               (not-any? some? (map row [:org-id :type-override-fn-id :required :description
                                         :terminal :public-name :resolver-fn-id :ref-fn-id])))
      row)))


(defn- selector-literal?
  [row predicate]
  (and (= "value" (:expression-kind row)) (true? (:value-present row))
       (predicate (:value row))))


(defn selector-lookup
  "Recognize the native lookup emitted at one authenticated callback read."
  [ctx [_ path] row]
  (when (selector? row)
    (when-let [{:keys [id fn-id scope-path target-path] :as selection} (covered-row ctx path row)]
      (when (and (vector? scope-path)
                 (= id (migration/derived-id :callback-envelope-lookup fn-id scope-path target-path)))
        (let [binding (peek (:origin-use-path row))
              [claim & extra] (filter (fn [[edge _ _ locals]] (and (= binding edge) (locals id)))
                                      (owner-entries ctx fn-id))
              [_ owner carrier locals] claim
              edge (some-> (get-in ctx [:bindings binding]) rows/normalize)]
          (when (and claim (empty? extra)
                     (callback-edge? edge binding owner fn-id))
            (let [[envelope preferred secondary fallback]
                  (map #(selector-operand ctx locals selection %) [:envelope :preferred :secondary :fallback])]
              (when (and (or (seq scope-path)
                             ;; At the handler root require both identities of the same input.
                             (and (= target-path [(:value secondary)])
                                  (simple-keyword? (:value preferred))
                                  (= (name (:value preferred)) (get-in ctx [:fields (first target-path) :name]))
                                  (selector-literal? fallback nil?)))
                         (forwarding-source envelope)
                         (= carrier (private-source-record ctx envelope))
                         (selector-literal? preferred #(or (simple-keyword? %) (uuid? %)))
                         (selector-literal? secondary #(or (nil? %) (simple-keyword? %) (uuid? %)))
                         (or (= "projection" (:expression-kind fallback))
                             (selector-literal? fallback nil?)))
                {:host? (and (or (selector-literal? secondary #(or (nil? %) (uuid? %)))
                                 (and (= target-path [(:value preferred)])
                                      (= (get-in ctx [:fields (first target-path) :name])
                                         (when (simple-keyword? (:value secondary)) (name (:value secondary))))))
                             (selector-literal? fallback nil?))
                 :scoped-fallback? (= "projection" (:expression-kind fallback))}))))))))


(defn host-selector?
  "Recognize a callback's exact stored read of a supplied JVM callable."
  [ctx scope row]
  (:host? (selector-lookup ctx scope row)))


(defn classify-reference
  [local-host-selector? expected signature]
  (if (and local-host-selector? (= :any (:return signature)) (host/read-type expected))
    {:mode :callable-producer :actual-type :any}
    (reference/classify expected signature)))
