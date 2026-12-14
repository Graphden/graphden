(ns graphden.input.offline-reference-owners
  "Restore the version-aware reference readers' captured owner indexes."
  (:require
    [graphden.executor.compile.lookups :as lookups]
   [graphden.input.migration :as migration]
    [graphden.input.offline-borrowed-types :as borrowed]
    [graphden.input.offline-ordinary-captures :as ordinary]
   [graphden.input.offline-scoped :as scoped]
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


(defn- stable-readers
  [{:keys [graph latest cuts]} stamp observe]
  (when (pos-int? (:change-revision stamp))
    (let [readers (observe (graph latest))]
      (when (and (seq readers)
                 (every? #(= readers (observe (graph %))) (subseq cuts >= (:change-revision stamp) < latest)))
        readers))))


(defn- read-address
  [list-uses {:keys [uses slot-id]}]
  (scoped/replay-address list-uses [uses [slot-id]]))


(defn- query-projection
  [kind owner source-field [scope path]]
  {:id (migration/derived-id kind owner scope path)
   :fn-id owner :scope-path scope :target-path path
   :expression-kind "projection" :value-present false
   :projection-path [source-field] :projection-scope-path []})


(defn- owner-id-query-read
  [{:keys [index list-uses history stamps]} original owner]
  (let [field (ids/slot-id (crud :_owner-fn-ids-empty?) :owner-fn-ids)
        edge (get-in original [:binding-by-fn-slot [owner field]])
        stamp (ordinary/archived-writer-stamp stamps edge)
        observe (fn [graph]
                  (let [current (get-in graph [:binding-by-fn-slot [owner field]])
                        {:keys [complete? readers-by-origin]} (routes/reference-reader-index graph owner current {})]
                    (when (and (= (:id edge) (:id current)) complete?)
                      (into #{} (comp (filter (fn [[origin]] (= (:id edge) (:binding-id origin))))
                                     (mapcat val)
                                     (filter (fn [{:keys [slot-id callbacks]}]
                                               (and (empty? callbacks) (not= field slot-id)
                                                    (= "owner-fn-ids" (get-in index [:fields slot-id :name]))))))
                            readers-by-origin))))]
    (when-let [[reader & others] (seq (stable-readers history stamp observe))]
      (when (empty? others)
        [stamp (query-projection :archived-reference-query-owner-ids owner field (read-address list-uses reader))]))))


(defn replay-query-owner-ids
  "Pass the original calculated owner IDs to the version-aware identity query."
  [source plan {:keys [graph latest] :as history}]
  (let [[branch & siblings] (:branch source)]
    (if (and graph latest (uuid? (:id branch)) (empty? siblings) (nil? (:base-branch-id branch))
             (empty? (:branch-merge source)))
      (let [index (ordinary/index-target source plan)
            original (graph latest)
            lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
            data {:index index :history history
                  :list-uses (scoped/list-uses source (:by-id index) lists (:id branch))
                  :stamps {:branch (:id branch) :writers (group-by :binding-id (:binding-version source))
                           :functions (group-by :fn-id (:fn-version source))}}
            reads (mapv (partial owner-id-query-read data original)
                        (map crud [:_ref-owner-bind-owner-index :_resolver-owner-bind-owner-index
                                   :_ref-owner-item-owner-fn-index]))]
        (or (when (every? some? reads)
              (reduce (fn [out [stamp row]]
                        (let [added (ordinary/append-archived-projection out index stamp row)]
                          (if (identical? added out) (reduced nil) added)))
                      plan reads))
            plan))
      plan)))
