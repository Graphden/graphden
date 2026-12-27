(ns graphden.input.source-terminal-bindings
  "Certify a pair of empty continuations on one record producer invocation."
  (:require
    [graphden.executor.compile.surface :as legacy-surface]
    [graphden.input.analysis :as analysis]
    [graphden.input.list-builder :as list-builder]
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]
    [graphden.input.source-list-ends :as list-ends]
    [graphden.input.source-reader-writers :as writers]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(defn- default-parser-uses
  [checked]
  (let [wanted (group-by :default-source
                         (for [{:keys [configured-contract]} (vals (:scopes checked))
                               field (tree-seq :fields :fields configured-contract)
                               :when (and (seq (:fields field)) (:default-source field))] field))]
    (into {}
          (keep (fn [{:keys [from to mode binding-id target-fn-id]}]
                  (when (and (= :value mode) (wanted from))
                    (let [[[root path]] from
                          bound (get-in checked [:scopes path :bindings from])]
                      (when (and (uuid? binding-id) (= binding-id (:binding-id bound))
                                 (= :value (get-in bound [:reference :mode]))
                                 (= {:kind :ref :fn-id target-fn-id} (:expression bound))
                                 (= to [root (conj path binding-id)])
                                 (= target-fn-id (get-in checked [:scopes (second to) :fn-id])))
                        [to {:parser target-fn-id :demands (mapv :type (wanted from))}])))))
          (:dependencies checked))))


(defn binding-rows
  [{:keys [context options]} root graph]
  (let [checked (analysis/analyze-effective-input context root options)
        uses (default-parser-uses checked)
        zip-id (ids/fn-id "core.collections" :zipmap)
        slots (into {} (map (fn [k] [k [(ids/slot-id zip-id k)]])) [:keys :vals])
        requested (reduce (fn [m [[_ path] {:keys [parser]}]] (update m parser (fnil conj #{}) (peek path))) {} uses)
        fragments (:source-list-fragments context)
        incoming (when graph (or (::writers/incoming graph) (delay (writers/incoming-uses graph))))
        visible-slots (when (and graph (seq uses)) (into #{} (map :slot-id) (legacy-surface/surface-entries root graph)))
        ends (when graph (list-ends/record-default-ends graph incoming (vals fragments) requested))
        rows (for [{:keys [kind name address]} (vals (get-in checked [:public-input :routes]))
                   :let [[[owner path] [field :as target]] address
                         node (get-in checked [:scopes path])
                         fragment (get fragments (:fn-id node))
                         {:keys [builder-id tail-id owner-id target-id binding-id]} fragment
                         parent (when (seq path) [owner (pop path)])
                         {:keys [parser demands]} (uses parent)
                         native (get-in checked [:scopes (second parent) :signature-source])
                         root-entry (:root-entry native)
                         abi (:signature-source node)]
                   :when (and (= root owner) (= :tail name) (= :input-field kind) (= [tail-id] target)
                              parser (= parser owner-id) (= :open (:tail fragment))
                              (= zip-id (:base-fn-id native) (:fn-id root-entry)) (= slots (:argument-paths native))
                              (= ['{:keys [:list k] :vals [:list v]} '[:map k v] #{}]
                                 ((juxt :args :return :effects) root-entry))
                              (= builder-id (:fn-id node) (:base-fn-id abi)) (= (peek path) binding-id)
                              (= target (get-in abi [:argument-paths :tail]))
                              (= (list-builder/origin parser target-id)
                                 (select-keys fragment [:builder-id :tail-id :owner-id :target-id :binding-id]))
                              (not (contains? visible-slots target-id))
                              (or (nil? graph)
                                  (contains? ends [parser (peek (second parent)) builder-id])))]
               {:parent parent :slot target-id :demands demands
                :elements (mapv (fn [name]
                                  (let [field [[owner path] (get-in abi [:argument-paths name])]
                                        entry (get-in node [:bindings field])]
                                    (case (get-in entry [:reference :mode])
                                      :literal (get-in entry [:expression :value])
                                      :value (get-in entry [:reference :actual-type])
                                      nil)))
                                (get-in abi [:generated-list :operands]))
                :row (rows/normalize {:kind :input-binding :id (migration/derived-id :scoped-literal-read root path field)
                                      :fn-id root :scope-path path :target-path target
                                      :expression-kind "value" :value-present true :value []})})
        required (set (map first (vals slots)))]
    (->> (vals (group-by :parent rows))
         (filter (fn [rows]
                   (let [by-slot (into {} (map (juxt :slot :elements)) rows)
                         names (get by-slot (first (:keys slots))) types (get by-slot (first (:vals slots)))
                         prefix (zipmap names types)]
                     (and (= 2 (count rows)) (= required (set (keys by-slot))) (seq names)
                          (= (count prefix) (count names) (count types)) (every? keyword? names)
                          (every? (fn [record]
                                    (and (types/record-type? record) (= (set names) (set (keys record)))
                                         (every? (fn [[k t]] (and (some? (get prefix k)) (types/subtype? (get prefix k) t))) record)))
                                  (:demands (first rows)))))))
         (mapcat #(map :row %)) (sort-by :id) vec)))
