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
