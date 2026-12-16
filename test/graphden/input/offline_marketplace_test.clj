(ns graphden.input.offline-marketplace-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-marketplace :as market]
    [graphden.input.offline-marketplace-cards :as cards]
    [graphden.input.offline-marketplace-filters :as filters]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(deftest package-captures-must-reach-the-same-physical-input
  (let [[reader callback alias field other] (repeatedly 5 random-uuid)
        links {reader callback callback alias alias field}]
    (is (#'market/connected? links reader field))
    (is (not (#'market/connected? links reader other)))
    (is (not (#'market/connected? (assoc links alias reader) reader field)))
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
