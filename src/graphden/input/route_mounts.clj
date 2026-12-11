(ns graphden.input.route-mounts
  "Ordered route mount occurrences from the branch's stored V2 constructors."
  (:require
    [graphden.editor.root-binding :as editor]
    [graphden.executor.browser-source :as source]
    [graphden.executor.compile-runtime :as runtime]
    [graphden.input.compile :as compile]
    [graphden.input.context :as context]
    [graphden.input.list-constructor :as constructor]
    [graphden.input.list-constructor-receipt :as receipt]
    [graphden.input.read-view :as view]
    [graphden.input.rows :as rows]
    [graphden.input.runtime :as input]
    [graphden.packages.records.ids :as ids]))


(def ^:private list-id (ids/fn-id "core.collections" :list))
(def ^:private editor-route (ids/fn-id "app.routes" :editor))


(defn- reject!
  [owner]
  (context/reject! :unrecognized-route-mounts {:fn-id owner}))


(defn- plain-row?
  [{:keys [scope-path target-path] :as row}]
  (and (empty? scope-path) (= 1 (count target-path))
       (not-any? some? (map row [:public-name :resolver-fn-id :type-override-fn-id :required :terminal]))))


(defn- items
  [view by-owner owner]
  (let [[row & siblings] (map rows/normalize (by-owner owner))
        declaration (get-in view [:fns owner])
        builder (:ref-fn-id row)
        origin (when builder (receipt/parsed-origin view (get-in view [:fns builder :constraint])))
        expected (when origin ((juxt :owner-id :builder-id :binding-id :target-id) origin))]
    (when-not (and (empty? siblings) (= "ref" (:expression-kind row)) (plain-row? row)
                   (= [list-id] (:parent-ids declaration))
                   (not-any? some? (map declaration [:base-fn-id :return-type-fn-id :constraint :lambda-params]))
                   (= (ids/slot-id list-id :items) (peek (:target-path row)))
                   (= expected [owner builder (:id row) (peek (:target-path row))]))
      (reject! owner))
    (let [{:keys [argument-paths generated-list]} (constructor/implementation view builder)
          operands (mapv argument-paths (:operands generated-list))
          tail (:tail argument-paths)
          nested (mapv rows/normalize (by-owner builder))
          by-path (group-by :target-path nested)
          continuation (first (by-path tail))]
      (when-not (and (every? plain-row? nested) (every? #(= 1 (count %)) (vals by-path))
                     (= (into (if continuation #{tail} #{}) operands) (set (keys by-path)))
                     (or (and (nil? continuation) (:append-only? generated-list))
                         (= ["value" true []] (mapv continuation [:expression-kind :value-present :value]))))
        (reject! owner))
      {:constructor-binding (:id row)
       :operands (mapv #(first (by-path %)) operands)})))


(defn topology
  "Read one mount tree from an authorized frozen graph. A leaf retains its
   full occurrence path for branch-specific factory preparation. Literals
   and group order follow the original list constructor. No route runs here."
  [view root groups]
  (let [by-owner (group-by :fn-id (vals (:bindings view)))
        remaining (volatile! 4096)]
    (when-not (contains? groups root) (reject! root))
    (context/call-with-types
      view
      (fn []
        (letfn [(visit [group path lineage]
                  (when (or (contains? lineage group) (> (count path) 64)) (reject! group))
                  (let [{:keys [constructor-binding operands]} (items view by-owner group)
                        lineage (conj lineage group)]
                    (when (neg? (vswap! remaining - (count operands))) (reject! group))
                    {:group group
                     :children (mapv (fn [{:keys [expression-kind id ref-fn-id value value-present]}]
                                       (let [address (conj path constructor-binding id)]
                                         (case expression-kind
                                           "ref" (if (contains? groups ref-fn-id)
                                                   (visit ref-fn-id address lineage)
                                                   {:owner group :path address :target ref-fn-id})
                                           "value" (if value-present {:literal value} (reject! group))
                                           (reject! group)))) operands)}))]
          (visit root [] #{}))))))


(defn route-values
  "Evaluate a prepared mount tree in unchunked constructor order. The
   caller owns the branch snapshot and supplies one authorized leaf factory
   for each complete occurrence address."
  [tree invoke-leaf]
  (letfn [(realize-items [[item & more :as items]]
            (lazy-seq
              (when (seq items)
                (cons (cond
                        (:group item) (realize-items (:children item))
                        (contains? item :literal) (:literal item)
                        :else (invoke-leaf item))
                      (realize-items more)))))]
    (realize-items (:children tree))))


(defn prepare
  "Prepare every mount's checked factory before route values are available.
   prepare-factory receives the full occurrence from the same authorized
   branch snapshot. The result can build the ordered values for a router."
  [storage root groups authorize! prepare-factory]
  (let [tree (topology (view/collect-route-topology storage groups authorize!) root groups)
        leaves (filter :target (tree-seq :group :children tree))
        factories (into {} (map (fn [{:keys [owner path] :as occurrence}]
                                  (let [factory (prepare-factory occurrence)]
                                    (when-not (fn? factory) (reject! owner))
                                    [path factory]))) leaves)]
    (fn [] (route-values tree (fn [{:keys [path]}] ((factories path)))))))


(defn prepare-stored-factory
  "Check one mounted factory in its authorized branch snapshot. The binding
   function supplies the named inputs captured at this exact occurrence."
  [ctx storage authorize! {:keys [target] :as occurrence} bind-inputs]
  (let [frozen (if (= editor-route target)
                 (:execution (editor/http-execution-view storage authorize!))
                 (view/collect storage target authorize!))
        {:keys [analysis invoke]} (compile/compile-boot-stored (:base-fns ctx) frozen target)
        inputs (bind-inputs occurrence (:public-input analysis))
        context (assoc (runtime/defer-handler-call-cache ctx) ::runtime/named-root [target invoke])]
    #(runtime/execute context target inputs)))


(defn- route-inputs
  [path values]
  (reduce (fn [value key] {key value})
          (input/record-view {(peek path) (input/field-cell values)})
          (rseq (pop path))))


(defn prepare-router
  "Compile the stored Reitit assembly with its ordered mounts as one typed
   input. Preserve the binding's original address when separating it from
   the assembly. The caller owns branch cache registration and invalidation."
  [ctx {:keys [router mount-binding mount-root groups bind-inputs]}]
  (source/with-snapshot
    (:storage ctx)
    (fn [storage authorize!]
      (let [{:keys [detached-binding] :as frozen} (view/collect-for-removal storage router mount-binding authorize!)
            binding (some-> detached-binding rows/normalize)]
        (when-not (and binding (plain-row? binding) (= "ref" (:expression-kind binding))
                       (= mount-root (:ref-fn-id binding)))
          (reject! router))
        (let [execution (context/build-context (dissoc frozen :snapshot-id :detached-binding))
              {:keys [analysis invoke]} (compile/compile-boot-stored (:base-fns ctx) execution router)
              address [[router []] (:target-path binding)]
              [route & extra] (keep (fn [[path entry]]
                                      (when (and (= address (:address entry)) (= :input-field (:kind entry))
                                                 (:whole-bindable? entry)) path))
                                    (get-in analysis [:public-input :routes]))]
          (when-not (and (seq route) (empty? extra)) (reject! router))
          (let [values (prepare storage mount-root groups authorize!
                                #(prepare-stored-factory ctx storage authorize! % bind-inputs))
                context (assoc (runtime/defer-handler-call-cache ctx) ::runtime/named-root [router invoke])]
            #(runtime/with-fresh-call-cache
               (fn [] (runtime/execute context router (route-inputs route values))))))))))
