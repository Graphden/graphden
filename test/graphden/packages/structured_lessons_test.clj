(ns ^:integration ^:serial graphden.packages.structured-lessons-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.interface :as exec]
    [graphden.executor.test-setup :as setup]
    [graphden.input.stock-catalog :as stock]
    [graphden.packages.loader :as loader]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.structured-lessons :as lessons]
    [graphden.packages.sync :as sync]
    [graphden.storage.protocol.core :as sp]
    [graphden.system.config :as config]
    [graphden.system.init.packages]
    [graphden.versioning.storage.core :as vs]
    [integrant.core :as ig])
  (:import
    (java.io
      File)))


(use-fixtures :once (setup/create-container-fixture) exec/with-clean-registry exec/with-isolated-rich-types)


(deftest pinned-lesson-addition-does-not-republish-core
  (let [storage (setup/create-versioned-test-storage)
        _ (sync/register-base-fns-from-packages! storage (loader/load-packages ["core"]))
        versions #(set (map :id (sp/query-entities (vs/unwrap storage) :fn-version {})))
        core-ids (mapv :id (sp/query-entities storage :fn {}))
        core-history #(set (map :id (sp/query-entities (vs/unwrap storage) :fn-version {:fn-id core-ids})))
        initial (versions)
        catalog {:branch (vs/current-branch-id storage) :fn [] :slot [] :fn-slot [] :input-binding []}
        receipt {:format :graphden/stock-installation-v1 :catalog catalog :package-names ["core"]}
        original (stock/installation-digest receipt)
        install #(lessons/install! storage receipt %)
        {:keys [primitive-inputs extra-package-names]} (:app/packages (config/read-config :test ["system-structured-lessons.edn"]))
        roots (set (map :fn-id primitive-inputs))
        file (File/createTempFile "graphden-lessons" ".edn")]
    (try
      (is (thrown? clojure.lang.ExceptionInfo (install "invalid")))
      (let [publish sync/publish-addition!]
        (with-redefs [sync/publish-addition! (fn [target addition]
                                               (publish target addition)
                                               (throw (ex-info "Interrupted installation" {})))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Interrupted installation" (install original)))))
      (is (empty? (sp/query-entities storage :ns {:name "lessons"})))
      (is (= initial (versions)))
      (let [{extended :receipt digest :digest} (install original)
            installed (versions)
            packages (loader/load-packages (into ["core"] extra-package-names) {:primitive-inputs primitive-inputs})
            boot #(ig/init-key :exec/base-fns {:storage storage :packages packages
                                               :stock-receipt (File/.getPath file) :stock-digest %})]
        (is (= initial (core-history)))
        (is (= catalog (:catalog extended)))
        (is (= 6 (count roots)))
        (is (= roots (into #{} (map :id) (sp/query-entities storage :fn {:id (vec roots)}))))
        (is (thrown? clojure.lang.ExceptionInfo (install original)))
        (spit file (pr-str extended))
        (is (thrown? clojure.lang.ExceptionInfo (boot original)))
        (let [registered (boot digest)
              prepare parse/prepare-module
              calls (atom 0)]
          (is (= roots (set (keys (::owned/primitive-input-types (meta (:base-fns registered)))))))
          (with-redefs [parse/prepare-module (fn [& args]
                                               (swap! calls inc)
                                               (apply prepare args))]
            (is (= [] (ig/init-key :exec/fn-entities {:storage storage :packages packages :base-fns registered})))
            (is (= 1 @calls))))
        (let [altered (assoc extended :module-digest "wrong")]
          (spit file (pr-str altered))
          (is (thrown? clojure.lang.ExceptionInfo (boot (stock/installation-digest altered)))))
        (is (= installed (versions))))
      (finally (File/.delete file)))))
