(ns graphden.input.source-mapped-captures
  "Check every physical input of a mapped graph against its independent source closure."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.input.list-builder :as lists]
    [graphden.input.source-read-checks :as reads]
    [graphden.input.variables :as variables]))


(defn- nested?
  [[root prefix] [owner path]]
  (and (= root owner) (<= (count prefix) (count path)) (= prefix (subvec path 0 (count prefix)))))


(defn- original-tail?
  [snapshot graph [[_ path] [field]]]
  (let [node (get-in graph [:scopes path])
        builder (:fn-id node)
        {:keys [tail-id owner-id target-id] :as fragment} (get-in snapshot [:source-list-fragments builder])]
    (and fragment (= field tail-id)
         (= (lists/origin owner-id target-id)
            (select-keys fragment [:owner-id :target-id :binding-id :builder-id :tail-id]))
         (= owner-id (get-in node [:signature-source :generated-list :owner-id])))))


(defn- projected-writer?
  [snapshot verify after address]
  (let [binding (reads/binding-at after address)
        from (get-in binding [:reference :source])
        writer (reads/binding-at after from)
        [slot] (second address)
        [field] (second from)
        inherited (get-in snapshot [:source-inherited-readers (:binding-id binding)])
        original (:row inherited)
        reader-id (when (and (= (:binding-id binding) (:id original)) (= (:origin-fn-id binding) (:fn-id original))
                             (= [slot] (:target-path original)) (= [field] (:projection-path original))
                             (= [] (:projection-scope-path original))
                             (= (second (first address)) (into (second (first from)) (:scope-path original)))
                             (= original (get-in snapshot [:bindings (:binding-id binding)])))
                    (:reader inherited))]
    (and verify (= :projection (get-in binding [:reference :mode]))
         (= {:kind :projection :scope (first from) :path [field]} (:expression binding))
         (= :value (get-in writer [:reference :mode])) (= :ref (get-in writer [:expression :kind]))
         (nested? (first from) (first address))
         (verify (or reader-id slot) (:origin-fn-id writer) field (:binding-id writer) (get-in writer [:expression :fn-id])))))


(defn- writers-complete?
  [snapshot after use-scope {:keys [captured writes-captured-slot?]}]
  (let [occurrences (for [[scope contract] (get-in after [:public-input :scope-contracts])
                          :when (nested? use-scope scope)
                          {:keys [id name]} (:fields contract)
                          :when (contains? captured id)]
                      [scope [id] name])]
    (and (= (set (keys captured)) (into #{} (map (comp first second)) occurrences))
         (every? (fn [[scope [slot :as fields] name]]
                   (and (= name (get captured slot)) (projected-writer? snapshot writes-captured-slot? after [scope fields])))
                 occurrences))))


(defn original-routes?
  [snapshot original after [root prefix :as use-scope] witness {:keys [call-sites external-captures]}]
  (let [leaves (for [[names route] (get-in original [:public-input :routes]) :when (= :input-field (:kind route))] (assoc route :names names))
        rebase (fn [{[[_ path] fields] :address}] [[root (into prefix path)] fields])
        params (:positional witness)
        positional (filter #(= (:name %) (get params (:origin-field-id %))) leaves)
        residual (remove (set positional) leaves)
        sites (into {} (map (juxt :target :parameter)) call-sites)]
    (and (= (:fn-id original) (get-in after [:scopes prefix :fn-id]))
         (= (count sites) (count call-sites))
         (= sites (into {} (map (juxt rebase :name)) positional))
         (= (frequencies external-captures) (frequencies (map #(hash-map :target (rebase %) :value-path (subvec (:names %) 1)) residual)))
         (every? #(and (= :tail (:name %)) (false? (:required %)) (false? (:required-now? %))
                       (original-tail? snapshot original (:address %))) residual)
         (writers-complete? snapshot after use-scope witness))))


(defn lookup-parameter
  "Match the original positional translation, every nested physical read and
   all remaining captures before using the narrower dictionary domain."
  [snapshot original after [[_ path] [slot] :as address] row]
  (let [use-scope [(first (first address)) (conj path (:id row))]
        {:keys [parameters call-sites captures original-parameters] :as closure} (get-in after [:closures address])]
    (when (and original-parameters (= [] captures) (= 1 (count parameters))
               (every? #(= [] (:value-path %)) call-sites))
      (let [readers (:source-env-callback-readers snapshot)
            witness (when readers (readers slot (:ref-fn-id row) (:id row)))
            sites (into {} (map (fn [{:keys [parameter target]}] [(first (second target)) parameter])) call-sites)]
        (when (and (= original-parameters (select-keys witness [:parameters :positional])
                      {:parameters parameters :positional sites})
                   (original-routes? snapshot original after use-scope witness closure))
          (let [domain (variables/nullable-lookup-domain
                         (map (fn [{[[root scope] fields] :target}]
                                (when (= root (first use-scope))
                                  (:type (descriptor/find-node (get-in after [:scopes scope :configured-contract]) fields))))
                              call-sites))]
            (when domain {(first parameters) domain})))))))
