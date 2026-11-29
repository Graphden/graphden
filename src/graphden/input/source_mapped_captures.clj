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


(defn- rebase
  [[root prefix] [[_ path] fields]]
  [[root (into prefix path)] fields])


(defn- local-writer?
  [snapshot original after use-scope [scope [slot] :as address]]
  (let [{:keys [binding-id origin-fn-id expression reference]} (reads/binding-at original address)
        current (reads/binding-at after (rebase use-scope address))
        row (get-in snapshot [:bindings binding-id])]
    (and (uuid? origin-fn-id) (uuid? binding-id) (uuid? slot)
         (= binding-id (:binding-id current) (:id row))
         (= origin-fn-id (:origin-fn-id current) (:fn-id row))
         (some #{origin-fn-id} (get-in original [:scopes (second scope) :declaration-order]))
         (= [] (:scope-path row)) (= [slot] (:target-path row))
         (= expression (:expression current))
         (case (:expression-kind row)
           "ref" (and (uuid? (:ref-fn-id row)) (= {:kind :ref :fn-id (:ref-fn-id row)} expression)
                      (= :value (:mode reference) (get-in current [:reference :mode])))
           "value" (and (true? (:value-present row)) (nil? (:resolver-fn-id row))
                        (= {:kind :value :value (:value row)} expression))
           false))))


(defn- scoped-reference-writer?
  [snapshot original after use-scope origin relative [_ fields :as source]]
  (let [{:keys [binding-id origin-fn-id expression reference]} (reads/binding-at original source)
        next-writer (reads/binding-at after (rebase use-scope source))
        row (get-in snapshot [:bindings binding-id])
        certificate (get-in snapshot [:source-scoped-references binding-id])]
    (and (uuid? binding-id) (= binding-id (:id row) (:binding-id next-writer))
         (= row (:row certificate)) (= [[origin relative] fields] (:address certificate))
         (= origin origin-fn-id (:origin-fn-id next-writer) (:fn-id row))
         (= relative (:scope-path row)) (= fields (:target-path row))
         (= "ref" (:expression-kind row)) (uuid? (:ref-fn-id row))
         (= {:kind :ref :fn-id (:ref-fn-id row)} expression (:expression next-writer))
         (= :value (:mode reference) (get-in next-writer [:reference :mode])))))


(defn- local-projection-writer?
  [snapshot original after use-scope [[root path] fields :as address]]
  (let [{:keys [binding-id origin-fn-id expression reference]} (reads/binding-at original address)
        current (reads/binding-at after (rebase use-scope address))
        row (get-in snapshot [:bindings binding-id])
        [[source-root source-path] source-fields :as source] (:source reference)
        relative (:projection-scope-path row)
        depth (- (count path) (count (:scope-path row)))
        declaration (when (>= depth 0) (subvec path 0 depth))
        replayed-source (when (vector? source-path) (rebase use-scope source))]
    (and (uuid? binding-id) (= binding-id (:id row) (:binding-id current))
         (= origin-fn-id (:fn-id row) (:origin-fn-id current))
         (= "projection" (:expression-kind row)) (= fields (:target-path row))
         (vector? relative) (= source-fields (:projection-path row))
         (= (:fn-id original) root source-root) replayed-source declaration
         (= path (into declaration (:scope-path row))) (= source-path (into declaration relative))
         (some #{origin-fn-id} (get-in original [:scopes declaration :declaration-order]))
         (= {:kind :projection :scope (first source) :path source-fields} expression)
         (= :projection (:mode reference) (get-in current [:reference :mode]))
         (= replayed-source (get-in current [:reference :source]))
         (= {:kind :projection :scope (first replayed-source) :path source-fields} (:expression current))
         (if (empty? relative)
           (local-writer? snapshot original after use-scope source)
           (scoped-reference-writer? snapshot original after use-scope origin-fn-id relative source)))))


(defn writers-complete?
  "Every captured physical slot keeps its projected or local legacy writer."
  [snapshot original after [_ prefix :as use-scope] {:keys [captured writes-captured-slot?]}]
  (let [occurrences (for [[scope contract] (get-in after [:public-input :scope-contracts])
                          :when (nested? use-scope scope)
                          {:keys [id name]} (:fields contract)
                          :when (contains? captured id)]
                      [scope [id] name])]
    (and (= (set (keys captured)) (into #{} (map (comp first second)) occurrences))
         (every? (fn [[[_ path :as scope] [slot :as fields] name]]
                   (let [original-address [[(:fn-id original) (subvec path (count prefix))] fields]]
                     (and (= name (get captured slot))
                          (or (projected-writer? snapshot writes-captured-slot? after [scope fields])
                              ;; A bound value inside the callback keeps its local producer.
                              ;; The legacy surface can also enumerate that same native slot by name.
                              (local-writer? snapshot original after use-scope original-address)
                              (local-projection-writer? snapshot original after use-scope original-address)))))
                 occurrences))))


(defn original-routes?
  [snapshot original after [_ prefix :as use-scope] witness {:keys [call-sites external-captures]}]
  (let [leaves (for [[names route] (get-in original [:public-input :routes]) :when (= :input-field (:kind route))] (assoc route :names names))
        rebase-route (comp (partial rebase use-scope) :address)
        params (:positional witness)
        positional (filter #(= (:name %) (get params (:origin-field-id %))) leaves)
        residual (remove (set positional) leaves)
        sites (into {} (map (juxt :target :parameter)) call-sites)]
    (and (= (:fn-id original) (get-in after [:scopes prefix :fn-id]))
         (= (count sites) (count call-sites))
         (= sites (into {} (map (juxt rebase-route :name)) positional))
         (= (frequencies external-captures) (frequencies (for [route residual] {:target (rebase-route route) :value-path (subvec (:names route) 1)})))
         (every? #(and (= :tail (:name %)) (false? (:required %)) (false? (:required-now? %))
                       (original-tail? snapshot original (:address %))) residual)
         (writers-complete? snapshot original after use-scope witness))))


(defn lookup-parameter
  "Match the original positional translation, every nested physical read and
   all remaining captures before using the narrower dictionary domain."
  [snapshot original after [[_ path] [slot] :as address] row]
  (let [use-scope [(ffirst address) (conj path (:id row))]
        {:keys [parameters call-sites captures original-parameters] :as closure} (get-in after [:closures address])]
    (when (and original-parameters (= [] captures) (= 1 (count parameters))
               (every? #(= [] (:value-path %)) call-sites))
      (let [readers (:source-env-callback-readers snapshot)
            witness (when readers (readers slot (:ref-fn-id row) (:id row)))
            sites (into {} (map (fn [{:keys [parameter target]}] [(first (second target)) parameter])) call-sites)]
        (when (and (= original-parameters (select-keys witness [:parameters :positional])
                      {:parameters parameters :positional sites})
                   (original-routes? snapshot original after use-scope witness closure))
          (when-let [domain (variables/nullable-lookup-domain
                              (map (fn [{[[root scope] fields] :target}]
                                     (when (= root (first use-scope))
                                       (:type (descriptor/find-node (get-in after [:scopes scope :configured-contract]) fields))))
                                   call-sites))]
            {(first parameters) domain}))))))
