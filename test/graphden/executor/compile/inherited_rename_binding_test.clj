(ns graphden.executor.compile.inherited-rename-binding-test
  "A descendant binds the positional content field through its body projection.
   The inherited body projection remains visible through the Run form and
   the executor. A list projection carries references and preserves order."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.crud.structured-run :as run]
    [graphden.executor.compile-runtime :as cr]
    [graphden.executor.test-setup :as setup]
    [graphden.input.list-constructor-receipt :as receipt]
    [graphden.input.rows :as rows]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.exec-harness :as harness]
    [graphden.test-infra.installed-stock :as installed]))


(use-fixtures :once (setup/create-container-fixture)
  (harness/exec-fixture (str (ns-name *ns*)) ["core" "web" "app"])
  (fn [run]
    (harness/sync! [{:name :script-with-body :parent :web.html/wrap-script
                     :input {:body {:type :text :description nil :required false}}
                     :bind {:content [:project [:body]]}
                     :configure {[:content] {:type :text}}}])
    (run)))


(defn- input-rows
  [id]
  (mapv rows/normalize (sp/query-entities harness/*storage* :input-binding {:fn-id id})))


(defn- prepared-context
  [label]
  (installed/prepare-branch-local harness/*context* (harness/fn-id label)))


(defn- execute
  [label args]
  (installed/execute-branch-local harness/*context* (harness/fn-id label) args))


(deftest inherited-rename-binding-test
  (harness/sync! [{:name :irb-src
                   :parent :const
                   :return-type :js-source
                   :bind {:value [:value "REF();"]}}
                  {:name :irb-bound :parent :script-with-body
                   :bind {:body [:value "AAA();"]}}
                  {:name :irb-bare :parent :script-with-body
                   :bind {:body "BBB();"}}
                  {:name :irb-ref :parent :script-with-body
                   :bind {:body [:ref :irb-src]}}
                  {:name :irb-free :parent :script-with-body}])

  (testing "a descendant's literal binding on the ancestor's renamed name lands in the tag"
    (is (= [:script {} "AAA();"]
           (execute "irb-bound" {})))
    (is (= [:script {} "BBB();"]
           (execute "irb-bare" {}))))

  (testing "a ref binding through the renamed name resolves too"
    (is (= [:script {} "REF();"]
           (execute "irb-ref" {}))))

  (testing "the public body field projects to the original positional content slot"
    (let [[edge :as edges] (input-rows (harness/fn-id "irb-bound"))
          slot (sp/read-entity harness/*storage* :slot (first (:target-path edge)))
          [projection] (input-rows (harness/fn-id "script-with-body"))
          source (sp/read-entity harness/*storage* :slot (first (:target-path projection)))]
      (is (= 1 (count edges)))
      (is (= [[] [(:id slot)] "value" "AAA();"] ((juxt :scope-path :target-path :expression-kind :value) edge)))
      (is (= "body" (:name slot)))
      (is (= "content" (:name source)))
      (is (= ["projection" [] [(:id slot)]]
             ((juxt :expression-kind :projection-scope-path :projection-path) projection)))))

  (testing "call-time body reaches a free descendant"
    (is (= [:script {} "YY();"]
           (execute "irb-free" {:body "YY();"})))))


(deftest inherited-rename-surface-test
  (harness/sync! [{:name :irs-free :parent :script-with-body}])

  (testing "the public free-arg surface advertises the ancestor's renamed name"
    (is (= [:body] (vec (cr/free-arg-ext-names (prepared-context "irs-free")
                                               (harness/fn-id "irs-free"))))))

  (testing "call-time args by the RENAMED name reach the descendant"
    (is (= [:script {} "ZZ();"]
           (execute "irs-free" {:body "ZZ();"}))))

  (testing "the original positional name is absent from the public input"
    (is (= #{:body} (cr/free-arg-accepted-names (prepared-context "irs-free") (harness/fn-id "irs-free"))))
    (is (= :execution-error/unknown-arg-name
           (try (execute "irs-free" {:content "YY();"}) nil
                (catch clojure.lang.ExceptionInfo error (:type (ex-data error)))))))

  (testing "the crud (Run-form) surface and the executor surface AGREE on the name"
    ;; The whole point of the contract: one public name, everywhere.
    (is (= #{:body}
           (set (keys (run/public-free-slots (prepared-context "irs-free")
                                             (harness/fn-id "irs-free"))))
           (set (cr/free-arg-ext-names (prepared-context "irs-free")
                                       (harness/fn-id "irs-free"))))))

  (testing "surfaces without inherited renames are untouched (regression pin)"
    ;; Root-slot renames were already chain-aware; a plain composed fn
    ;; keeps its raw surface verbatim.
    (harness/sync! [{:name :irs-plain :parent :web.html/wrap-script}])
    (is (= [:content] (vec (cr/free-arg-ext-names (prepared-context "irs-plain")
                                                  (harness/fn-id "irs-plain")))))))


(deftest renamed-list-slot-binding-test
  (let [items [:list-builder {:tail :append-only :items [[:ref :rls-a] [:ref :rls-b]]}]]
    (harness/sync! [{:name :rls-a :parent :const :bind {:value [:value "a"]}}
                    {:name :rls-b :parent :const :bind {:value [:value "b"]}}
                    {:name :rls-run :parent :do
                     :input {:items {:type :sequence :description nil :required false}}
                     :bind {:steps [:project [:items]]}}
                    {:name :rls-bound :parent :rls-run :bind {:items items}}
                    {:name :rls-deeper :parent :rls-bound
                     :bind {:items [:list-builder {:tail :append-only :items [[:ref :rls-a]]}]}}
                    {:name :rls-hof-bound :parent :call-noargs :bind {:func [:ref :rls-bound]}}]))

  (testing "the renamed field links to an append-only constructor with two ordered references"
    (let [[edge] (input-rows (harness/fn-id "rls-bound"))
          slot (sp/read-entity harness/*storage* :slot (first (:target-path edge)))
          builder (sp/read-entity harness/*storage* :fn (:ref-fn-id edge))
          members (sp/query-entities harness/*storage* :fn-slot {:fn-id (:input-type-fn-id builder)})
          positions (into {} (map (juxt :slot-id :position)) members)
          items (input-rows (:id builder))]
      (is (= "items" (:name slot)))
      (is (receipt/linked-builder? edge builder))
      (is (receipt/append-only? (:constraint builder)))
      (is (= [[0 [] "ref" (harness/fn-id "rls-a")] [1 [] "ref" (harness/fn-id "rls-b")]]
             (sort-by first (map (juxt (comp positions first :target-path) :scope-path :expression-kind :ref-fn-id)
                                 items))))))

  (testing "the renamed :do runs the descendant's steps — last result wins"
    (is (= "b" (execute "rls-bound" {}))))

  (testing "a further fragment extends the chain through the rename"
    (is (= "a" (execute "rls-deeper" {}))))

  (testing "the list crosses a HOF boundary with its projected steps intact"
    (is (= "b" (execute "rls-hof-bound" {})))))
