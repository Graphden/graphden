(ns graphden.input.offline-reference-owners
  "Restore the version-aware reference readers' captured owner indexes."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.offline-borrowed-types :as borrowed]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]))


(defn- crud
  [name]
  (ids/fn-id "web.crud" name))


(def ^:private index-owners
  (into #{} (map crud) [:ref-owner-bindings :ref-owner-list-items :resolver-owner-bindings]))


(defn- written-frame
  [graph [allocation slot target edge :as frame]]
  (let [row (lookups/closest-binding-for-slot allocation slot graph)]
    (if (= [target edge] ((juxt :ref-fn-id :id) row))
      (assoc frame 0 (:fn-id row))
      frame)))


(defn- readers
  [approved? graph owner writer]
  (let [{:keys [complete? readers-by-origin]} (routes/reference-reader-index graph owner writer {})
        captured (into #{} (comp (filter (fn [[origin]] (= (:id writer) (:binding-id origin))))
                                   (mapcat val)
                                   (map #(update % :callbacks (partial mapv (partial written-frame graph)))))
                       readers-by-origin)]
    (when (and complete? (seq captured) (every? #(approved? graph %) captured))
      captured)))


(defn- predicate-domain
  [{:keys [fns fields members]} predicate field]
  (let [descriptor (:input-type-fn-id (fns predicate))
        declaration (:constraint (fns descriptor))
        proposal (some #(when (= field (:field-id %)) %) (receipt/entries declaration))
        member (some #(when (= (:membership-id proposal) (:id %)) %) (members descriptor))]
    (when (and (= [:map :uuid :any] (:type proposal))
               (= (ids/primitive-fn-id :jsonb) (:type-id proposal) (:type-fn-id (fields field)))
               (= [descriptor field (:position proposal)] ((juxt :fn-id :slot-id :position) member)))
      {:type (:type proposal) :physical (:type-id proposal)})))


(defn- existing-owner-member
  [source {:keys [fns fields members by-id]} field]
  (let [owner (crud :_ref-owner-item-owner-live)
        input (:input-type-fn-id (fns owner))
        id (ids/binding-id owner field)
        original (some #(when (= id (:id %)) %) (:binding source))
        row (by-id id)
        member-id (ids/fn-slot-id input field)]
    (when (and (= [owner field (crud :_ref-owner-item-owner-fn-index)]
                  ((juxt :fn-id :slot-id :ref-fn-id) original))
               (= [owner [] [field] "ref" (:ref-fn-id original)]
                  ((juxt :fn-id :scope-path :target-path :expression-kind :ref-fn-id) row))
               (= "owner-index" (:name (fields field))))
      (some #(when (= [member-id input field] ((juxt :id :fn-id :slot-id) %)) %) (members input)))))


(defn replay
  "Recover the original index writer and its predicate reads across heirs."
  [source plan history trusted]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        writers (filterv #(and (pending (:id %)) (index-owners (:fn-id %)) (uuid? (:ref-fn-id %))) (:binding source))
        base (ordinary/index-target source plan)
        approved? (ordinary/unary-capture-reader)
        claims (ordinary/inherited-capture-claims source base history (partial readers approved?) writers)]
    (or (when (and (= index-owners (set (map :owner claims))) (every? some? claims))
          (let [domains (into {} (keep (fn [{:keys [member reads]}]
                                        (let [field (:slot-id member)
                                              predicates (into #{} (map #(get-in base [:by-id (peek (:scope-path %)) :ref-fn-id])) reads)]
                                          (when (= 1 (count predicates))
                                            (when-let [domain (predicate-domain base (first predicates) field)]
                                              [field domain])))))
                              claims)
                known (some #(existing-owner-member source base %) (keys domains))
                ids (into (if known #{(:id known)} #{}) (map (comp :id :member)) claims)]
            (when (and known (every? #(contains? domains (get-in % [:member :slot-id])) claims))
              (when-let [declared (ordinary/install-group source plan claims (constantly true))]
                (let [typed (borrowed/attach declared (filter #(ids (:id %)) (get-in declared [:additions :fn-slot])) domains)
                      target (ordinary/index-target source typed)]
                  (when (ordinary/verifies-inherited-values? base claims trusted target) typed))))))
        plan)))
