(ns graphden.input.offline-ordinary-captures-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-ordinary-captures :as ordinary]))


(deftest direct-capture-requires-the-archived-cell-and-parameter
  (let [[owner slot edge port callback override writer] (repeatedly 7 random-uuid)
        source [[owner []] [slot]]
        address [[owner []] [port]]
        claim {:owner owner :writer writer :override override :member {:slot-id slot}
               :reader {:edge edge :port port :callback callback :parameter :item}}
        capture {:role :capture :from [[owner [edge]] [slot]] :source source :via edge}
        policy {:address source :binding-id writer :type-override-fn-id override :status :checked :type-policy :accepted}
        analysis {:status :checked :closures {address {:parameters [:item] :captures [capture]}}
                  :scopes {[edge] {:fn-id callback} [] {:metadata-proofs {writer policy}}}}
        check #(#'ordinary/same-capture? % claim)]
    (is (check analysis))
    (is (not (check (assoc-in analysis [:closures address :parameters] [:name]))))
    (is (not (check (assoc-in analysis [:closures address :captures 0 :source] address))))
    (is (not (check (assoc-in analysis [:closures address :captures 0 :via] (random-uuid)))))
    (is (not (check (assoc-in analysis [:scopes [edge] :fn-id] (random-uuid)))))
    (is (not (check (assoc-in analysis [:scopes [] :metadata-proofs writer :type-policy] :rejected))))
    (is (not (check (update-in analysis [:scopes [] :metadata-proofs] dissoc writer))))
    (is (#'ordinary/same-capture? (update analysis :scopes dissoc []) (dissoc claim :override)))))


(deftest closed-input-needs-the-complete-projection-set
  (let [[edge child a b other slot port writer] (repeatedly 8 random-uuid)
        rows (mapv (fn [id] {:scope-path [id] :target-path [slot] :expression-kind "projection"
                             :projection-scope-path [] :projection-path [port]}) [a b])
        claim {:writer writer :reads (mapv #(assoc % :scope-path [edge %2]) rows [a b])}
        collapse #(#'ordinary/closed-port {:by-id {edge {:ref-fn-id child}} :bindings {child %}} claim)
        moved (:reads (collapse rows))]
    (is (= 1 (count moved)))
    (is (= [[edge] [port]] ((juxt :scope-path :target-path) (first moved))))
    (is (= claim (collapse (pop rows))))
    (is (= claim (collapse (conj rows (assoc (first rows) :scope-path [other])))))
    (is (= claim (collapse (assoc-in rows [0 :projection-scope-path] [other]))))
    (is (= claim (collapse (assoc-in rows [1 :target-path] [other]))))))
