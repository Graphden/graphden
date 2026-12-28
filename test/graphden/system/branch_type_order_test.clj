(ns graphden.system.branch-type-order-test
  "A cold branch records referenced functions before their callers."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.executor.compile.deps :as deps]
    [graphden.executor.registry.core :as registry]
    [graphden.packages.records.ids :as ids]
    [graphden.system.branch-router.recheck :as recheck]
    [graphden.test-infra.exec-harness :as harness]
    [graphden.types.diagnostics :as diag]))


(use-fixtures :once (harness/exec-fixture (str (ns-name *ns*)) ["core"]))


(deftest cold-branch-recheck-restores-transitive-free-args-before-checking-a-child
  (binding [diag/*diagnostics-override* (atom {})]
    (harness/sync!
      [{:name :order-leaf :parent :str-trim
        :input {:label {:type :text :required false :description nil}}
        :bind {:string [:project [:label]]}}
       {:name :order-wrapper :parent :str-upper :bind {:string [:ref :order-leaf]}}
       {:name :order-child :parent :order-wrapper :bind {[:string :label] [:value "cold"]}}])
    (let [[leaf wrapper child] (mapv #(ids/fn-id nil %) [:order-leaf :order-wrapper :order-child])
          ctx (assoc harness/*context*
                     :rich-types-atom (registry/fork-rich-types-atom (registry/active-rich-types-atom))
                     :per-org-rich-atom (registry/fork-per-org-rich-atom (registry/active-per-org-rich-atom)))
          signature #(select-keys (get-in @(:rich-types-atom ctx) [:by-id %]) [:args :return])]
      (is (empty? (signature child)))
      (recheck/call-with-ctx-slices ctx #(recheck/record-own-fn-types! ctx nil [child wrapper leaf]))
      (testing "a transitive reader retains the renamed input"
        (is (= {:args {:string {:label :text}} :return :text} (signature wrapper))))
      (testing "the child closes the reader on the first cold recheck"
        (is (= {:args {} :return :text} (signature child)))
        (is (empty? (diag/errors-for-fn nil child)))))))


(deftest dependency-order-reports-cycles-without-dropping-independent-functions
  (is (= {:ordered [:leaf :caller :cycle-a :cycle-b]
          :cyclic [:cycle-a :cycle-b]}
         (deps/dependency-order {:leaf #{:caller}
                                 :external #{:leaf}
                                 :cycle-a #{:cycle-b}
                                 :cycle-b #{:cycle-a}}
                                [:cycle-b :caller :leaf :cycle-a]))))


(deftest a-branch-with-no-own-functions-needs-no-storage-read
  (is (nil? (recheck/record-own-fn-types! {} nil []))))
