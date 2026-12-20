(ns graphden.test-infra.compiler-harness
  "Parser regression tests need their own writable declarations. Never mix
   a test's slot writes with a compiled stock installation."
  (:require
    [graphden.executor.compile-runtime :as runtime]
    [graphden.executor.interface :as exec]
    [graphden.executor.test-setup :as setup]
    [graphden.packages.sync :as sync]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.exec-harness :as harness]
    [graphden.test-infra.native-packages :as native]))


(defn fixture
  "Install native functions and type aliases, plus the test's own compositions."
  [packages definitions]
  (fn [run]
    (exec/with-clean-registry
      (fn []
        (let [storage (setup/create-test-storage)]
          (try
            (let [{:keys [fn-defs base-fn-defs] :as declarations} (native/load-native packages)
                  names (into #{} (keep :namespace) (concat fn-defs (vals base-fn-defs)))
                  declarations (assoc declarations :namespaces names)
                  info (sync/register-base-fns-from-packages! storage declarations)
                  _ (sync/sync-fn-entities-from-packages! storage declarations info {:skip-type-check? true})
                  ctx (exec/create-context {:storage storage})]
              (runtime/rebuild! ctx)
              (binding [harness/*context* ctx harness/*storage* storage]
                (when (seq definitions) (harness/sync! definitions))
                (run)))
            (finally (sp/close storage))))))))
