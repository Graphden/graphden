(ns graphden.input.offline-callback-maps-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-callback-maps :as callbacks]))


(deftest historical-route-requires-visible-immutable-edges
  (let [[branch owner target reader edge item field] (repeatedly 7 random-uuid)
        event {:id (random-uuid) :branch-id branch :created-at #inst "2026-01-01"}
        stamp (assoc event :created-at #inst "2026-01-02")
        append {:id edge :fn-id owner :slot-id field :list-append true}
        context {:branch branch :source-rows {edge append}
                 :versions {edge [(assoc (merge append event) :binding-id edge)]}
                 :function-versions (into {} (map #(vector % [(assoc event :fn-id %)])) [owner target reader])
                 :list-uses {item {:event (assoc event :binding-id edge :item-id item)}}}
        visible? #(#'callbacks/historical-route? % stamp target {:fn-id reader :uses [item]} {:fn-id owner})]
    (is (visible? context))
    (doseq [changed [(assoc context :branch (random-uuid))
                     (assoc context :list-uses {})
                     (assoc-in context [:versions edge 0 :slot-id] (random-uuid))
                     (assoc-in context [:versions edge 0 :change-revision] 4)
                     (assoc-in context [:list-uses item :event :created-at] #inst "2026-01-03")
                     (assoc-in context [:function-versions target 0 :deleted-at] #inst "2026-01-02")
                     (update-in context [:function-versions reader] conj event)]]
      (is (not (visible? changed))))))


(deftest malformed-history-does-not-hide-other-failures
  (let [probe (fn [ctx reason]
                (with-redefs-fn {#'callbacks/positional-route-scope
                                 (fn [_ _] (throw (ex-info "Invalid route" {:type reason})))}
                  #(#'callbacks/checked-route-scope ctx {})))]
    (is (nil? (probe {:historical? true} :compile/invalid-lambda-params)))
    (is (nil? (probe {:historical? true} :compile/ambiguous-lambda-params)))
    (is (thrown? clojure.lang.ExceptionInfo (probe {} :compile/invalid-lambda-params)))
    (is (thrown? clojure.lang.ExceptionInfo (probe {:historical? true} :unexpected)))))


(deftest historical-and-live-routes-must-agree
  (let [row {:id (random-uuid) :scope [(random-uuid)]}
        proof (fn [latest]
                (with-redefs-fn {#'callbacks/positional-route-scope (fn [_ binding] (:scope binding))}
                  #(#'callbacks/checked-route-scope
                    {:current-index (delay {:source-rows {(:id row) latest}})} row)))]
    (is (= (:scope row) (proof row)))
    (is (nil? (proof nil)))
    (is (nil? (proof (assoc row :scope [(random-uuid)]))))))
