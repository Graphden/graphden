(ns graphden.input.offline-marketplace-cards
  "Give the two aggregation callbacks one group parameter each. Keep
   the card's existing standalone descendants and their bindings intact."
  (:require
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private market (partial ids/fn-id "app.marketplace"))
(def ^:private card (market :marketplace-card))
(def ^:private aggregate (market :_mkv-agg))
(def ^:private fold (market :marketplace-cards-fold))
(def ^:private live (market :marketplace-cards-over))
(def ^:private map-func (ids/slot-id (ids/fn-id "core.hof" :map) :func))
(def ^:private edge (ids/binding-id fold map-func))
(def ^:private callback (migration/derived-id :card-fold-adapter edge))
(def ^:private carrier (migration/input-type-record {:id callback}))
(def ^:private json (ids/primitive-fn-id :jsonb))


(defn- observations
  [graph lists]
  (let [addresses (fn [id arg n]
                    (let [readers (:readers (routes/supplied-reader-ownership graph id arg))
                          paths (set (map #(scoped/replay-address lists [(:uses %) [(:slot-id %)]]) readers))]
                      (prove! (and (= n (count readers) (count paths))
                                   (every? #(and (= arg (:name %)) (empty? (:callbacks %))) readers)))
                      (sort paths)))]
    [(addresses card :item 21) (addresses aggregate :value 3)]))


(defn- port
  [owner input label addresses]
  (let [field (ids/slot-id owner label)]
    {:slot {:id field :name (name label) :type-fn-id (ids/primitive-fn-id :sequence) :required false}
     :member {:fn-id input :slot-id field :position 2 :id (ids/fn-slot-id input field)}
     :rows (mapv #(paths/project owner field %) addresses)}))


(defn- inherited
  [index]
  (let [fields (get-in index [:members (get-in index [:fns card :input-type-fn-id])])]
    (prove! (= #{0 1} (set (map :position fields))))
    (mapv (fn [m]
            {:member (assoc m :fn-id (:id carrier) :id (ids/fn-slot-id (:id carrier) (:slot-id m)))}) fields)))


(defn- adapter
  [source plan index [items values]]
  (let [event (one (filter #(= fold (:fn-id %)) (:fn-version source)))
        definition {:id callback :parent-ids [card] :input-type-fn-id (:id carrier)
                    :name (str "_marketplace-card-" callback) :lambda-params ["item"]
                    :namespace-id (get-in index [:fns fold :namespace-id])}
        stamp (fn [f]
                (merge (select-keys event [:branch-id :change-id :change-revision :created-at :author-id :author-label])
                       (select-keys f [:name :input-type-fn-id :lambda-params])
                       {:fn-id (:id f) :id (migration/derived-id :marketplace-callback-version (:id f) (:id event))}))
        redirect (fn [row]
                   (prove! (= [fold [] [map-func] "ref" card] (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id])))
                   (assoc row :ref-fn-id callback))
        prepared (-> plan
                     (update-in [:additions :fn] into [definition carrier])
                     (update-in [:additions :fn-version] into (map stamp [definition carrier]))
                     (update-in [:additions :input-binding] changes/revise :id edge redirect)
                     (update-in [:additions :input-binding-version] changes/revise :input-binding-id edge redirect))
        edited (assoc-in index [:fns callback] definition)
        input (get-in index [:fns aggregate :input-type-fn-id])
        ports (conj (inherited index) (port callback (:id carrier) :item items) (port aggregate input :value values))]
    (prove! (and (nil? (:deleted-at event)) (not-any? (:fns index) [callback (:id carrier)])
                 (= [0 1] (sort (map :position (get-in index [:members input]))))))
    (changes/install (update source :fn-version conj (stamp definition)) prepared edited ports
                     [callback aggregate] :marketplace-callback-member)))


(defn- typed-maps
  "The storage FK erases text keys. Retain the reader's dictionary check
   on each aggregate writer, including the test's computed install counts."
  [index plan owner]
  (let [input (get-in index [:fns owner :input-type-fn-id])
        entries (into []
                      (keep (fn [{:keys [slot-id id position]}]
                              (when (= json (get-in index [:fields slot-id :type-fn-id]))
                                [(str slot-id) (str json) (str id) position [:map :text :any]])))
                      (sort-by :position (get-in index [:members input])))
        edit (fn [{:keys [constraint] :as row}]
               (prove! (and (= receipt/tag (first constraint)) (= 1 (count (receipt/entries constraint)))
                            (= constraint (get-in index [:fns input :constraint]))))
               (update-in row [:constraint 1] into entries))]
    (prove! (= (if (= live owner) 2 1) (count entries)))
    (-> plan
        (update-in [:additions :fn] changes/revise :id input edit)
        (update-in [:additions :fn-version] changes/revise :fn-id input edit))))


(defn- restore
  [source plan {:keys [births latest graph cuts] :as history} original trusted writer]
  (let [index (ordinary/index-target source plan)
        before (graph latest)
        family (get-in before [:children-by-fn fold])
        children (get-in before [:children-by-fn live])
        fixture (one (for [owner family :when (and (not= owner live)
                                                   (some #(and (seq (:scope-path %)) (= "projection" (:expression-kind %)))
                                                         (get-in index [:bindings owner])))] owner))
        owners (concat family children [card aggregate fold])
        birth (one (set (map births owners)))
        lists (scoped/list-uses source (:by-id index) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                (get-in source [:branch 0 :id]))
        evidence (original #(observations before lists))
        trace (partial ordinary/stable-value-readers
                       (fn [_ {:keys [callbacks uses name]}]
                         (and (= :reviews name) (= edge (first uses))
                              (= [map-func card edge] (rest (one callbacks))))))
        claim (one (original #(ordinary/inherited-capture-claims source index history trace [writer])))]
    (prove! (and (= 4 (count family)) (contains? cuts birth) (= #{(market :marketplace-cards) (market :storefront-cards)} (set children))
                 (= (market :marketplace-review-map) (:ref-fn-id writer))
                 (= #{:coll} (:inputs claim)) (= (set children) (:heirs claim)) (= 1 (count (:reads claim)))))
    (let [claimed (ordinary/install-group source plan [(dissoc claim :heirs)] some?)
          _ (prove! claimed)
          target (ordinary/index-target source claimed)
          candidate (reduce (partial typed-maps target) (adapter source claimed index evidence) [live fixture])
          at (revisions/structured-target-at source candidate)]
      (doseq [cut (subseq cuts >= birth)]
        (let [current (ordinary/index-target (at cut) {})
              storage (assoc current :bindings (:by-id current))]
          (prove! (= evidence (original #(observations (graph cut) lists))))
          (doseq [owner [callback aggregate live fold] row (get-in current [:bindings owner])]
            (inputs/validate-row! storage row))
          (doseq [owner (concat family children [aggregate fold])]
            (let [a (:analysis (compile/compile-stored (view/collect-frozen owner current) owner trusted))
                  fields (mapv :name (get-in a [:public-input :root :fields]))]
              (prove! (and (= :checked (:status a))
                           (= fields (cond (= owner aggregate) [:value] (= owner fold) [:func :coll]
                                           (= owner live) [:coll] :else []))))))))
      candidate)))


(defn replay
  [source plan history original trusted]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        writers (filterv #(and (= live (:fn-id %)) (pending (:id %))) (:binding source))]
    (if (and (:graph history) (= 1 (count (:branch source))) (= 1 (count writers)))
      (try (restore source plan history original trusted (first writers))
           (catch clojure.lang.ExceptionInfo error
             (let [type (:type (ex-data error))]
               (if (or (= ::paths/unsupported type)
                       (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"} (some-> type namespace)))
                 plan
                 (throw error)))))
      plan)))
