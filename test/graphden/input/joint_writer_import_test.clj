(ns ^:serial graphden.input.joint-writer-import-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.joint-writer-cells-test :as writers]
    [graphden.input.source :as source]
    [graphden.input.source-certification :as cert]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.records.parse :as parse]))


(deftest a-dependent-package-replays-the-original-joint-owner-from-staged-source
  (let [{:keys [root prepared signatures result entry]} (writers/fixture)
        {:keys [source proposed captured-inputs]} entry
        module-ns (:namespace source)
        local [{:namespace "joint.import" :name :run :parent (keyword module-ns "read")
                :args {:value (keyword module-ns "root")}}]
        context (parse/prepare-module local (:name->id prepared) (:defs-by-name prepared))
        imported (cert/verify-plan context local (:source-proof result) signatures)
        package (:package imported)
        verifier (get-in result [:source-proof :joint-capture-verifiers root])
        original {:namespace module-ns :fns [(dissoc source :namespace :source-file)]}
        module (assoc original :input-format 2 :fns [(dissoc proposed :namespace :source-file)])
        reject (fn [package]
                 (try (snapshot/with-staged-module package original module)
                      nil
                      (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))]
    (is (seq (:joint-writers captured-inputs)))
    (is (fn? verifier))
    (is (identical? verifier (get-in imported [:source-proof :joint-capture-verifiers root])))
    (is (= :authored-source-equivalent (get-in imported [:plan :definitions 0 :verification])))
    (is (= (first (:fns module))
           (get-in (snapshot/with-staged-module package original module) [:staged-proposals root])))
    (is (= :unverified-staged-declaration (reject (update-in package [:prepared ::source/joint-capture-verifiers] dissoc root))))
    (is (= :unverified-staged-declaration (reject (update-in package [:closure-baselines root :captured-inputs] dissoc :joint-writers))))))
