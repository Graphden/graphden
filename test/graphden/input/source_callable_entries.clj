(ns graphden.input.source-callable-entries
  (:require
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.renames :as renames]
    [graphden.executor.registry.core :as registry]
    [graphden.input.source-reader-writers :as writers]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.slot-resolution :as slots]
    [graphden.types.core :as types]))


(defn- callers
  [graph starting]
  (loop [todo (seq starting) seen #{}]
    (if-let [caller (first todo)]
      (if (seen caller)
        (recur (next todo) seen)
        (recur (concat (get-in graph [:children-by-fn caller]) (next todo)) (conj seen caller)))
      seen)))


(defn- classified-entry
  [graph target caller rows entry]
  (let [slot (:slot-id entry)
        row (if (:env-name entry)
              (lookups/closest-binding-for-slot caller slot graph)
              (#'bindings/effective-binding caller slot graph))
        base {:owner caller :target-fn-id target :slot-id slot :binding-slot-id (:slot-id row) :binding-id (:id row)}]
    (if (and (some #{row} rows) (uuid? (:id row))
             (= (:id row) (ids/binding-id (:fn-id row) (:slot-id row)))
             (= target (:ref-fn-id row))
             (= :ref (:kind entry)))
      (if (and (:is-fn entry) (not (:produces-callable? entry)))
        (try
          (let [parameters (renames/hof-lambda-params target slot entry caller graph)]
            (assoc base :mode :callback :parameters parameters
                   :positional (renames/hof-lambda-slot-routes target parameters graph)
                   :captured (renames/build-hof-translation target parameters graph)))
          (catch clojure.lang.ExceptionInfo error
            (if (= :compile/ambiguous-lambda-params (:type (ex-data error)))
              (assoc base :mode :unproved :reason :ambiguous-parameters)
              (throw error))))
        (assoc base :mode :value))
      (assoc base :mode :unproved :reason :unproved-physical-binding))))


(defn- schema-type
  [type]
  (binding [types/*type-aliases-override* (atom {})]
    (types/resolve-alias (if (= :sequence type) [:list :any] type))))


(defn- list-operand
  [prepared graph roots slot-id]
  (loop [slot-id slot-id seen #{}]
    (when (and (uuid? slot-id) (not (seen slot-id)) (< (count seen) 32))
      (let [slot (get-in graph [:slot-map slot-id])
            owner (get-in graph [:fn-by-slot slot-id])
            row (get-in graph [:fn-map owner])
            native (get roots owner)
            field (some-> (:name slot) keyword)
            definition (when (string? (:name row))
                         (get (:defs-by-name prepared) (keyword (or (:namespace-id row) "") (:name row))))
            declared (when definition (slots/slot-type-of (slots/own-ref definition (:defs-by-name prepared)) field (:defs-by-name prepared)))]
        (if (and native declared (= owner (:fn-id native))
                 (= owner (ids/fn-id (:namespace definition) (:name definition)))
                 (= [(:namespace-id row) (:name row)] [(:namespace native) (some-> (:name native) name)])
                 (empty? (:parent-ids row)) (= slot-id (ids/slot-id owner field))
                 (contains? (:args native) field)
                 (= (schema-type declared) (schema-type (get-in native [:args field]))))
          {:fn-id owner :slot-id slot-id :argument field :type declared}
          (recur (:source-slot-id slot) (conj seen slot-id)))))))


(defn- list-context
  [prepared graph roots target caller edges entry position item]
  (let [edge (some #(when (= item (:row %)) %) edges)
        binding (some #(when (= (:binding-id edge) (:id %)) %) (get-in graph [:bindings-by-fn (:owner edge)]))
        operand (list-operand prepared graph roots (:slot-id entry))]
    (if (and edge operand (uuid? (:id item)) (= target (:ref-fn-id item))
             (= (:binding-id edge) (:binding-id item) (:id binding))
             (= (:id binding) (ids/binding-id (:fn-id binding) (:slot-id binding)))
             (= (:id item) (ids/binding-list-item-id (:id binding) (:position item)))
             (some #{item} (get-in graph [:items-by-binding (:binding-id edge)]))
             (not (or (:projection-slot-id item) (some? (:value item)))))
      {:owner caller :target-fn-id target :mode :value :slot-id (:slot-id entry)
       :binding-slot-id (:slot-id binding) :binding-id (:id binding)
       :list-item-id (:id item) :item-position (:position item) :effective-position position
       :item-owner (:owner edge) :uses [(:id item)] :list-operand operand
       :entry-kind (if (:env-name entry) :environment-list :native-list) :lazy-seq? (:lazy-seq? entry)}
      {:owner caller :target-fn-id target :mode :unproved :reason :unproved-list-value-entry})))


(defn- caller-contexts
  [prepared graph roots target caller edges]
  (let [chain (set (lookups/inheritance-chain* caller graph))
        relevant (filter #(chain (:owner %)) edges)
        rows (keep #(when (= :ref-fn-id (:kind %)) (:row %)) relevant)
        lists (filter #(= :list (:kind %)) relevant)
        entries (concat (bindings/collect-bindings caller graph) (bindings/collect-env-bindings caller graph))]
    (vec (concat
           (map #(classified-entry graph target caller rows %) (filter #(= target (:ref-id %)) entries))
           (for [entry entries :when (= :seq (:kind entry))
                 [position item] (map-indexed vector (:items entry)) :when (= target (:ref-fn-id item))]
             (list-context prepared graph roots target caller lists entry position item))))))


(defn callable-entry-coverage
  "Enumerate effective original reference and list-item call sites, including
   inherited callers, from the immutable corpus graph and incoming-use index.
   List items follow actual value dispatch; sparse callbacks need separate
   per-key presence evidence."
  [prepared target graph]
  (let [roots (:graphden.input.source-legacy-readers/frozen-roots prepared)
        incoming (::writers/incoming graph)]
    (if (and roots incoming (get-in graph [:fn-map target]))
      (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
                registry/*per-org-rich-override* (atom {})]
        (let [edges (get @incoming target)
              refs (filterv #(contains? #{:ref-fn-id :list} (:kind %)) edges)
              caller-ids (sort (callers graph (map :owner refs)))
              contexts (into [] (mapcat #(caller-contexts prepared graph roots target % refs))
                             (filter (:fn-map graph) caller-ids))
              reason (or (when (some #(not (contains? #{:ref-fn-id :list} (:kind %))) edges) :non-reference-entry)
                         (when-not (every? (:fn-map graph) caller-ids) :missing-original-caller)
                         (some :reason contexts)
                         (when (some #(< 1 (count (:parameters %))) contexts) :sparse-callback-presence))]
          (cond-> {:complete? (nil? reason) :contexts contexts}
            reason (assoc :reason reason))))
      {:complete? false :reason :missing-original-entry-graph :contexts []})))


(defn named-value-frames
  "Reach the target from each original public named caller. Every inherited
   reference and list operand is classified by its physical original site.
   Unknown incoming dispatch or a recursive path requires separate evidence."
  [prepared target graph]
  (let [sites (memoize #(callable-entry-coverage prepared % graph))]
    (loop [todo [[target [] [] #{}]] frames #{}]
      (if-let [[caller uses callbacks ancestry] (peek todo)]
        (let [{:keys [complete? contexts]} (sites caller)
              frame (cond-> [caller uses] (seq callbacks) (conj callbacks))]
          (cond
            (frames frame) (recur (pop todo) frames)
            (or (ancestry caller) (not complete?) (>= (count frames) 8192)
                (not-every? #(and (contains? #{:value :callback} (:mode %)) (= caller (:target-fn-id %))
                                  (uuid? (:owner %)) (uuid? (or (:list-item-id %) (:binding-id %)))) contexts)) nil
            :else
            (recur (into (pop todo) (map (fn [site]
                                           [(:owner site) (into [(or (:list-item-id site) (:binding-id site))] uses)
                                            (if (= :callback (:mode site))
                                              (into [[(:owner site) (:slot-id site) caller (:binding-id site)]] callbacks) callbacks)
                                            (conj ancestry caller)])) contexts)
                   (conj frames frame))))
        (sort-by pr-str frames)))))
