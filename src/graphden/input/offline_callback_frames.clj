(ns graphden.input.offline-callback-frames
  "Prove nested callback parameters at each original invocation path."
  (:require
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.renames :as renames]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(defn original-history
  "Anchor frame and type identities on one original branch. Boot primitives
   predate versioning and have their intrinsic shape from revision zero."
  [source frame-history]
  (let [[root & siblings] (:branch source)]
    (when (and root (empty? siblings) (nil? (:base-branch-id root)) (empty? (:branch-merge source)))
      (delay
        (let [versioned (into #{} (map :fn-id) (:fn-version source))
              primitives (ids/primitive-fn-ids)
              boot (for [{:keys [id name constraint parent-ids base-fn-id element-fn-id return-type-fn-id]} (:fn source)
                         :when (and (= id (primitives (keyword name))) (not (versioned id)) (empty? parent-ids)
                                    (nil? constraint) (not (or base-fn-id element-fn-id return-type-fn-id)))] [id 0])]
          (into (frame-history source (:id root)) boot))))))


(defn- prefix?
  [path target]
  (and (<= (count path) (count target)) (= path (subvec target 0 (count path)))))


(defn- invocation
  [[target uses callbacks]]
  (when-let [[_ _ callee binding :as edge] (peek callbacks)]
    (when (and (= callee target) (= binding (peek uses)))
      [edge (pop uses) (pop callbacks)])))


(defn- signature
  [graph [caller slot target binding]]
  (let [[port & more] (filter #(and (= :ref (:kind %)) (:is-fn %) (not (:produces-callable? %))
                                    (= [slot target binding] [(:slot-id %) (:ref-id %) (:id (::bindings/origin (meta %)))]))
                              (distinct (concat (bindings/collect-bindings caller graph) (bindings/collect-env-bindings caller graph))))]
    (when (and port (empty? more))
      (let [parameters (renames/hof-lambda-params target slot port caller graph)]
        (when (and (vector? parameters) (every? simple-keyword? parameters) (= (count parameters) (count (set parameters))))
          {:parameters parameters :routes (renames/hof-lambda-slot-routes target parameters graph)})))))


(defn- represented?
  [abi [edge uses callbacks] reads]
  (let [{:keys [parameters routes] :as local-signature} (abi edge)
        path (conj uses (peek edge))
        stack (conj callbacks edge)]
    (and local-signature (= (set parameters) (into #{} (map #(get-in % [:origin :parameter])) reads))
         (every? (fn [{:keys [reader origin]}]
                   (and (= (:parameter origin) (routes (:slot-id reader)))
                        (prefix? path (:uses reader)) (prefix? stack (:callbacks reader)))) reads))))


(defn- dependencies
  [graph owner frames]
  (let [owners (into #{} (mapcat #(lookups/inheritance-chain* % graph)) (cons owner (map first frames)))
        members (mapcat #(get-in graph [:fn-slots-by-fn %]) owners)
        bindings (mapcat #(get-in graph [:bindings-by-fn %]) owners)]
    (into owners (remove nil?)
          (concat (map #(get-in graph [:slot-map (:slot-id %) :type-fn-id]) (concat members bindings))
                  (map :type-override-fn-id bindings)
                  (map #(get-in graph [:fn-map % :return-type-fn-id]) owners)))))


(defn- verified-edges
  [graph abi history {:keys [birth owner callback-root value-frame]} frames reads]
  (let [instances (into #{} (keep invocation) frames)
        grouped (group-by (comp (juxt :edge :uses :callbacks) :origin) reads)]
    (when (and birth
               (if callback-root
                 (and (some (comp seq last) instances) (instances [callback-root [] []])
                      (every? #(or (= [callback-root [] []] %) (= callback-root (first (last %)))) instances))
                 (and value-frame (seq instances) (some #{value-frame} frames)))
               (every? instances (keys grouped))
               (every? #(represented? abi % (grouped %)) instances)
               (every? #(<= (@history % Long/MAX_VALUE) birth) (dependencies graph owner frames)))
      (into #{} (map first) instances))))


(defn- writer-frame
  [graph owner index {:keys [kind slot-id ref-id is-fn produces-callable?] :as port}]
  (let [id (:id (::bindings/origin (meta port)))]
    (cond
      (routes/callable-writer graph owner port)
      {:callback-root [owner slot-id ref-id id]}

      (and (= kind :ref) (uuid? id) (not is-fn) (not produces-callable?))
      (let [origin {:kind :writer :writer-kind :ref :fn-id owner :slot-id slot-id :binding-id id
                    :uses [] :callbacks [] :transport :deferred}
            frame [ref-id [id] []]]
        (when (some #(and (= :captured-value (:evaluation %))
                          (= {:fn-id ref-id :uses [id] :callbacks []} (:frame %)))
                    (get-in index [:invocations origin]))
          {:value-frame frame})))))


(defn evidence
  "Return the exact allocated edges in a writer's subtree only when every
   invocation has its own native readers and the frame history is stable."
  [graph owner index history births]
  (when (and history (:complete? index) (some (comp seq last) (:original-frames index)))
    (let [by-use (group-by (comp first second) (:original-frames index))
          positions (group-by (comp first :uses :reader) (filter #(= :positional (get-in % [:origin :kind])) (:reads index)))
          abi (memoize (partial signature graph))]
      (into {}
            (keep (fn [port]
                    (when-let [frame (writer-frame graph owner index port)]
                      (let [id (:id (::bindings/origin (meta port)))]
                        (when-let [edges (verified-edges graph abi history (assoc frame :birth (births id) :owner owner)
                                                         (by-use id) (positions id))]
                          [id edges])))))
            (bindings/collect-env-bindings owner graph)))))
