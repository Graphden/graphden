(ns graphden.input.callback-storage
  "Expand compact, generated callback selector operands inside a read snapshot."
  (:require
    [graphden.input.callback-map :as callback-map]
    [graphden.input.context :as context]
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]
    [graphden.packages.records.ids :as ids]))


(def ports [:envelope :preferred :secondary :fallback])


(defn operand-id
  [selection port]
  (migration/derived-id :callback-envelope-operand selection port))


(defn- canonical-id
  [value]
  (when (string? value)
    (let [id (parse-uuid value)]
      (when (= value (str id)) id))))


(defn- literal
  [value]
  {:expression-kind "value" :value-present true :value value})


(defn- projection
  [scope path]
  {:expression-kind "projection" :value-present false
   :projection-scope-path scope :projection-path path})


(defn- selector-address?
  [{:keys [id fn-id scope-path target-path expression-kind ref-fn-id]} owner]
  (and (= owner fn-id)
       (= "ref" expression-kind)
       (= callback-map/selector-id ref-fn-id)
       (seq scope-path)
       (= id (migration/derived-id :callback-envelope-lookup owner scope-path target-path))))


(defn- encode-key
  [value]
  (cond
    (uuid? value) ["uuid" (str value)]
    (simple-keyword? value) ["keyword" (name value)]))


(defn- decode-key
  [value]
  (when (and (vector? value) (= 2 (count value)) (string? (second value)))
    (let [[kind text] value]
      (case kind
        "uuid" (canonical-id text)
        "keyword" (when (rows/public-name? text) (keyword text))
        nil))))


