(ns graphden.input.offline-layout-elements
  "Restore the original build result at its checked error test and success readers."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.inheritance :as inheritance]
    [graphden.input.migration :as migration]
    [graphden.input.offline-guarded-parser :as guarded]
    [graphden.input.offline-html-page :as projections]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private handler (ids/fn-id "app.layout" :_layout-api-handler))


(def ^:private stages
  (mapv (fn [[owner target]] [(ids/fn-id "app.layout" owner) (ids/fn-id "app.layout" target)])
        [[:_layout-elements-with-strips :_layout-build-elements]
         [:_layout-elements-with-reprs :_layout-elements-with-strips]
         [:_compute-layout :_layout-elements-with-reprs]]))


(def ^:private native-build (ids/fn-id "app.layout" :_layout-build-apply))
(def ^:private constant (ids/fn-id "core.logic" :const))
(def ^:private elements (ids/fn-id "app.layout" :_layout-elements-shape))
(def ^:private domain {:nodes [:list :jsonb] :edges [:list :jsonb]})


(defn- archived
  [graph _ writer]
  (when (empty? (:accepted (surface/surface-names handler graph)))
    (let [trace (routes/origin-cell-index graph handler {})
          selected (filter #(= (:id writer) (get-in % [:origin :binding-id])) (:reads trace))
          by-reader (group-by (comp (juxt :slot-id :uses) :reader) (:reads trace))]
      (when (and (:complete? trace) (seq selected)
                 (every? (fn [{:keys [reader origin]}]
                           (and (= [:writer :ref :deferred (:slot-id writer)]
                                   (mapv origin [:kind :writer-kind :transport :slot-id]))
                                (= (:id writer) (:id (lookups/closest-binding-for-slot (:fn-id origin) (:slot-id writer) graph)))
                                (nil? (:item-id reader))
                                (= #{origin} (set (map :origin (by-reader ((juxt :slot-id :uses) reader))))))) selected))
        (set (map (juxt :reader :origin) selected))))))


(defn- claims
  [index uses observations writer trusted]
  (let [frozen (view/collect-frozen handler index)
        analysis (:analysis (compile/analyze-stored frozen handler trusted))
        public (group-by (comp :address val) (get-in analysis [:public-input :routes]))
        accepts? (fn [id reader] (some #{reader} (:declaration-order (inheritance/declared-view frozen id))))
        resolve-target (fn [[reader source]]
                         (let [[scope field] (scoped/replay-address uses [(:uses reader) [(:slot-id reader)]])
                               [from donor] (scoped/replay-address uses [(:uses source) [(:slot-id writer)]])
                               address [[handler scope] field] supply [[handler from] donor]
                               [target & more] (filter #(and (= :input-field (:kind (val %))) (:whole-bindable? (val %))) (public address))
                               entry (some-> target val)
                               field-row (get-in index [:fields (first field)])
                               typed? (= elements (:type-fn-id field-row))
                               map-type (types/strip-null (:type entry))
                               dictionary? (and (= (:source-slot-id field-row) (ids/slot-id (ids/fn-id "core.collections" :assoc) :map))
                                                (types/map-type? map-type) (types/type-var? (second map-type))
                                                (= :any (nth map-type 2)) (= #{:null map-type} (set (types/union-members (:type entry)))))
                               bound (get-in analysis [:scopes from :bindings supply])
                               id (migration/derived-id :layout-elements-checked-origin handler scope field)
                               row {:id id :fn-id handler :scope-path scope :target-path field :expression-kind "projection"
                                    :projection-scope-path from :projection-path donor :value-present false}]
                           (when (and target (empty? more) (= (first field) (:origin-field-id entry))
                                      (or (= (if typed? domain :any) (:type entry)) dictionary?)
                                      (= (:id writer) (:binding-id bound)) (= :value (get-in bound [:reference :mode]))
                                      (= {:kind :ref :fn-id (:ref-fn-id writer)} (:expression bound))
                                      (accepts? (get-in analysis [:scopes scope :fn-id]) (:fn-id reader))
                                      (nil? (get-in analysis [:scopes scope :bindings address])))
                             {:source supply :typed (when (or typed? dictionary?) scope)
                              :rows (if typed?
                                      [(-> row (dissoc :projection-scope-path :projection-path)
                                           (assoc :expression-kind "ref" :ref-fn-id constant :type-override-fn-id elements))
                                       (-> row (assoc :id (migration/derived-id :layout-elements-typed-source id)
                                                      :target-path [(ids/slot-id constant :value)])
                                           (update :scope-path conj id))]
                                      [row])})))
        joins (mapv resolve-target observations)
        [source & other-sources] (distinct (map :source joins))]
    (when (and source (empty? other-sources) (every? some? joins))
      (let [rows (vec (sort-by :id (mapcat :rows joins)))
            updated (update-in index [:bindings handler] into rows)
            checked (:analysis (compile/analyze-stored (view/collect-frozen handler updated) handler trusted))]
        (when (and (= (count rows) (count (set (map :id rows))))
                   (guarded/successful-build-reads? checked handler source native-build domain (keep :typed joins)))
          rows)))))


(defn replay
  [source plan history target index trusted all-targets?]
  (let [graph ((:graph history) (:latest history))
        branch (get-in source [:branch 0 :id])
        stamps {:branch branch :writers (group-by :binding-id (:binding-version source))
                :functions (group-by :fn-id (:fn-version source))}
        stage (fn [[owner target]]
                (let [[writer & more] (filter #(= target (:ref-fn-id %)) (get-in graph [:bindings-by-fn owner]))
                      stamp (ordinary/archived-writer-stamp stamps writer)]
                  (when (and writer (empty? more) stamp (nil? (:org-id writer)))
                    (when-let [selected (archived graph owner writer)]
                      (when (revisions/same-readers? history owner writer selected archived)
                        {:writer writer :stamp stamp :selected selected})))))
        groups (mapv stage stages)
        stamp (:stamp (first groups))]
    (when (and (every? some? groups)
               (apply = (map #(select-keys (:stamp %) [:branch-id :change-id :change-revision]) groups)))
      (let [uses (scoped/list-uses source (:by-id index) (into #{} (comp (filter :list-append) (map :id)) (:binding source)) branch)
            restore (fn [indexed]
                      (loop [current indexed rows [] [group & remaining] groups]
                        (if group
                          (when-let [added (claims current uses (:selected group) (:writer group) trusted)]
                            (recur (update-in current [:bindings handler] into added) (into rows added) remaining))
                          rows)))
            rows (restore index)]
        (when (and (seq rows) (all-targets? handler target index stamp #(= rows (restore %))))
          (projections/install-projections plan target rows [stamp]))))))
