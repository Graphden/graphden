(ns ^:serial graphden.executor.browser-preview-test
  "Serial because the security sentinels replace process-wide boundary vars."
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.browser-preview :as preview]
    [graphden.executor.browser-snapshot :as snapshot]
    [graphden.executor.browser-source :as source]
    [graphden.input.read-view :as view]
    [graphden.tenancy.context :as tenancy]))


(defn- reason
  [thunk]
  (try (thunk) nil
       (catch clojure.lang.ExceptionInfo error (:reason (ex-data error)))))


(deftest tenancy-refusal-precedes-privileged-reads
  (let [reads (atom [])]
    (with-redefs [tenancy/tenancy-addon-active? (constantly true)
                  snapshot/capture-context-policy #(swap! reads conj [:policy %])
                  source/with-snapshot (fn [& args] (swap! reads conj [:snapshot args]))]
      (is (= :tenancy-disabled (reason #(preview/export-current {} {}))))
      (is (empty? @reads)))))


(deftest non-transactional-storage-fails-closed
  (with-redefs [tenancy/tenancy-addon-active? (constantly false)]
    (is (= :snapshot-storage-unsupported
           (reason #(preview/export-current {} {:view (random-uuid)}))))))


(deftest malformed-entry-identities-cannot-read-graph-or-classify-policy
  (let [reads (atom [])]
    (with-redefs [tenancy/tenancy-addon-active? (constantly false)
                  snapshot/capture-context-policy #(swap! reads conj [:policy %])
                  source/with-snapshot (fn [& args] (swap! reads conj [:snapshot args]))]
      (doseq [entries [{} {:view nil} {:view "not-a-uuid"}
                       {:view (str (random-uuid))} {:unknown (random-uuid)}]]
        (is (= :invalid-entries (reason #(preview/export-current {} entries)))))
      (is (empty? @reads)))))


(deftest nested-projections-follow-references-even-at-one-level
  (let [owner (random-uuid)
        edge (random-uuid)
        child (random-uuid)
        frozen {:bindings {edge {:ref-fn-id child}}}
        row {:fn-id owner :expression-kind "projection" :scope-path [edge]}
        nested? #'preview/nested-projection?]
    (is (nested? {} frozen row))
    (is (not (nested? {} frozen (assoc row :scope-path []))))
    (is (not (nested? {:fns {owner {}}} frozen row)))
    (is (not (nested? {} (assoc-in frozen [:fns child :constraint] ["graphden.input/list-constructor/2"]) row)))))


(deftest rejected-input-must-not-retry-through-another-exporter
  (let [id (random-uuid)]
    (binding [source/*installed-inputs* {:fns {}}]
      (with-redefs [tenancy/tenancy-addon-active? (constantly false)
                    snapshot/capture-context-policy (constantly {})
                    source/with-context-snapshot (fn [_ storage f] (f storage identity))
                    view/collect-roots (fn [& _] (throw (ex-info "private" {:type :input/compile-rejected})))
                    source/collect-closure (fn [& _] (throw (AssertionError. "Unexpected fallback")))]
        (is (= :input-rejected (reason #(preview/export-current {} {:view id}))))))))
