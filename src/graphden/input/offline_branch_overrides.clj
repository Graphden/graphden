(ns graphden.input.offline-branch-overrides
  "Keep explicit branch-row overrides distinct from an omitted argument."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-conditional-requests :as requests]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-alias-shadow :as aliases]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(def ^:private names [:branch-row :request :default :limit])
(def ^:private getter (ids/fn-id "core.collections" :get))
(def ^:private any-type (ids/primitive-fn-id :any))


(defn- record-frame
  [target stamp]
  (let [rows (parse/inline-record-rows-for-return-type
               (array-map :value {:type :any :required false} :tag :bool) {:any any-type})
        groups (update-vals (group-by :kind rows) #(mapv (fn [r] (dissoc r :kind)) %))
        record (one (:fn groups))]
    (prove! (and (nil? (get-in target [:fns (:id record)]))
                 (not-any? (:fields target) (map :id (:slot groups)))
                 (empty? (get-in target [:members (:id record)]))))
    {:request {:type (dissoc record :namespace-id) :event stamp}
     :members (:fn-slot groups) :events [stamp]
     :slots (into {} (map (juxt :id identity)) (:slot groups))}))


(defn- row
  [owner scope path body]
  (merge {:id (migration/derived-id :branch-override owner scope path)
          :fn-id owner :scope-path scope :target-path path :value-present false}
         body))


(defn- project
  [field]
  {:expression-kind "projection" :projection-scope-path [] :projection-path [field]})


(defn- lookup
  "The native lookup evaluates its default lazily. Explicit nil is a hit."
  [bind carrier {:keys [scope-path target-path projection-path]}]
  (let [call (bind scope-path target-path {:expression-kind "ref" :ref-fn-id getter})
        via (conj scope-path (:id call))]
    [call
     (bind via [(ids/slot-id getter :coll)] (project carrier))
     (bind via [(ids/slot-id getter :key)] {:expression-kind "value" :value-present true :value :value})
     (bind via [(ids/slot-id getter :default)] (project (one projection-path)))]))


(defn- select-branches
  [{:keys [target projected]} record [{:keys [owner input routes adapter-stamps] :as frame} {:keys [member slot]}]]
  (let [presence (ids/slot-id owner :$presence)
        carrier (ids/slot-id owner :$carrier)
        bind (partial row owner)
        stamp #(adapter-stamps (:id %))
        {shadowed true ordinary false} (group-by (comp boolean ::requests/override) routes)
        first-read (first (sort-by (juxt :created-at :id) (map stamp shadowed)))
        ;; The tag keeps the record present when its optional value is omitted.
        shared (into [(bind [] [presence (ids/slot-id record :value)] (project (:id slot)))
                      (bind [] [presence (ids/slot-id record :tag)] {:expression-kind "value" :value-present true :value true})]
                     (aliases/optional-value-rows bind [] [carrier] presence))
        locals [slot {:id presence :name "$presence" :type-fn-id record :required false}
                {:id carrier :name "$carrier" :type-fn-id any-type :required false}]
        port (fn [field position]
               {:id (ids/fn-slot-id input field) :fn-id input :slot-id field :position position})
        reads (mapcat (fn [r] (map #(vector % (stamp r)) (lookup bind carrier r))) shadowed)
        additions (into (mapv #(vector % first-read) shared) reads)]
    (prove! (and (= 2 (count shadowed) (count (set (map :projection-path shadowed))))
                 (= any-type (:type-fn-id slot))
                 (not-any? (:fields target) (map :id locals))
                 (not-any? projected (map (comp :id first) additions))))
    (-> frame
        (update :slots into (map (juxt :id identity) locals))
        (update :members into [member (port presence 8) (port carrier 9)])
        (update :births into (map #(vector (:id %) first-read) locals))
        (assoc :routes (into (vec ordinary) (map first) additions)
               :adapter-stamps (into (select-keys adapter-stamps (map :id ordinary))
                                     (map (fn [[r event]] [(:id r) event])) additions)))))


(defn- restore
  [{:keys [graph target installed original root histories] :as ctx} plan
   {:keys [trusted install resolve-plan analyze closure] :as ops}]
  (let [groups (group-by #(get-in target [:by-id (:id %) :fn-id])
                         (filter #(= :cross-reference-input (:code %)) (:exceptions plan)))
        pairs (for [[owner issues] (sort-by (comp str key) groups)
                    :when (and owner (= 3 (count issues)) (installed owner)
                               (migration/same-edn? (installed owner) (original owner))
                               (empty? (get-in graph [:children-by-fn owner]))
                               (= names (:names (surface/surface-names owner graph))) (closure owner))]
                [(requests/overridden-frame ctx ops owner issues) issues])]
    (if (seq pairs)
      (let [first-read (first (sort-by (juxt :created-at :id)
                                       (for [[[frame] _] pairs r (:routes frame) :when (::requests/override r)]
                                         (get-in frame [:adapter-stamps (:id r)]))))
            donor (revisions/historical-event root (get-in histories [:fn getter]))
            support (record-frame target first-read)
            record (get-in support [:request :type :id])
            direct (mapv #(select-branches ctx record (first %)) pairs)
            ownership (fn [g id]
                        (into {} (for [k names]
                                   [k (set (:readers (routes/supplied-reader-ownership g id k)))])))
            frames (requests/with-wrappers ctx closure direct names ownership)]
        (prove! (and donor (= [getter #{}] ((juxt :fn-id :effects) (get-in trusted [getter :signature])))
                     (not (pos? (compare (:created-at donor) (:created-at first-read))))))
        (let [trial (install target plan (into [support] frames) (mapcat second pairs))
              after (:target (resolve-plan trial))]
          (if (requests/verified? after analyze names frames) trial plan)))
      plan)))


(defn replay
  "Install a shared presence record at the first verified branch read."
  [ctx plan ops]
  (try
    (restore ctx plan ops)
    (catch clojure.lang.ExceptionInfo e
      (if (= ::paths/unsupported (:type (ex-data e))) plan (throw e)))))