(defn- generated-operands
  [{:keys [members fields]} owner [writer _ carrier locals] selection [preferred secondary fallback]]
  (let [[member & extra] (get members carrier)
        field (migration/derived-id :callback-envelope-field owner writer)
        id (:id selection)
        scope (:scope-path selection)]
    (when (and (= carrier (migration/derived-id :callback-envelope-input owner writer))
               (empty? extra) (= [carrier field] ((juxt :fn-id :slot-id) member))
               (= "arg" (get-in fields [field :name]))
               (selector-address? selection owner) (locals id)
               (every? #(locals (operand-id id %)) ports))
      (mapv (fn [port payload]
              (merge (select-keys selection [:fn-id :author-id :author-label])
                     {:id (operand-id id port)
                      :scope-path (conj scope id)
                      :target-path [(ids/slot-id callback-map/selector-id port)]}
                     payload))
            ports [(projection [] [field]) (literal preferred) (literal secondary) fallback]))))


(defn- fallback-expression
  [{scope :scope-path target :target-path} shared? encoded]
  (if (nil? encoded)
    (literal nil)
    (when (and (vector? encoded) (= 2 (count encoded)))
      (let [[prefix field] encoded]
        (when (and (nat-int? prefix) (<= prefix (count scope)))
          (when-let [field (canonical-id field)]
            ;; A public alias may read a sibling in its own frame, never itself.
            (when (or (< prefix (count scope)) (and shared? (not= target [field])))
              (projection (subvec scope 0 prefix) [field]))))))))


(defn- public-selector
  [owner {:keys [fn-id scope-path target-path id public-name expression-kind] :as row}]
  (let [kind (cond
               (and public-name (nil? expression-kind)) :public-root
               (and (nil? public-name) (= "projection" expression-kind)) :public-reader)]
    (when (and kind (:public-root row) (= owner fn-id) (seq scope-path)
               (= id (migration/derived-id kind owner scope-path target-path)))
      (assoc (select-keys row [:fn-id :scope-path :target-path :author-id :author-label])
             :id (migration/derived-id :callback-envelope-lookup owner scope-path target-path)
             :expression-kind "ref" :ref-fn-id callback-map/selector-id :value-present false))))


(defn- decode-selector
  [{:keys [bindings] :as view} owner receipts encoded]
  (when (and (vector? encoded) (<= 4 (count encoded) 5))
    (let [[id preferred secondary fallback anchor] encoded
          id (canonical-id id)
          shared? (= 5 (count encoded))
          selection (if shared?
                      (some->> (get bindings (canonical-id anchor)) rows/normalize (public-selector owner))
                      (some-> (get bindings id) rows/normalize))
          [receipt & extra] (get receipts id)
          first-key (decode-key preferred)
          second-key (decode-key secondary)
          [_ _ _ locals] receipt]
      (when (and (or (not shared?) (and selection (= id (:id selection)) (not (contains? bindings id))))
                 receipt (empty? extra) first-key (or (nil? secondary) second-key)
                 (every? #(locals (operand-id id %)) ports))
        (if selection
          (when-let [expression (fallback-expression selection shared? fallback)]
            (when-let [operands (generated-operands view owner receipt selection [first-key second-key expression])]
              (cond-> operands shared? (conj selection))))
          ;; Before the selector's historical birth, its operands are absent too.
          (when (and (or (nil? fallback)
                         (and (vector? fallback) (= 2 (count fallback))
                              (nat-int? (first fallback)) (< (first fallback) 128)
                              (canonical-id (second fallback))))
                     (not-any? #(contains? bindings (operand-id id %)) ports))
            []))))))


(defn- encode-lookup
  [{:keys [bindings] :as view} owner receipt selection reader]
  (let [[_ _ _ locals] receipt
        id (:id selection)]
    (when (and (locals id) (selector-address? selection owner))
      (let [operands (mapv #(get bindings (operand-id id %)) ports)
            [_ preferred secondary fallback] operands
            preferred-key (encode-key (:value preferred))
            secondary-key (encode-key (:value secondary))
            source (:projection-scope-path fallback)
            [field & extra] (:projection-path fallback)
            scope (:scope-path selection)
            prefix (count source)
            fallback-key (when (and (= "projection" (:expression-kind fallback))
                                    (uuid? field) (empty? extra)
                                    (<= prefix (count scope))
                                    (= source (subvec scope 0 prefix)))
                           [prefix (str field)])
            encoded (cond-> [(str id) preferred-key secondary-key fallback-key] reader (conj (str (:id reader))))
            stored (if reader (assoc view :bindings {(:id reader) reader}) view)]
        ;; Compare complete rows so independently authored metadata is retained.
        (when (= (cond-> operands reader (conj selection)) (decode-selector stored owner {id [receipt]} encoded))
          encoded)))))


(defn encode-selector
  "Prove the generated rows can be reconstructed from their stored selector."
  [view owner receipt selection]
  (encode-lookup view owner receipt selection nil))


(defn encode-public-selector
  "Store a callback lookup at the address of a direct-call public reader.
   Both are generated together. Only the public row occupies storage."
  [view owner receipt selection reader]
  (when (= selection (public-selector owner reader))
    (encode-lookup view owner receipt selection reader)))


(defn expand
  "Rehydrate authenticated selectors and operands inside the read view."
  [view]
  (reduce-kv
    (fn [view owner {:keys [constraint] :as row}]
      (if-not (callback-map/packed? row)
        view
        (let [encoded (get constraint 2)
              claims (callback-map/entries row)
              reject! #(context/reject! :invalid-callback-envelope {:fn-id owner})]
          (when-not (and (vector? encoded) (seq encoded)
                         (seq claims) (= (count claims) (count (second constraint)))
                         (<= (* 4 (count encoded)) (transduce (map (comp count #(nth % 3))) + 0 claims)))
            (reject!))
          (let [references (into #{} (keep (comp canonical-id first)) (filter vector? encoded))
                _ (when-not (= (count encoded) (count references)) (reject!))
                receipts (reduce (fn [index [_ _ _ locals :as claim]]
                                   (reduce #(update %1 %2 (fnil conj []) claim) index (filter locals references)))
                                 {} claims)
                bindings (reduce (fn [bindings item]
                                   (if-let [operands (decode-selector view owner receipts item)]
                                     (reduce (fn [bindings {:keys [id] :as operand}]
                                               (when (contains? bindings id) (reject!))
                                               (assoc bindings id operand))
                                             bindings operands)
                                     (reject!)))
                                 (:bindings view) encoded)]
            (-> view
                (assoc :bindings bindings)
                (assoc-in [:fns owner] (callback-map/unpack row)))))))
    view (:fns view)))


(defn- source-selector
  [expanded owner claim [text preferred secondary fallback anchor :as encoded]]
  (let [id (canonical-id text)
        selection (get-in expanded [:bindings id])]
    (when-not (and selection (= encoded (if anchor
                                          (encode-public-selector expanded owner claim selection
                                                                  (get-in expanded [:bindings (canonical-id anchor)]))
                                          (encode-selector expanded owner claim selection))))
      (context/reject! :invalid-callback-envelope {:fn-id owner}))
    (cond-> {:binding id :preferred (decode-key preferred)}
      anchor (assoc :public-reader (canonical-id anchor))
      secondary (assoc :secondary (decode-key secondary))
      fallback (assoc :fallback [(first fallback) (canonical-id (second fallback))]))))


(defn- selector-form
  [{:keys [binding preferred secondary fallback public-reader]}]
  (cond-> [(str binding) (encode-key preferred) (encode-key secondary)
           (when fallback [(first fallback) (str (second fallback))])]
    public-reader (conj (str public-reader))))


(defn- operand-ids
  [selectors]
  (for [{:keys [binding]} selectors port ports] (operand-id binding port)))


(defn installed-source
  "Recover the single-caller input policy from a pinned, unexpanded graph.
   All selector operands must exist at this revision and encode exactly.
   A subset can omit the entire calling route. Its dormant receipt still
   identifies the exact route writer and grants no active occurrence."
  [view owner]
  (let [row (get-in view [:fns owner])]
    (when (callback-map/packed? row)
      (let [expanded (expand (assoc view :fns {owner row}))
            [[writer caller carrier locals forwarded :as claim] & more] (callback-map/entries row)
            incoming (get-in view [:bindings writer])]
        (when-not (and claim (empty? more)
                       (or (= [writer caller "ref" owner] ((juxt :id :fn-id :expression-kind :ref-fn-id) incoming))
                           (and (not (contains? (:bindings view) writer))
                                (not (contains? (:fns view) caller))
                                (= writer (callback-map/route-writer-id caller))))
                       (= carrier (migration/derived-id :callback-envelope-input owner writer)))
          (context/reject! :invalid-callback-envelope {:fn-id owner}))
        (let [selectors (mapv (partial source-selector expanded owner claim) (get-in row [:constraint 2]))
              local (vec (sort (reduce disj locals (operand-ids selectors))))
              recovered (callback-map/declaration writer caller carrier (into (set local) (operand-ids selectors)) forwarded)
              packed (callback-map/pack {:constraint recovered} (mapv selector-form selectors))]
          (when-not (migration/same-edn? (:constraint row) (:constraint packed))
            (context/reject! :invalid-callback-envelope {:fn-id owner}))
          {:writer writer :caller caller :local-bindings local :forwarded forwarded :selectors selectors})))))


(defn- translate-fallback
  [view owner receipt item field]
  (let [selection (canonical-id (first item))
        receipts {selection [receipt]}
        operands (decode-selector view owner receipts item)]
    (when (= (count item) (count operands))
      (let [updated (assoc-in item [3 1] (str field))]
        (when (= (assoc-in operands [3 :projection-path] [field])
                 (decode-selector view owner receipts updated))
          updated)))))


(defn retarget-fallbacks
  "Translate only generated projection fallbacks. Lookup keys, including
   UUID keys, still address the original callback envelope. Return nil if
   any affected selector cannot be reconstructed at its stored address."
  [view {:keys [id constraint] :as row} replacements]
  (let [encoded (when (callback-map/packed? row) (get constraint 2))
        replacement (fn [item] (get replacements (canonical-id (get-in item [3 1]))))]
    (if (and (seq replacements) (vector? encoded) (some replacement encoded))
      (let [[receipt] (callback-map/entries row)]
        (when (and receipt (= 1 (count (second constraint)))
                   (= (count encoded) (count (into #{} (map #(get % 0)) encoded))))
          (let [updated (mapv (fn [item]
                                (if-let [field (replacement item)]
                                  (translate-fallback view id receipt item field)
                                  item)) encoded)]
            (when (every? some? updated)
              (callback-map/pack row updated)))))
      row)))


(defn direct-root-reader?
  "A shared selector can also read a field declared on the handler itself.
   Require its exact declaration, receipt and reconstructed operand paths."
  [{:keys [fns members] :as view}
   {:keys [fn-id target-path projection-path projection-scope-path id] :as reader}]
  (let [handler (fns fn-id)
        input (:input-type-fn-id handler)]
    (when (and (callback-map/packed? handler) (= [] projection-scope-path)
               (= target-path projection-path) (= 1 (count target-path))
               (some #(= (first target-path) (:slot-id %)) (members input)))
      (when-let [selection (public-selector fn-id reader)]
        (let [key (:id selection)
              [item & duplicates] (filter #(and (vector? %) (= (str id) (get % 4))) (get-in handler [:constraint 2]))
              claims (filterv #(contains? (nth % 3) key) (callback-map/entries handler))]
          (and item (empty? duplicates) (= (str key) (first item))
               (= 1 (count claims))
               (= selection (peek (decode-selector view fn-id {key claims} item)))))))))
