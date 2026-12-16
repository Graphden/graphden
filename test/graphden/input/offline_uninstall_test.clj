(ns graphden.input.offline-uninstall-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-uninstall :as uninstall]))


(deftest error-response-shares-only-the-exact-inherited-envelope
  (let [[owner source edge alias envelope leaf test-edge a b] (repeatedly 9 random-uuid)
        direct {:scope-path [test-edge] :target-path [source]}
        nested (fn [id] {:scope-path [edge id] :target-path [leaf]})
        claim {:owner owner :member {:slot-id source} :reads [direct (nested a) (nested b)]}
        relay (fn [id] {:scope-path [id] :target-path [leaf] :expression-kind "projection"
                        :projection-scope-path [] :projection-path [envelope]})
        forward #(:reads (#'uninstall/forward claim edge alias envelope %))
        [predicate error] (forward [(relay a) (relay b)])]
    (is (= direct predicate))
    (is (= [[edge] [alias] [source]] (mapv error [:scope-path :target-path :projection-path])))
    (doseq [bad [[(relay a)] [(relay a) (relay a)] [(relay a) (relay b) (relay test-edge)]
                 [(relay a) (assoc (relay b) :projection-path [leaf])]
                 [(relay a) (assoc (relay b) :target-path [envelope])]]]
      (is (thrown? clojure.lang.ExceptionInfo (forward bad))))))
