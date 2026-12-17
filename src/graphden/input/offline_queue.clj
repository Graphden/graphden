(ns graphden.input.offline-queue
  "Recover the queue template's backend callbacks, lease and per-message readers."
  (:require
    [graphden.input.compile :as compile]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(defn- queue-id
  [label]
  (ids/fn-id "storage.queue" label))


(def ^:private template (queue-id :queue-consumer))
(def ^:private pg (queue-id :pg-queue-consumer))
(def ^:private leaseless (queue-id :queue-consumer-leaseless))
(def ^:private handle (queue-id :_queue-handle-one))


(def ^:private expected
  {template #{:handler :ack :nack :take :extend}
   pg #{:queue :handler}
   leaseless #{:handler :ack :nack :take}})


(defn- supplied
  [graph uses owner key]
  (let [marker (Object.)
        trace (routes/origin-cell-index graph owner {key marker})]
    (paths/prove! (:complete? trace))
    (into #{} (for [{:keys [reader origin]} (:reads trace)
                    :when (identical? marker (:value origin))]
                (scoped/replay-address uses [(:uses reader) [(:slot-id reader)]])))))


(defn- backend
  [graph uses idx rows]
  (let [entries (for [{:keys [fn-id slot-id id]} rows
                      :let [row (get-in idx [:by-id id])
                            reader (paths/one (paths/original-reads graph row))
                            [via path :as address] (scoped/replay-address uses [(:uses reader) [(:slot-id reader)]])
                            field (keyword (get-in idx [:fields slot-id :name]))]]
                  (do
                    (paths/prove! (and (= [fn-id [] [slot-id]] ((juxt :fn-id :scope-path :target-path) row))
                                       (= path [slot-id]) (seq via) (seq (:callbacks reader))))
                    [[fn-id field] [slot-id address]]))
        by-key (into {} entries)]
    (paths/prove! (and (= 6 (count by-key) (count rows))
                       (= #{[template :lease-every-ms] [leaseless :extend] [pg :extend]
                            [pg :ack] [pg :nack] [pg :take]} (set (keys by-key)))
                       (= (by-key [pg :extend]) (by-key [leaseless :extend]))))
    (into {} (for [[[id key] value] by-key :when (not= id leaseless)] [key value]))))


(defn- claims
  [graph uses idx rows stamps]
  (let [local-backend (backend graph uses idx rows)
        [take-field [batch]] (:take local-backend)
        take-row (paths/local-row idx pg take-field)
        queue-site (paths/one (supplied graph uses (:ref-fn-id take-row) :queue))
        [_ [queue]] queue-site
        [via [handler] :as handler-site] (paths/one (supplied graph uses handle :handler))
        item (paths/slot idx handle "item")
        sites (supplied graph uses handle :item)
        scope (vec (take (count batch) (first (second (:ack local-backend)))))
        root-fields (mapv first (vals local-backend))
        fields {template (conj root-fields handler) leaseless root-fields pg (conj root-fields queue) handle [handler]}
        projections (concat (map (fn [[slot site]] (paths/project template slot site)) (vals local-backend))
                            [(paths/project template handler [scope [handler]])
                             (paths/project pg queue [[(:id take-row)] [queue]])
                             (paths/project handle handler handler-site)]
                            (map #(paths/project handle item %) (sort (disj sites [[] [item]]))))]
    (paths/prove! (and (= [template] (get-in graph [:fn-map pg :parent-ids]) (get-in graph [:fn-map leaseless :parent-ids]))
                       (= (queue-id :_pg-queue-take) (:ref-fn-id take-row))
                       (= [[] [queue]] queue-site)
                       (= "handler" (get-in idx [:fields handler :name])) (= "queue" (get-in idx [:fields queue :name]))
                       (= handle (get-in idx [:by-id (peek scope) :ref-fn-id]))
                       (= scope (vec (take (count batch) (first (second (:extend local-backend))))))
                       (= 7 (count sites)) (contains? sites [[] [item]]) (seq via)))
    (vec
      (for [[owner slots] fields
            :let [input (get-in idx [:fns owner :input-type-fn-id])
                  members (get-in idx [:members input])
                  stamp (paths/one (stamps owner))]
            slot slots
            :let [name (get-in idx [:fields slot :name])]]
        (do
          (paths/prove! (and name input (not (:deleted-at stamp))
                             (not-any? #(= name (get-in idx [:fields (:slot-id %) :name])) members)))
          {:owner owner :name name :stamp stamp
           :position (inc (reduce max -1 (keep :position members)))
           :member {:fn-id input :slot-id slot :id (ids/fn-slot-id input slot)}
           :reads (filterv #(and (= owner (:fn-id %))
                                 (or (= slot (first (:projection-path %)))
                                     (and (= owner handle) (= item (first (:projection-path %)))))) projections)})))))


(defn- checked!
  [idx trusted writer-claims]
  (let [storage (assoc idx :bindings (:by-id idx))]
    (doseq [row (mapcat :reads writer-claims)]
      (inputs/validate-row! storage (get-in idx [:by-id (:id row)])))
    (doseq [[owner names] expected
            :let [a (:analysis (compile/compile-stored (view/collect-frozen owner idx) owner trusted))
                  fields (get-in a [:public-input :root :fields])]]
      (paths/prove! (and (= :checked (:status a)) (= names (set (map :name fields)))
                         (= (count fields) (count names)) (every? :required fields)
                         (not-any? (comp seq :fields) fields))))))


(defn replay
  [source plan {:keys [graph latest cuts births]} original trusted]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        rows (filterv #(and (contains? expected (:fn-id %)) (pending (:id %))) (:binding source))]
    (if (and graph (= 1 (count (:branch source))) (= 6 (count rows)))
      (try
        (let [branch (get-in source [:branch 0 :id])
              stamps {:branch branch :writers (group-by :binding-id (:binding-version source))
                      :functions (group-by :fn-id (:fn-version source))}
              born (births template)
              _ (paths/prove! (and (contains? cuts born) (every? #(= born (births %)) [pg leaseless handle])
                                   (every? #(= born (:change-revision (ordinary/archived-writer-stamp stamps %))) rows)))
              before (revisions/structured-target-at source plan)
              idx (ordinary/index-target (before latest) {})
              uses (scoped/list-uses source (:by-id idx) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source)) branch)
              at (fn [target cut] (original #(claims (graph cut) uses target rows (:functions stamps))))
              additions (at idx latest)
              candidate (ordinary/install-group source plan additions (constantly true))]
          (paths/prove! candidate)
          (let [after (revisions/structured-target-at source candidate)]
            (doseq [cut (subseq cuts >= born)]
              (when-not (= cut latest)
                (paths/prove! (= additions (at (ordinary/index-target (before cut) {}) cut))))
              (checked! (ordinary/index-target (after cut) {}) trusted additions)))
          (update candidate :exceptions #(filterv (fn [{:keys [code id]}]
                                                    (not (and (= code :cross-reference-input) (some (comp #{id} :id) rows)))) %)))
        (catch clojure.lang.ExceptionInfo error
          (if (or (= ::paths/unsupported (:type (ex-data error)))
                  (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                             (some-> error ex-data :type namespace)))
            plan
            (throw error))))
      plan)))
