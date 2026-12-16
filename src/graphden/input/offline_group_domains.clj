(ns graphden.input.offline-group-domains
  "Carry a grouped dictionary's original field declaration through generated
   lexical cells and forwarding members. The JSON storage type stays fixed."
  (:require
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-borrowed-types :as borrowed]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.field-receipt :as receipt]))


(def ^:private group-id (ids/fn-id "core.hof" :group-by))
(def ^:private physical (ids/primitive-fn-id :jsonb))


(defn- destination
  [{:keys [by-id]} slot row]
  (when (and (= ["projection" [] [slot]]
                (mapv row [:expression-kind :projection-scope-path :target-path]))
             (seq (:scope-path row)) (nil? (:type-override-fn-id row)))
    (:ref-fn-id (by-id (peek (:scope-path row))))))


(defn- member
  [{:keys [members fns fields]} owner field]
  (let [record (:input-type-fn-id (fns owner))
        [m & extra] (filter #(= field (:slot-id %)) (members record))]
    (when (and m (empty? extra) (= physical (:type-fn-id (fields field)))
               (= record (:id (migration/input-type-record {:id owner})))
               (nil? (:constraint (fns record))))
      (select-keys m [:id :fn-id :slot-id :position]))))


(defn proof
  "Accept a single typed reader and at most one forwarding hop. Every
   consumer of the lexical value must end at this same original field."
  [{:keys [fns bindings by-id] :as index} {:keys [id fn-id slot-id ref-fn-id]}]
  (let [field (migration/derived-id :lexical-field id)
        writer (by-id id)
        reader-ids (fn [owner source]
                     (into #{} (comp (filter #(= [source] (:projection-path %)))
                                     (map (partial destination index slot-id)))
                           (bindings owner)))]
    (when (and (= [group-id] (:parent-ids (fns ref-fn-id)))
               (= [fn-id "ref" [] [field] ref-fn-id nil]
                  (mapv writer [:fn-id :expression-kind :scope-path :target-path :ref-fn-id :type-override-fn-id])))
      (let [targets (reader-ids fn-id field)
            domain (fn [target]
                     (let [record (fns (:input-type-fn-id (fns target)))]
                       (some #(when (= [slot-id physical] [(:field-id %) (:type-id %)]) (:type %))
                             (receipt/entries (:constraint record)))))
            [reader & extra] (filter domain targets)
            type (domain reader)
            group (member index fn-id field)
            forwards (disj targets reader)
            relays (mapv #(member index % slot-id) (sort forwards))]
        (when (and reader (empty? extra) (not (contains? targets nil))
                   (types/map-type? type) (= :text (types/map-key type)) (types/list-type? (types/map-val type))
                   group (= (:id group) (migration/derived-id :lexical-member id))
                   (every? some? relays)
                   (every? #(= #{reader} (reader-ids % slot-id)) forwards))
          {:members (conj relays group)
           :proofs {field {:type type :physical physical} slot-id {:type type :physical physical}}})))))


(defn replay
  "Only stamp generated descriptors born together, with identical evidence
   and a checked compilation at each historical revision."
  [source plan target index trusted all-targets?]
  (reduce
    (fn [current {:keys [fn-id] :as writer}]
      (if-let [{:keys [members proofs] :as evidence} (proof index writer)]
        (let [descriptors (set (map :fn-id members))
              generated (filter #(descriptors (:fn-id %)) (get-in current [:additions :fn-version]))
              stamp (first generated)
              candidate (borrowed/attach current members proofs)
              records (into {} (keep #(when (descriptors (:id %)) [(:id %) (:constraint %)]))
                            (get-in candidate [:additions :fn]))
              checked? (fn [past]
                         (when (= evidence (proof past writer))
                           (let [typed (reduce-kv #(assoc-in %1 [:fns %2 :constraint] %3) past records)
                                 frozen (view/collect-frozen fn-id typed)]
                             (= :checked (get-in (compile/compile-stored frozen fn-id trusted) [:analysis :status])))))]
          (if (and (uuid? (:change-id stamp)) (pos-int? (:change-revision stamp))
                   (= descriptors (set (keys records)) (set (map :fn-id generated)))
                   (every? #(and (nil? (:constraint %)) (nil? (:deleted-at %))
                                 (= (select-keys stamp [:change-id :change-revision :branch-id])
                                    (select-keys % [:change-id :change-revision :branch-id]))) generated)
                   (checked? index) (all-targets? fn-id target index stamp checked?))
            candidate current))
        current))
    plan
    (filter #(= [group-id] (get-in index [:fns (:ref-fn-id %) :parent-ids])) (:binding source))))
