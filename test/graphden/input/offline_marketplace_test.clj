(ns graphden.input.offline-marketplace-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-marketplace :as market]
    [graphden.input.offline-marketplace-cards :as cards]
    [graphden.input.offline-marketplace-filters :as filters]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(deftest package-captures-must-reach-the-same-physical-input
  (let [[reader callback input-alias field other] (repeatedly 5 random-uuid)
        links {reader callback callback input-alias input-alias field}]
    (is (#'market/connected? links reader field))
    (is (not (#'market/connected? links reader other)))
    (is (not (#'market/connected? (assoc links input-alias reader) reader field)))
    (is (not (#'market/connected? (dissoc links callback) reader field)))))


(deftest the-name-must-reach-the-same-reader-for-nil-and-omission
  (let [reader {:name :pkg-name :slot-id (random-uuid)}
        owner (random-uuid)
        trace (fn [_ _ params]
                {:complete? true
                 :reads [{:reader reader
                          :origin (if (contains? params :pkg-name)
                                    {:kind :supplied :input-key :pkg-name :value (:pkg-name params)}
                                    {:kind :absent})}]})]
    (with-redefs [routes/origin-cell-index trace]
      (is (= #{reader} (#'market/package-reads {} owner))))
    (with-redefs [routes/origin-cell-index (fn [g i params] (trace g i (if (:pkg-name params) params {})))]
      (is (thrown? clojure.lang.ExceptionInfo (#'market/package-reads {} owner))))))


(deftest group-port-covers-every-occurrence-without-conflating-their-identities
  (let [[owner carrier edge a b field] (repeatedly 6 random-uuid)
        reads [[[edge a] [field]] [[edge b] [field]]]
        propose #(#'cards/port owner carrier % reads)
        {:keys [slot member rows]} (propose :item)]
    (is (= (:id slot) (:slot-id member)))
    (is (= carrier (:fn-id member)))
    (is (= reads (mapv (juxt :scope-path :target-path) rows)))
    (is (= [[(:id slot)] [(:id slot)]] (mapv :projection-path rows)))
    (is (= 2 (count (set (map :id rows)))))
    (is (not= (:id slot) (get-in (propose :value) [:slot :id])))))


(deftest inherited-query-reads-stop-at-the-new-input
  (let [[owner child edge nested local field port id] (repeatedly 8 random-uuid)
        param (ids/fn-id "app.marketplace" :_mkq-param)
        inner {:fn-id param :expression-kind "projection" :scope-path [nested local] :target-path [field]
               :projection-path [port] :projection-scope-path []}
        outer (assoc inner :fn-id owner :id id :scope-path [edge nested local]
                     :value-present false :projection-path [field])
        index {:fields {field {:name "request"}} :bindings {param [inner]}
               :by-id {edge {:ref-fn-id child} id outer} :fns {child {:parent-ids [param]}}}
        moves #(#'filters/moves % port)
        expected (assoc outer :scope-path [edge] :target-path [port])]
    (is (= {id expected} (moves index)))
    (is (thrown? clojure.lang.ExceptionInfo (moves (assoc-in index [:fns child :parent-ids] []))))
    (is (thrown? clojure.lang.ExceptionInfo (moves (assoc-in index [:by-id id :projection-path] [port]))))
    (is (thrown? clojure.lang.ExceptionInfo (moves (assoc-in index [:bindings child] [{:target-path [port]}]))))
    (let [version (assoc outer :id (random-uuid) :input-binding-id id :change-revision 7)
          plan {:additions {:input-binding [outer] :input-binding-version [version]}}
          relocate #(#'filters/relocate % index (moves index))
          changes (:additions (relocate plan))]
      (is (= [expected] (:input-binding changes)))
      (is (= [(assoc version :scope-path [edge] :target-path [port])] (:input-binding-version changes)))
      (is (thrown? clojure.lang.ExceptionInfo (relocate (update-in plan [:additions :input-binding-version] conj version)))))))


(deftest tag-callback-and-card-have-independent-item-identities
  (let [tags (ids/fn-id "app.marketplace" :_mki-tags)
        card (ids/fn-id "app.marketplace" :_mki-card)
        [input field] (repeatedly 2 random-uuid)
        member {:id (random-uuid) :fn-id input :slot-id field :position 3}
        writer {:id (random-uuid) :expression-kind "ref" :scope-path [] :target-path [field] :ref-fn-id card}
        projection #(hash-map :id (random-uuid) :expression-kind "projection"
                              :scope-path [(random-uuid)] :target-path [(random-uuid)] :projection-path [field])
        rows [writer (projection) (projection)]
        index {:fns {tags {:input-type-fn-id input}} :members {input [member]}
               :fields {field {:id field :name "item"}} :bindings {tags rows}}
        plan {:additions {:fn-slot [member] :fn-slot-version [(assoc member :fn-slot-id (:id member))]
                          :input-binding rows :input-binding-version (mapv #(assoc % :input-binding-id (:id %)) rows)}}
        edited (:additions (#'cards/separate-tag-item plan index))
        new-field (get-in edited [:fn-slot 0 :slot-id])]
    (is (not= field new-field))
    (is (= new-field (get-in edited [:fn-slot-version 0 :slot-id])))
    (is (= "item" (:name (first (:slot edited)))))
    (doseq [kind [:input-binding :input-binding-version]]
      (is (= (mapv :id rows) (mapv :id (edited kind))))
      (is (= [new-field] (get-in edited [kind 0 :target-path])))
      (is (= [[new-field] [new-field]] (mapv :projection-path (rest (edited kind))))))
    (is (thrown? clojure.lang.ExceptionInfo
          (#'cards/separate-tag-item plan (assoc-in index [:bindings tags 1 :projection-path] [(random-uuid)]))))))


(deftest item-dictionaries-require-distinct-writers-on-the-card-input
  (let [market-id (partial ids/fn-id "app.marketplace")
        [input item installs reviews] (repeatedly 4 random-uuid)
        writer (fn [id slot]
                 {:ref-fn-id (market-id id) :expression-kind "ref"
                  :scope-path [] :target-path [slot]})
        dictionary {:type-fn-id (ids/primitive-fn-id :jsonb)}]
    (doseq [[card rows] [[:_sfi-card :_sfi-rows] [:_mki-card :_mki-rows]]]
      (let [owner (market-id card)
            proof #(#'cards/item-aggregates? % owner)
            index {:fns {owner {:input-type-fn-id input}}
                   :members {input (mapv #(hash-map :slot-id %) [item installs reviews])}
                   :fields {installs dictionary reviews dictionary}
                   :bindings {owner [(writer rows item)
                                     (writer :marketplace-install-map installs)
                                     (writer :marketplace-review-map reviews)]}}]
        (is (proof index))
        (is (not (proof (update-in index [:members input] pop))))
        (is (not (proof (assoc-in index [:bindings owner 1 :target-path] [reviews]))))
        (is (not (proof (assoc-in index [:bindings owner 0 :ref-fn-id] (random-uuid)))))
        (is (not (proof (assoc-in index [:bindings owner 2 :scope-path] [owner]))))
        (is (not (proof (update index :fields dissoc installs))))))))
