(ns graphden.input.offline-preview-cards
  "Keep the namespace lookup and row reads of the archived gallery callback together."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-form-captures :as forms]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private card (ids/fn-id "app.editor" :_pvg-enrich-cb))
(def ^:private item (ids/slot-id card :item))


(def ^:private path-entry
  (ids/binding-list-item-id (ids/binding-id card (ids/slot-id (ids/fn-id "core.collections" :zipmap) :vals)) 2))


(defn- item-readers
  [graph writer]
  (let [entries (surface/surface-entries card graph)
        token (Object.)
        supplied (surface/translate-arguments entries {:item token})
        absent (set (:readers (routes/absent-reader-ownership graph card)))
        readers (set (:readers (routes/supplied-reader-ownership graph card :item)))
        sites (filterv #(seq (:uses %)) readers)]
    (when (and (= 7 (count readers)) (= 6 (count sites))
               (some #(= [card [] item] ((juxt :fn-id :uses :slot-id) %)) readers)
               (some #(= [path-entry writer] (:uses %)) sites)
               (every? #(and (absent %) (empty? (:callbacks %)) (= :item (:name %))
                             (routes/archived-supplied-read? graph card supplied (:slot-id %) token (:uses %) %))
                       readers))
      (sort-by :uses sites))))


(defn- projection
  [by-id lists {:keys [fn-id uses slot-id]}]
  (let [[raw path] (scoped/replay-address lists [uses [slot-id]])
        ;; The earlier effect-list conversion inserts a value call after its original edge.
        scope (into [] (mapcat (fn [id]
                                 (let [child (migration/derived-id :archived-run-effect-elements id)]
                                   (if (and (= (ids/fn-id "core.collections" :concat-operand) (:ref-fn-id (by-id id)))
                                            (= [id] (:scope-path (by-id child))))
                                     [id child] [id])))) raw)]
    (when (= fn-id (:ref-fn-id (by-id (peek scope))))
      {:id (migration/derived-id :archived-preview-item card scope path)
       :fn-id card :scope-path scope :target-path path :expression-kind "projection"
       :projection-scope-path [] :projection-path [item] :value-present false})))


(defn- checked-card?
  [source candidate trusted rows]
  (let [target (ordinary/index-target source candidate)
        checked (compile/compile-stored (view/collect-frozen card target) card trusted)
        analysis (:analysis checked)
        origin [[card []] [item]]]
    (and (= origin (get-in analysis [:public-input :routes [:item] :address]))
         (every? (fn [{:keys [id scope-path target-path]}]
                   (let [at [[card scope-path] target-path]
                         bound (get-in analysis [:scopes scope-path :bindings at])]
                     (= [id origin] [(:binding-id bound) (get-in bound [:reference :source])]))) rows))))


(defn- install
  [source base trusted stamp sites]
  (let [index (ordinary/index-target source base)
        lists (scoped/list-uses source (:by-id index) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                (:branch-id stamp))
        rows (mapv (partial projection (:by-id index) lists) sites)]
    (when (every? some? rows)
      (let [candidate (reduce #(ordinary/append-archived-projection %1 index stamp %2) base rows)]
        (when (and (= (count rows) (- (count (get-in candidate [:additions :input-binding]))
                                      (count (get-in base [:additions :input-binding]))))
                   (checked-card? source candidate trusted rows))
          candidate)))))


(defn replay
  [source plan {:keys [graph latest cuts births] :as history} trusted]
  (when-let [owner (some #(when (= path-entry (:id %)) (:ref-fn-id %)) (:binding-list-item source))]
    (let [field (ids/slot-id (ids/fn-id "app.lookups" :FnNsPathInput) :ns-id)
          writer (ids/binding-id owner field)
          birth (get births card)
          [stamp & more] (filter #(= card (:fn-id %)) (:fn-version source))
          branch (get-in source [:branch 0 :id])
          sites (when (and birth stamp (empty? more) (nil? (:deleted-at stamp))
                           (= branch (:branch-id stamp)) (= birth (:change-revision stamp))
                           (= [(ids/fn-id "app.lookups" :fn-ns-path)] (get-in (graph latest) [:fn-map owner :parent-ids]))
                           (some #(= [:cross-reference-input writer] ((juxt :code :id) %)) (:exceptions plan)))
                  (item-readers (graph latest) writer))]
      (when (and sites (every? #(= sites (item-readers (graph %) writer)) (subseq cuts >= birth < latest)))
        (let [base (forms/replay-reference-group source plan history trusted owner #{"ns-id"})]
          (when-not (identical? plan base)
            (install source base trusted stamp sites)))))))
