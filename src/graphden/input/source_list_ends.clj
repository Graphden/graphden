(ns graphden.input.source-list-ends
  "Prove an empty generated continuation from an original, fixed list use."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.list-builder :as builder]
    [graphden.input.migration :as migration]
    [graphden.packages.records.ids :as ids]))


(def ^:private zipmap-id (ids/fn-id "core.collections" :zipmap))
(def ^:private zipmap-keys (ids/slot-id zipmap-id :keys))
(def ^:private zipmap-vals (ids/slot-id zipmap-id :vals))
(def ^:private zipmap-slots #{zipmap-keys zipmap-vals})
(def ^:private sub-id (ids/fn-id "core.arithmetic" :sub))
(def ^:private sub-slot (ids/slot-id sub-id :nums))


(defn- original-prefix?
  [graph rows {:keys [owner-id target-id binding-id tail items] :as fragment}]
  (let [row (get rows target-id)]
    (and (= :open tail) (seq items) (empty? (:scope-path fragment))
         (= [target-id] (:target-path fragment))
         (= [binding-id owner-id target-id] ((juxt :id :fn-id :slot-id) row))
         (true? (:list-append row))
         (nil? (:list-closed row))
         (migration/same-edn? (builder/compiler-items fragment) (get-in graph [:items-by-binding binding-id])))))


(defn- fixed-operands?
  [parent fragments]
  (cond
    (= parent zipmap-id)
    (and (= zipmap-slots (set (map :target-id fragments)))
         (= 2 (count fragments)) (apply = (map (comp count :items) fragments))
         (every? #(and (= :value (:kind %)) (string? (:value %))) (mapcat :items fragments)))

    (= parent sub-id)
    (let [[{:keys [target-id items]} :as operands] fragments]
      (and (= sub-slot target-id) (= 1 (count operands)) (= 2 (count items))
           (every? #(or (and (= :value (:kind %)) (integer? (:value %)))
                        (and (= :ref (:kind %)) (nil? (:type %)))) items)))

    :else false))


(defn- terminal-owner?
  [graph owner prefixes rows]
  (let [slots (set (map :target-id prefixes))]
    (and (empty? (get-in graph [:children-by-fn owner]))
         (= slots (set (keys rows)))
         (every? (partial original-prefix? graph rows) prefixes)
         (not-any? (comp slots :slot-id) (surface/surface-entries owner graph)))))


(defn- fixed-owner?
  [graph owner parent prefixes rows]
  (and (fixed-operands? parent prefixes) (terminal-owner? graph owner prefixes rows)))


(defn- original-bindings
  [graph owner]
  (into {} (map (juxt :slot-id identity)) (get-in graph [:bindings-by-fn owner])))


(defn- inherited-table
  [graph by-owner leaf value-prefix leaf-rows]
  (let [[parent :as parents] (get-in graph [:fn-map leaf :parent-ids])
        [key-prefix :as inherited] (get by-owner parent)]
    (when (and (= [parent] parents) (= [zipmap-id] (get-in graph [:fn-map parent :parent-ids]))
               (= [key-prefix] inherited) (= zipmap-keys (:target-id key-prefix))
               (= #{zipmap-vals} (set (keys leaf-rows))))
      (let [parent-rows (original-bindings graph parent)
            operands [key-prefix value-prefix]]
        (when (and (= #{zipmap-keys} (set (keys parent-rows)))
                   (fixed-owner? graph leaf zipmap-id operands (merge parent-rows leaf-rows)))
          operands)))))


(defn- terminal-targets
  [graph by-owner owner fragments]
  (let [[parent :as parents] (get-in graph [:fn-map owner :parent-ids])
        [prefix] fragments]
    (when (= 1 (count parents))
      (cond
        (#{zipmap-id sub-id} parent)
        (when (fixed-owner? graph owner parent fragments (original-bindings graph owner))
          [parent fragments])

        (and (= [prefix] fragments) (= zipmap-vals (:target-id prefix)))
        (when-let [table (inherited-table graph by-owner owner prefix (original-bindings graph owner))]
          [zipmap-id table])))))


(defn certificates
  "Recover empty tails only for complete, unchanged prefixes of audited
   native operands. Retain the exact original inbound reference identities."
  [graph incoming fragments]
  (when graph
    (let [by-owner (group-by :owner-id fragments)
          targets (for [[target fragments] by-owner
                        :let [[native operands] (terminal-targets graph by-owner target fragments)]
                        :when operands
                        :let [uses (into #{} (comp (filter #(= :ref-fn-id (:kind %))) (map (comp :id :row))) (get @incoming target))]
                        {:keys [builder-id owner-id target-id]} operands]
                    [builder-id {:origin (builder/origin owner-id target-id)
                                 :targets {target uses}
                                 :polymorphic? (= native zipmap-id)}])]
      (reduce (fn [result [builder-id evidence]]
                (update result builder-id #(if % (update % :targets merge (:targets evidence)) evidence)))
              {} targets))))


(defn record-default-ends
  "Recover both original continuations only at a checked use of a terminal
   record-producing invocation. Other callers keep their independent inputs."
  [graph incoming fragments requested]
  (when (and graph (seq requested))
    (let [by-owner (group-by :owner-id fragments)]
      (into #{}
            (for [[owner calls] requested
                  :let [prefixes (get by-owner owner)
                        by-slot (into {} (map (juxt :target-id :items)) prefixes)
                        literals (get by-slot zipmap-keys)
                        values (get by-slot zipmap-vals)]
                  :when (and (= [zipmap-id] (get-in graph [:fn-map owner :parent-ids]))
                             (= 2 (count prefixes)) (= zipmap-slots (set (keys by-slot)))
                             (seq literals) (= (count literals) (count values) (count (set (map :value literals))))
                             (every? #(and (= :value (:kind %)) (keyword? (:value %))) literals)
                             (every? #(and (= :ref (:kind %)) (nil? (:type %))) values)
                             (terminal-owner? graph owner prefixes (original-bindings graph owner)))
                  :let [uses (into #{} (comp (filter #(= :ref-fn-id (:kind %)))
                                             (map (comp :id :row)) (filter calls))
                                   (get @incoming owner))]
                  call uses
                  {:keys [builder-id]} prefixes]
              [owner call builder-id])))))
