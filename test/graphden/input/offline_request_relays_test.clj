(ns graphden.input.offline-request-relays-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-request-relays :as relays]))


(deftest optional-request-requires-explicit-nil
  (let [[owner field use-id] (repeatedly 3 random-uuid)
        request {:name :request :type [:union :null {:uri :text}] :required false}
        route (assoc request :address [[owner [use-id]] [field]] :origin-field-id field)
        contract (assoc request :id field :default nil)
        check #(#'relays/optional-request? {:scopes {[use-id] {:configured-contract {:fields [%]}}}} route)]
    (is (check contract))
    (is (not (check (dissoc contract :default))))
    (is (not (check (assoc contract :default false))))
    (is (not (check (assoc contract :id (random-uuid)))))
    (is (not (check (assoc contract :required true))))
    (is (not (check (assoc contract :type :any))))))


(deftest reader-coverage-is-occurrence-specific
  (let [[root child left right slot] (repeatedly 5 random-uuid)
        index {:by-id {left {:ref-fn-id child} right {:ref-fn-id child}}}
        check #(#'relays/exact-reads? {} {} index root %)]
    (with-redefs-fn {#'relays/ports (fn [_ _ id]
                                      (condp = id
                                        root [[[left] [slot]] [[right] [slot]]]
                                        child [[[] [slot]]]))}
      (fn []
        (is (check [[left] [right]]))
        (is (not (check [[left] [left]])))
        (is (not (check [[left]])))
        (is (not (check [[left] [right] [(random-uuid)]])))))))


(deftest a-caller-can-override-a-request-or-read-through-it
  (let [[owner use-id] (repeatedly 2 random-uuid)
        refs {use-id {:ref-fn-id owner}}
        blocked #(#'relays/targeted {:by-id (assoc refs (random-uuid) %)})]
    (is (= #{owner} (blocked {:scope-path [use-id]})))
    (is (= #{owner} (blocked {:projection-scope-path [(random-uuid) use-id]})))
    (is (empty? (blocked {:scope-path []})))))


(deftest a-new-child-port-invalidates-the-outer-leaf-address
  (let [[parent child peer edge inner other] (repeatedly 6 random-uuid)
        index {:by-id {edge {:ref-fn-id child}}}
        outer {:owner parent :reads [{:scope-path [other edge inner]}]}
        nested {:owner child :reads [{:scope-path [inner]}]}
        separate {:owner peer :reads [{:scope-path [other]}]}]
    (is (= [nested separate] (#'relays/innermost-relays index [outer nested separate])))
    (is (= [outer separate] (#'relays/innermost-relays index [outer separate])))))
