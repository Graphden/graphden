(ns graphden.input.offline-refinements
  "Recover the checked predicate and the error payload as one unit."
  (:require
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-form-captures :as forms]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private template (ids/fn-id "core.refinements" :_refinement-narrow))


(def ^:private results
  {(ids/fn-id "core.refinements" :ensure-non-empty-text) [:refine :text [:not= ""]]
   (ids/fn-id "core.refinements" :ensure-positive-int) [:refine :int [:> 0]]})


(defn- literal-readers
  [idx graph owner writer]
  (let [{:keys [markers profiles]} (forms/public-arguments graph owner)
        trace (fn [args]
                (let [{:keys [complete? readers-by-origin]} (routes/literal-reader-index graph owner writer args)]
                  (when complete?
                    (into #{} (comp (filter #(= (:id writer) (:binding-id (key %)))) (mapcat val)) readers-by-origin))))
        sites (trace {})]
    (when (and (= (if (or (= owner (:fn-id writer))
                          (and (= [(:fn-id writer)] (get-in graph [:fn-map owner :parent-ids]))
                               (empty? (get-in idx [:bindings owner]))))
                    #{:value} #{})
                  (set (keys markers)))
               (seq profiles) (seq sites)
               (every? #(= sites (trace (second %))) profiles)
               (every? #(and (seq (:uses %)) (empty? (:callbacks %))
                             (if (:item-id %) (ordinary/exact-list-reader? idx graph %)
                                 (seq (routes/native-reader-slots graph %)))) sites))
      sites)))


(defn- omission
  "Use a local default source. A default on the inherited membership
   would also change the text-only siblings of these two predicates."
  [idx {:keys [owner stamp]}]
  (let [field (migration/derived-id :refinement-omitted-value owner)
        input (get-in idx [:fns owner :input-type-fn-id])
        target (paths/slot idx owner "value")]
    (paths/prove! (not (get-in idx [:fields field])))
    {:owner owner :name "$absent" :stamp stamp
     :slot {:id field :name "$absent" :type-fn-id (ids/primitive-fn-id :any) :required false}
     :member {:id (ids/fn-slot-id input field) :fn-id input :slot-id field}
     :position (inc (reduce max -1 (keep :position (get-in idx [:members input]))))
     :reads [{:id (migration/derived-id :refinement-nil owner) :fn-id owner :scope-path [] :target-path [field]
              :expression-kind "value" :value-present true :value nil}
             {:id (migration/derived-id :refinement-default owner) :fn-id owner :scope-path [] :target-path [target]
              :expression-kind nil :value-present false :projection-scope-path [] :projection-path [field]}]}))


(defn- verify!
  [idx trusted owner result]
  (let [a (:analysis (compile/compile-stored (view/collect-frozen owner idx) owner trusted))
        fields (get-in a [:public-input :root :fields])
        storage (assoc idx :bindings (:by-id idx))]
    (doseq [row (get-in idx [:bindings owner])] (inputs/validate-row! storage row))
    (paths/prove! (and (= :checked (:status a))
                       (= [[:value false :any]] (mapv (juxt :name :required :type) fields))
                       (= result (get-in a [:scopes [] :signature :return]))))))


(defn- recover
  [source plan {:keys [births cuts graph] :as history} original trusted writers]
  (let [idx (ordinary/index-target source plan)
        claims (original #(ordinary/inherited-capture-claims source idx history (partial literal-readers idx) writers))
        groups (group-by :owner claims)]
    (paths/prove! (and (= (set (keys results)) (set (keys groups)))
                       (every? #(and (= 2 (count %)) (= #{"constraint" "refine-name"} (set (map :name %)))) (vals groups))))
    (let [installed (ordinary/install-group source plan claims (constantly true))
          _ (paths/prove! installed)
          connected (original #(forms/replay-refinement-values source installed history trusted))
          target (ordinary/index-target source connected)
          defaults (mapv #(omission target (first (groups %))) (sort (keys results)))
          candidate (ordinary/install-group source (update-in connected [:additions :slot] into (map :slot defaults))
                                            defaults (constantly true))]
      (paths/prove! candidate)
      (let [at (revisions/structured-target-at source candidate)]
        (doseq [cut (subseq cuts >= (apply min (map births (keys results))))
                :let [current (ordinary/index-target (at cut) {})]
                owner (keys results) :when (<= (births owner) cut)]
          (paths/prove! (= [template] (get-in (graph cut) [:fn-map owner :parent-ids])))
          (verify! current trusted owner (results owner))
          (doseq [id (:heirs (first (groups owner))) :when (<= (births id) cut)]
            (if (and (= [owner] (get-in (graph cut) [:fn-map id :parent-ids]))
                     (empty? (get-in current [:bindings id])))
              (do
                ;; An unbound child forwards the guarded input without declaring
                ;; its own return refinement. The validator still runs in the parent.
                (paths/prove! (nil? (get-in current [:fns id :return-type-fn-id])))
                (verify! current trusted id :any))
              (let [a (:analysis (compile/compile-stored (view/collect-frozen id current) id trusted))]
                (paths/prove! (and (= :checked (:status a)) (empty? (get-in a [:public-input :root :fields])))))))))
      candidate)))


(defn replay
  [source plan {:keys [births graph cuts] :as history} original trusted]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        writers (filterv #(and (contains? results (:fn-id %)) (pending (:id %)) (:value-present %)) (:binding source))]
    (if (and graph (= 1 (count (:branch source))) (= 4 (count writers))
             (every? #(and (births %) (contains? cuts (births %))) (keys results)))
      (try
        (recover source plan history original trusted (sort-by :id writers))
        (catch clojure.lang.ExceptionInfo error
          (if (or (= ::paths/unsupported (:type (ex-data error)))
                  (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                             (some-> error ex-data :type namespace)))
            plan
            (throw error))))
      plan)))


(defn installed-frame
  "Prove the two literal captures separately from the local omission
   default. Rebuild the default only after both writers exist."
  [{:keys [stock target projected origins] :as ctx} owner issues candidate]
  (when (and (results owner) (= 2 (count issues)))
    (let [field (migration/derived-id :refinement-omitted-value owner)
          input (get-in target [:fns owner :input-type-fn-id])
          writers (map #(get-in target [:by-id (:id %)]) issues)
          ports (set (map (comp first :target-path) writers))
          base (-> stock
                   (update-in [:members input] #(remove (comp #{field} :slot-id) %))
                   (update-in [:bindings owner] #(remove (fn [r]
                                                           (or (= [field] (:projection-path r))
                                                               (= [field] (:target-path r)))) %)))]
      (when (and (uuid? input) (not (get-in target [:fields field]))
                 (= #{"constraint" "refine-name"} (set (map #(get-in target [:fields % :name]) ports)))
                 (every? #(and (= owner (:fn-id %)) (= [] (:scope-path %)) (= 1 (count (:target-path %)))
                               (= "value" (:expression-kind %)) (:value-present %)
                               (= (:id %) (origins [[owner []] (:target-path %)]))) writers)
                 (= 1 (count (filter #(= "value" (get-in target [:fields (:slot-id %) :name]))
                                     (get-in target [:members input])))))
        (when-let [{:keys [members events] :as frame} (candidate (assoc ctx :stock base) owner)]
          (let [stamp (last (sort-by (juxt :created-at :id) events))
                idx (update-in target [:members input] into members)
                {:keys [slot member position reads]} (omission idx {:owner owner :stamp stamp})]
            (when (and stamp (= 2 (count members)) (= ports (set (map :slot-id members)))
                       (not-any? seq ((juxt :slots :edits :defaults) frame))
                       (not-any? frame [:constraint :retirement :request])
                       (not-any? #(or (projected (:id %)) (origins [[owner []] (:target-path %)])) reads))
              (-> frame
                  (update :members conj (assoc member :position position))
                  (update :routes into reads)
                  (assoc :slots {field slot} :adapter-stamps (zipmap (map :id reads) (repeat stamp)))
                  (assoc-in [:births field] stamp)))))))))
