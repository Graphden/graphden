(ns graphden.input.offline-mismatch
  "Restore the editor's expected and actual type readers together."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-public-inputs :as inputs]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private expected (ids/fn-id "app.editor" :_partial-mismatch-expected-type))
(def ^:private reason (ids/fn-id "app.editor" :_anon-a6819f9f489de380))
(def ^:private resolver (ids/fn-id "app.forms" :resolve-slot-effective-type))
(def ^:private resolved (ids/fn-id "app.forms" :_slot-effective-type-resolved))
(def ^:private request (ids/slot-id (ids/fn-id "web.ring-adapter" :ring-request) :request))


(defn- parsed-move
  [{:keys [target root projected histories origins]}]
  (let [[row & extra] (get-in target [:bindings expected])
        [edge & other] (filter #(= resolved (:ref-fn-id %)) (get-in target [:bindings resolver]))
        id (:id row)
        field (:target-path row)
        via [(:id edge)]
        event (revisions/single-root-event root (projected (:id edge)))
        history (sort-by :created-at (projected id))
        originals (sort-by :created-at (get-in histories [:binding id]))]
    (when (and row edge event (empty? extra) (empty? other)
               (= [resolver] (get-in target [:fns expected :parent-ids]))
               (= "parsed" (get-in target [:fields (first field) :name]))
               (= 1 (count field)) (= [] (:scope-path row) (:scope-path edge))
               (= 2 (count history) (count originals))
               (= (:created-at event) (:created-at (first history)))
               (= (:ref-fn-id row) (:ref-fn-id (last history)) (ids/fn-id "app.editor" :_partial-binding-parsed))
               (not (origins [[expected via] field]))
               (every? #(revisions/single-root-event root [%]) (concat history originals))
               (every? true? (map (fn [old current]
                                    (and (= [expected id [] field "ref"] (mapv current [:fn-id :input-binding-id :scope-path :target-path :expression-kind]))
                                         (= [expected id (first field)] (mapv old [:fn-id :binding-id :slot-id]))
                                         (= (mapv old [:id :created-at :ref-fn-id]) (mapv current [:id :created-at :ref-fn-id]))))
                                  originals history)))
      [row (assoc row :scope-path via)])))


(defn- activation
  [{:keys [root graph timeline] :as ctx} family]
  (let [events (group-by :created-at (revisions/closure-events ctx family))
        [latest start prior] (reverse (sort (keys events)))
        at (:graph @timeline)
        ports #(mapv (juxt :ext-name :optional?) (surface/public-free-entries reason %))
        readers #(:readers (routes/supplied-reader-ownership % reason :request))
        batch (events start)]
    (when (and prior (= [[:string true]] (ports (at prior)))
               (= [[:request false]] (ports graph) (ports (at start)) (ports (at latest)))
               (= 12 (count (readers graph))) (= (readers graph) (readers (at start)) (readers (at latest)))
               (pos-int? (:change-revision (first batch)))
               (apply = (map (juxt :change-id :change-revision :author-id :author-label) batch))
               (every? #(revisions/single-root-event root [%]) batch))
      (first (sort-by :id batch)))))


(defn- request-frame
  [{:keys [graph list-paths origins projected target]} moved frame stamp {:keys [analyze add-frame]}]
  (let [analysis (analyze (add-frame target frame) reason)
        input (:input frame)
        member {:id (ids/fn-slot-id input request) :fn-id input :slot-id request :position 3}
        paths (assoc @list-paths (:id moved) {:path (conj (:scope-path moved) (:id moved))})
        {:keys [found visible]} (inputs/supplied-addresses reason graph paths analysis :request)]
    (when (and (= 4 (count visible)) (= visible found)
               (= #{1 2} (set (map :position (:members frame))))
               (= 31 (count (:routes frame))) (not-any? (comp seq frame) [:edits :defaults :slots]))
      (let [rows (mapv (fn [[[_ via] to]] (mounted/forwarded (paths/project reason request [via to]))) (sort visible))
            updated (-> frame
                        (update :members concat [member])
                        (update :routes concat rows)
                        (assoc-in [:births request] stamp)
                        (assoc :adapter-stamps (zipmap (map :id rows) (repeat stamp))))]
        (when (and (not-any? #(or (origins [[reason (:scope-path %)] (:target-path %)])
                                  (projected (:id %)) (get-in target [:by-id (:id %)])) rows)
                   (= [[:request true]] (mapv (juxt :name :required)
                                              (get-in (analyze (add-frame target updated) reason) [:public-input :root :fields]))))
          updated)))))


(defn installed
  [{declarations :installed :keys [original target] :as ctx} plan {:keys [candidate closure add-frame install] :as ops}]
  (let [writers (concat (get-in target [:bindings expected]) (get-in target [:bindings reason]))
        issues (mapv #(hash-map :entity :binding :code :cross-reference-input :id (:id %)) writers)]
    (or
      (when (and (= 3 (count issues)) (every? (set (:exceptions plan)) issues)
                 (every? #(and (declarations %) (migration/same-edn? (declarations %) (original %))) [expected resolver reason]))
        (when-let [[_ moved] (parsed-move ctx)]
          (when-let [frame (candidate reason)]
            (when-let [family (closure reason)]
              (when-let [stamp (activation ctx family)]
                (let [edit {:owner expected :input (get-in target [:fns expected :input-type-fn-id])
                            :edits {(:id moved) (select-keys moved [:scope-path])}}
                      current (assoc ctx :target (add-frame target edit))]
                  (when-let [result (request-frame current moved frame stamp ops)]
                    (install target plan [edit result] issues))))))))
      plan)))
