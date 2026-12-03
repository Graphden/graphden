(ns graphden.input.resolvers
  "Stored-value resolver arguments. Resolver evaluation is distinct from
   expected-type ref dispatch and receives no ambient caller arguments."
  (:require
    [graphden.input.capture :as capture]
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.rows :as rows]
    [graphden.input.surface :as surface]
    [graphden.types.check.literals :as literals]))


(defn mark-boundaries
  "A resolver uses the existing top-level single-argument invocation law.
   Its internal captures may read its own inputs, never the caller's scope."
  [graph]
  (assoc graph :lexical-boundaries
         (into #{} (comp (filter #(= :resolved-value (:mode %))) (map (comp second :to)))
               (:dependencies graph))))


(defn- arguments
  [field]
  (if (= :reference-inputs (:kind field))
    (mapcat arguments (:fields field))
    (if (:whole-bindable? field)
      [field]
      (mapcat arguments (:fields field)))))


(defn bind-argument
  "Consume zero or one effective parameter with the stored literal. Zero
   ignores the argument, preserving the existing variadic-ignore behavior.
   Derived argument facts have addresses but are not authored binding rows."
  [graph {:keys [from to]}]
  (let [fields (:fields (surface/input-at-scope graph (second to)))
        parameters (vec (mapcat arguments fields))]
    (when (> (count parameters) 1)
      (context/reject! :resolver-arity {:address from :parameter-count (count parameters)}))
    (if-let [{:keys [address]} (first parameters)]
      (let [expression (get-in graph [:scopes (second (first from)) :bindings from :expression])
            [scope path] address
            expected (:type (descriptor/node-at (get-in graph [:scopes (second scope) :configured-contract]) path))]
        (-> graph
            (assoc-in [:resolver-arguments address]
                      {:source-address from :value (:value expression)
                       :expected-type expected :actual-type (literals/classify-literal (:value expression))})
            (update :hidden-input-addresses conj address)))
      graph)))


(defn- owned-row?
  [graph [_ use-path] row]
  (let [path (rows/uuid-path (:scope-path row))
        depth (- (count use-path) (count path))]
    (and (not (neg? depth)) (= path (subvec use-path depth))
         (some #{(:fn-id row)} (get-in graph [:scopes (subvec use-path 0 depth) :declaration-order])))))


(defn- call-inputs
  [graph rows by-caller {:keys [from to target-fn-id binding-id]}]
  (let [[scope field] from
        caller (get-in graph [:scopes (second scope) :bindings from])
        expression (:expression caller)
        row (get rows binding-id)
        derived (get by-caller from)
        address (ffirst derived)
        visible (update graph :hidden-input-addresses disj address)
        parameters (mapcat arguments (:fields (surface/input-at-scope visible (second to))))]
    (when-not (and (= to [(first scope) (conj (second scope) binding-id)])
                   (= :resolved-value (get-in caller [:reference :mode]))
                   (= target-fn-id (:resolver-fn-id expression) (:resolver-fn-id row)
                      (get-in graph [:scopes (second to) :fn-id]))
                   (= binding-id (:id row) (:binding-id caller))
                   (= (:fn-id row) (:origin-fn-id caller)) (owned-row? graph scope row)
                   (= "value" (:expression-kind row)) (true? (:value-present row))
                   (= field (rows/uuid-path (:target-path row)))
                   (capture/safe-value? (:value row))
                   (= expression {:kind :value :resolver-fn-id target-fn-id :value (:value row)})
                   (<= (count derived) 1) (= (mapv :address parameters) (mapv key derived)))
      (context/reject! :resolver-call-evidence-required {:address from}))
    (when address
      (let [field (first parameters)
            input (second (first derived))]
        (when-not (and (contains? (:hidden-input-addresses graph) address)
                       (= (:completion-type field) (:expected-type input))
                       (= (:value row) (:value input)) (= (:actual-type input) (literals/classify-literal (:value row))))
          (context/reject! :resolver-argument-evidence-required {:address address})))
      [address {:field (first parameters) :value (:value row)}])))


(defn lowering
  "Authorize a stored resolver call and reconstruct its sole effective argument
   from the physical value binding. Retain record field addresses for ordinary
   named input routing and per-leaf validation."
  [graph rows]
  (when (or (seq (:lexical-boundaries graph)) (seq (:resolver-arguments graph)))
    (let [calls (filter #(= :resolved-value (:mode %)) (:dependencies graph))
          graph (assoc graph ::surface/dependency-indices
                       (into {} (map-indexed (fn [i edge] [(:from edge) i])) (:dependencies graph)))
          by-caller (group-by (comp :source-address val) (:resolver-arguments graph))
          scopes (set (map :to calls))
          inputs (into {} (keep (partial call-inputs graph rows by-caller)) calls)]
      (when-not (and (= (set (keys (:resolver-arguments graph))) (set (keys inputs)))
                     (= (set (map second scopes)) (:lexical-boundaries graph)))
        (context/reject! :resolver-argument-evidence-required {}))
      (let [records (into {} (filter (comp :fields :field val)) inputs)]
        {:inputs (update-vals (apply dissoc inputs (keys records)) :value)
         :records records :scopes scopes
         :record-fields (into {} (mapcat (fn [{:keys [field]}]
                                           (map (juxt :address identity) (tree-seq :fields :fields field)))) (vals records))}))))


(defn check-boundaries!
  "Inline a closed resolver in the caller's frame only if its address graph
   cannot receive ambient arguments or export its cells to the caller."
  [{:keys [scopes inputs record-fields] :as plan} expressions all-scopes closures]
  (when plan
    (let [callback-inputs (into #{} (mapcat (fn [[_ c]] (map :address (:call-sites c)))) closures)
          boundary (reduce (fn [m [root path :as scope]]
                             (assoc m scope (if (scopes scope) scope (when (seq path) (m [root (pop path)])))))
                           {} (sort-by (comp count second) (keys all-scopes)))]
      (doseq [[address {:keys [op source default-source scope lexical-value-owner resolver-call?]}] expressions
              :let [local (boundary (first address))]]
        (when (or (and local (= :supplied op) (not (contains? record-fields address)) (not (callback-inputs address)))
                  (and local (= :closure op) (not (and (contains? closures address) (= local (boundary scope))
                                                       (every? #(= local (boundary (first %)))
                                                               (let [{:keys [external-addresses capture-sources]} (closures address)]
                                                                 (concat external-addresses (keys capture-sources) (vals capture-sources)))))))
                  (and source (not= local (boundary (first source))))
                  (and default-source (not= local (boundary (first default-source))))
                  (and lexical-value-owner (not= local (boundary lexical-value-owner)))
                  (and (= :invoke op) (if resolver-call?
                                        (not (scopes scope))
                                        (not= local (boundary scope)))))
          (context/reject! :resolver-boundary-required {:address address})))
      (doseq [[address field] record-fields
              :let [expr (get expressions address)]]
        (when-not (and (boundary (first address)) (= (:completion-type field) (:type expr))
                       (not (callback-inputs address))
                       (if (contains? field :fields)
                         (and (= :record (:op expr)) (= (mapv (juxt :name :address) (:fields field)) (:fields expr)))
                         (= :supplied (:op expr))))
          (context/reject! :resolver-argument-evidence-required {:address address})))
      (doseq [address (keys inputs)]
        (when-not (and (boundary (first address)) (get-in expressions [address :resolver-argument?]))
          (context/reject! :resolver-argument-evidence-required {:address address}))))))
