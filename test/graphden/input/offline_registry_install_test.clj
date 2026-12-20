(ns graphden.input.offline-registry-install-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-lexical-callbacks :as callbacks]
    [graphden.input.offline-registry-install :as install]))


(deftest installer-reads-must-stay-inside-the-same-child
  (let [[handler edge nested field source] (repeatedly 5 random-uuid)
        call {:id edge :fn-id handler}
        row {:id (migration/derived-id :archived-handler-read handler [edge nested] field)
             :fn-id handler :expression-kind "projection" :value-present false
             :scope-path [edge nested] :target-path [field]
             :projection-scope-path [edge] :projection-path [source]}
        omitted {:id (random-uuid) :fn-id handler :expression-kind "value" :value-present true :value nil
                 :scope-path [edge nested] :target-path [source]}
        reads #(#'install/child-reads {:bindings {handler %}} call)]
    (is (= #{(assoc (dissoc row :id :fn-id) :scope-path [nested] :projection-scope-path [])
             (assoc (dissoc omitted :id :fn-id) :scope-path [nested])}
           (reads [row omitted])))
    (doseq [changed [(assoc row :projection-scope-path [])
                     (assoc row :projection-scope-path [(random-uuid)])
                     (assoc row :id (random-uuid))
                     (assoc row :scope-path [edge])
                     (assoc row :expression-kind "ref")]]
      (is (thrown? clojure.lang.ExceptionInfo (reads [changed]))))
    (is (thrown? clojure.lang.ExceptionInfo (reads [row row])))
    (is (thrown? clojure.lang.ExceptionInfo (reads [row (assoc omitted :value "caller")])))))


(deftest partial-replay-preserves-other-fields-and-closures
  (let [left [(random-uuid) []]
        right [(random-uuid) []]
        route {:kind :input-field :address right :type :text}
        after {:status :checked :public-input {:routes {[:other] route}}
               :closures {:site {:parameters [:request] :external-captures [{:target right}]}}}
        before (-> after
                   (assoc-in [:public-input :routes [:moved]] (assoc route :address left))
                   (update-in [:closures :site :external-captures] conj {:target left}))
        valid? #(callbacks/preserved-partial-captures? before % #{left})]
    (is (valid? after))
    (is (not (valid? before)))
    (is (not (valid? (assoc-in after [:public-input :routes [:other] :type] :int))))
    (is (not (valid? (assoc-in after [:closures :site :external-captures] []))))
    (is (not (valid? (assoc-in after [:closures :site :parameters] []))))
    (is (not (valid? (assoc after :status :rejected))))))
