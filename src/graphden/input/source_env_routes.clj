(ns graphden.input.source-env-routes
  "Offline ownership of original compiler read keys. Never executes native code."
  (:require
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.renames :as renames]
    [graphden.executor.compile.surface :as surface]
    [graphden.executor.runtime :as runtime]))


(defn- reject!
  [reason]
  (throw (ex-info "Unproved original reader routing" {:type ::unsupported :reason reason})))


(defn- writer-routes
  [graph owner native writer]
  (lookups/env-binding-route-ids owner writer native (lookups/fn-owned-slot-ids owner graph) graph))


(defn- callback-invocation
  [graph owner env {:keys [ref-id slot-id] :as binding} value]
  (let [row (or (lookups/closest-binding-for-slot owner slot-id graph) binding)
        parameters (renames/hof-lambda-params ref-id slot-id row owner graph)
        positional (renames/hof-lambda-slot-routes ref-id parameters graph)
        captured (renames/build-hof-translation ref-id parameters graph)]
    {:parameters parameters :positional positional
     :arguments (#'eager/with-hof-lambda-args
                 (#'eager/apply-hof-translation (apply dissoc env (keys positional)) captured)
                 (zipmap parameters (repeat value)) positional)}))


(defn- callback-environment
  [graph owner env binding]
  (:arguments (callback-invocation graph owner env binding ::parameter)))


(defn- reference-environment
  [graph owner env {:keys [ref-id is-fn produces-callable?] :as binding}]
  (cond
    (and is-fn (not produces-callable?)) (callback-environment graph owner env binding)
    produces-callable? env
    :else (reduce-kv (fn [result target source] (assoc result target (get env source)))
                     env (renames/build-ref-renames ref-id owner graph))))


(defn- callback-edge
  [graph owner {:keys [is-fn produces-callable? ref-id slot-id]}]
  (when (and is-fn (not produces-callable?))
    [owner slot-id ref-id (:id (lookups/closest-binding-for-slot owner slot-id graph))]))


(defn- reader-ownership*
  "Prove every read that receives this original writer cell. Follow value
   producers even when their result is callable; actual graph callbacks get
   their own positional cells. Local initializers restore their caller keys.
   The bounded walk retains environment state because sibling frames may
   shadow the same physical alias with different writers."
  [graph owner selected value supplied]
  (let [other (runtime/thunk (constantly ::other))
        seen (volatile! #{})
        reads (volatile! #{})
        all (volatile! #{})
        remaining (volatile! 8192)]
    (letfn [(read!
              [fid env callbacks uses id name]
              (when-not (uuid? id) (reject! :reader-id))
              (vswap! all conj id)
              (when (identical? value (if (contains? env id) (get env id) (get env name)))
                (vswap! reads conj {:fn-id fid :slot-id id :name name :callbacks callbacks :uses uses})))
            (walk
              [fid caller callbacks uses]
              (let [state [fid caller callbacks uses]]
                (when-not (contains? @seen state)
                  (when (neg? (vswap! remaining dec)) (reject! :budget))
                  (vswap! seen conj state)
                  (when-not (get-in graph [:fn-map fid]) (reject! :owner))
                  (let [caller (renames/apply-rename-aliases caller (renames/compute-rename-aliases fid graph))
                        native (bindings/collect-bindings fid graph)
                        writers (bindings/collect-env-bindings fid graph)
                        routes (mapv (partial writer-routes graph fid native) writers)
                        env (reduce (fn [result [writer route-ids]]
                                      (let [cell (cond (= [owner (:slot-id selected)] [fid (:slot-id writer)]) value
                                                       (= :value (:kind writer)) ::literal
                                                       (= :ref (:kind writer)) other
                                                       :else (reject! :writer))]
                                        (reduce #(assoc %1 %2 cell) (assoc result (:env-name writer) cell) route-ids)))
                                    caller (map vector writers routes))]
                    (doseq [[writer route-ids] (map vector writers routes)
                            :when (not= [owner (:slot-id selected)] [fid (:slot-id writer)])]
                      (case (:kind writer)
                        :ref (walk (:ref-id writer) (reference-environment graph fid
                                                                           (#'eager/binding-scope env caller (:env-name writer) route-ids) writer)
                                   (cond-> callbacks (callback-edge graph fid writer) (conj (callback-edge graph fid writer)))
                                   (conj uses (:id (lookups/closest-binding-for-slot fid (:slot-id writer) graph))))
                        :value nil))
                    (doseq [{:keys [kind slot-id ext-name ref-id binder-fn-id items] :as binding} native]
                      (case kind
                        :free (read! fid env callbacks uses (lookups/effective-reader-slot-id fid slot-id graph) ext-name)
                        :ref (let [writer (some #(when (= [ext-name ref-id] [(:env-name %) (:ref-id %)]) %) writers)
                                   local (if writer (#'eager/binding-scope env caller ext-name
                                                                           (writer-routes graph fid native writer)) env)]
                               (walk ref-id (reference-environment graph fid local binding)
                                     (cond-> callbacks (callback-edge graph fid binding) (conj (callback-edge graph fid binding)))
                                     (conj uses (:id (lookups/closest-binding-for-slot fid slot-id graph)))))
                        :seq (doseq [item items]
                               (cond
                                 (:ref-fn-id item) (walk (:ref-fn-id item) env callbacks (conj uses (:id item)))
                                 (:projection-slot-id item)
                                 (read! fid env callbacks uses (:projection-slot-id item)
                                        (keyword (get-in graph [:slot-map (:projection-slot-id item) :name])))
                                 (and (map? (:value item)) (:as (:value item)) (not (:literal item)))
                                 (let [name (keyword (get-in item [:value :as]))
                                       id (get-in graph [:slot-by-fn-name [(or binder-fn-id fid) name] :id])]
                                   (read! fid env callbacks uses id name))))
                        (:value :fn-ref) nil
                        (reject! kind)))))))]
      (walk owner supplied [] [])
      {:readers @reads :all-reader-ids @all})))


(defn reader-ownership
  "Actual physical reads of one original delayed environment writer cell."
  [graph owner selected]
  (reader-ownership* graph owner selected (runtime/thunk (constantly ::selected)) {}))


(defn supplied-reader-ownership
  "Actual physical reads of one original public input. Translate the supplied
   name by the compiler's real boundary before following aliases and frames."
  [graph owner field]
  (when (contains? (:accepted (surface/surface-names owner graph)) field)
    (let [value (Object.)
          supplied (surface/translate-arguments (surface/surface-entries owner graph) {field value})]
      (reader-ownership* graph owner nil value supplied))))


(defn competing-input-readers
  "Compare two independently supplied names through actual named translation.
   Opaque, distinct markers distinguish precedence from equal data values."
  [graph owner exposed ambient]
  (let [names (set [exposed ambient])]
    (when (and (= 2 (count names)) (= names (:accepted (surface/surface-names owner graph))))
      (let [entries (surface/surface-entries owner graph)
            markers (zipmap [exposed ambient] [(Object.) (Object.)])
            observed (fn [fields marker]
                       (let [input (into (array-map) (map #(find markers %)) fields)
                             env (surface/translate-arguments entries input)]
                         (:readers (reader-ownership* graph owner nil marker env))))
            precedence (fn [order] (into {} (map #(vector % (observed order (markers %)))) names))
            both (precedence [exposed ambient])]
        (when (= both (precedence [ambient exposed]))
          {:single (into {} (map #(vector % (observed [%] (markers %)))) names)
           :both both :ambient-alone-nil (observed [ambient] nil) :absent (observed [] nil)})))))


(defn callback-readers
  "Replay an original callback's positional translation over a named ambient input."
  [graph owner binding values]
  (let [env (callback-environment graph owner values binding)]
    {:positional (:readers (reader-ownership* graph (:ref-id binding) nil ::parameter env))
     :ambient (when (seq values)
                (:readers (reader-ownership* graph (:ref-id binding) nil (val (first values)) env)))}))


(defn unary-positional-readers
  "Follow one invocation marker through the original unary callback. Nested
   invocations install their own marker. Each retained read has an explicit
   overwritten positional UUID, so an ambient name alone cannot authorize it."
  [graph owner binding]
  (let [marker (Object.)
        {:keys [parameters positional arguments]} (callback-invocation graph owner {} binding marker)]
    (when (= 1 (count parameters))
      (let [parameter (first parameters)
            observed (:readers (reader-ownership* graph (:ref-id binding) nil marker arguments))]
        (when (and (seq observed) (every? #(= parameter (:name %) (get positional (:slot-id %))) observed))
          {:parameter parameter :readers observed})))))


(defn absent-reader-ownership
  "Original free reads that receive nil with no supplied caller arguments.
   Opaque reference initializers and local literal writers remain distinct."
  [graph owner]
  (reader-ownership* graph owner nil nil {}))
