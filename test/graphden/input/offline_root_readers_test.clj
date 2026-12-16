(ns graphden.input.offline-root-readers-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-root-readers :as roots]))


(deftest root-recovery-preserves-writer-and-version-identities
  (let [[owner from root writer version target] (repeatedly 6 random-uuid)
        before [[owner []] [from]]
        after [[owner []] [root]]
        row {:id writer :fn-id owner :scope-path [] :target-path [from] :ref-fn-id target}
        stamp (assoc row :id version :input-binding-id writer :change-revision 42)
        claim {:owner owner :writer writer :from from :root root}
        plan {:mapping {:binding-origins {before writer}}
              :additions {:input-binding [row] :input-binding-version [stamp]}}
        move #(#'roots/install {} % claim)
        result (move plan)]
    (is (= {after writer} (get-in result [:mapping :binding-origins])))
    (is (= [(assoc row :target-path [root])] (get-in result [:additions :input-binding])))
    (is (= [(assoc stamp :target-path [root])] (get-in result [:additions :input-binding-version])))
    (doseq [conflict [(assoc-in plan [:mapping :binding-origins after] (random-uuid))
                      (assoc-in plan [:mapping :binding-origins before] (random-uuid))
                      (assoc-in plan [:additions :input-binding-version 0 :target-path] [root])
                      (update-in plan [:additions :input-binding-version] conj stamp)
                      (assoc-in plan [:additions :input-binding-version] [])]]
      (is (thrown? clojure.lang.ExceptionInfo (move conflict))))))
