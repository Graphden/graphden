(ns graphden.input.offline-native-readers
  "Restore native references after the last change to their public readers."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-native-links :as native]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(defn- readers
  [graph owner k]
  (or (seq (:readers (routes/supplied-reader-ownership graph owner k)))
      (routes/captured-readers graph owner k)))


(defn- reader-set
  [sites]
  (frequencies (map (juxt :slot-id :uses :callbacks :item-id) sites)))


(defn- activation
  "Readers can be stable before their dependencies stop exposing other
   inputs. Keep the original writer until the last event in the closure."
  [{:keys [timeline root] :as ctx} closure source slot k sites]
  (let [event (last (sort-by (juxt :created-at :id) (revisions/closure-events ctx closure)))
        {owner :fn-id old :slot-id} source]
    (when (and (revisions/single-root-event root [event])
               (not (neg? (compare (:created-at event) (:created-at source)))))
      (let [g ((:graph @timeline) (:created-at event))
            writer (get-in g [:binding-by-fn-slot [owner old]])]
        (when (and (= (:binding-id source) (:id writer)) (= (:ref-fn-id source) (:ref-fn-id writer))
                   (= slot (native/direct-native-reader g owner writer))
                   (= (reader-set sites) (reader-set (readers g owner k))))
          event)))))


(defn- forwards
  [owner k field ports]
  (let [[[via port :as primary] secondary & more] (sort-by (juxt (comp count first) identity) ports)]
    (paths/prove! (and primary (empty? more) (seq via)))
    (if (= :request k)
      (mapv #(paths/project owner field %) (sort ports))
      (do
        (paths/prove! (and secondary (= [field] port (second secondary))))
        [{:id (migration/derived-id :native-reader-label owner primary) :fn-id owner
          :scope-path via :target-path port :value-present false :public-root true :public-name (name k)}
         (assoc (paths/project owner field secondary) :projection-scope-path via)]))))


(defn- verified?
  [analysis owner k sites lists]
  (let [links (into {} (map (juxt :from :source)) (:projections analysis))
        dest (get-in analysis [:public-input :routes [k] :address])]
    (and (= :checked (:status analysis)) dest
         (= [k] (mapv :name (get-in analysis [:public-input :root :fields])))
         (every? #(= dest (paths/terminal links lists owner %)) sites))))


(defn- proposal
  [{:keys [graph target histories origins root projected list-paths] :as ctx}
   {:keys [analyze add-frame closure trusted]} id]
  (let [{owner :fn-id [old] :target-path :as row} (get-in target [:by-id id])
        [base & others] (get-in target [:fns owner :parent-ids])
        field-name (get-in target [:fields old :name])
        slot (when (and field-name (get-in trusted [base :impl])) (ids/slot-id base (keyword field-name)))
        source (revisions/single-root-event root (get-in histories [:binding id]))
        current (revisions/single-root-event root (projected id))]
    (when (and slot (empty? others) (not= slot old) source current
               (= [[] [old] "ref"] (mapv row [:scope-path :target-path :expression-kind]))
               (= field-name (get-in target [:fields slot :name]))
               (= id (origins [[owner []] [old]])) (not (origins [[owner []] [slot]]))
               (empty? (get-in graph [:children-by-fn owner]))
               (migration/same-edn? current (migration/path-binding {} source true))
               (= slot (native/direct-native-reader graph owner (get-in graph [:binding-by-fn-slot [owner old]]))))
      (let [{k :ext-name field :slot-id} (paths/one (surface/public-free-entries owner graph))
            input (get-in target [:fns owner :input-type-fn-id])
            members (get-in target [:members input])
            sites (readers graph owner k)
            edit {:target-path [slot]}
            move {:owner owner :input input :edits {id edit}}
            a (analyze (add-frame target move) owner)
            ports (for [[key route] (get-in a [:public-input :routes])
                        :when (and (= :input-field (:kind route)) (= k (peek key)))
                        :let [[[_ path] port] (:address route)]]
                    [path port])]
        (paths/prove! (and (#{:request :group :default} k) (= :checked (:status a)) (seq sites)
                           (seq members) (not-any? #(= field (:slot-id %)) members)
                           (every? (fn [[path port]] (and (seq path) (not (origins [[owner path] port])))) ports)))
        (let [rows (forwards owner k field ports)
              member {:id (ids/fn-slot-id input field) :fn-id input :slot-id field
                      :position (inc (apply max (map :position members)))}
              stamp (when-let [family (closure owner)] (activation ctx family source slot k sites))]
          (paths/prove! (and stamp (not-any? #(projected (:id %)) rows)
                             (not (get-in ctx [:member-events (:id member)]))
                             (every? (fn [edge]
                                       (when-let [event (revisions/single-root-event root (projected edge))]
                                         (not (pos? (compare (:created-at event) (:created-at stamp))))))
                                     (mapcat :scope-path rows))))
          (let [frame (cond-> (assoc move :routes rows :events [stamp]
                                     :adapter-stamps (zipmap (map :id rows) (repeat stamp)))
                        (= :request k) (assoc :members [member])
                        (not= (:created-at source) (:created-at stamp))
                        (assoc :transition (ordinary/projection-version
                                             stamp (merge (dissoc row :author-id :author-label) edit))))]
            (when (verified? (analyze (add-frame target frame) owner) owner k sites @list-paths)
              frame)))))))


(defn installed
  [{:keys [target] :as ctx} plan {:keys [install] :as ops}]
  (let [pairs (keep (fn [{:keys [id code] :as issue}]
                      (when (= :cross-reference-input code)
                        (try
                          (when-let [frame (proposal ctx ops id)] [frame issue])
                          (catch clojure.lang.ExceptionInfo e
                            (when-not (= ::paths/unsupported (:type (ex-data e))) (throw e))))))
                    (:exceptions plan))]
    (if (seq pairs) (install target plan (map first pairs) (map second pairs)) plan)))
