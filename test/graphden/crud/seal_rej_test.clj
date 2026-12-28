(ns graphden.crud.seal-rej-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.metadata :as metadata]))


(deftest terminal-policy-protects-both-directions-of-an-overlap
  (let [[parent child sibling a b c] (repeatedly 6 random-uuid)
        ctx {:fns {parent {} child {:parent-ids [parent]} sibling {}}}
        seal {:id (random-uuid) :origin-fn-id parent :terminal true :target-path [a b]}
        check (fn [owner path]
                (try
                  (#'metadata/validate-seals! ctx [seal {:origin-fn-id owner :target-path path}])
                  (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))]
    (doseq [path [[a] [a b] [a b c]]]
      (is (= :terminal-seal (check child path)))
      (is (nil? (check parent path)))
      (is (nil? (check sibling path))))
    (is (nil? (check child [a c])))))
