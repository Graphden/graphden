(ns graphden.system.installed-packages-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.stock-catalog :as stock]
    [graphden.packages.owned :as owned]
    [graphden.packages.sync :as sync]
    [graphden.system.init.exec]
    [graphden.system.init.packages :as packages]
    [graphden.versioning.storage.core :as vs]
    [integrant.core :as ig])
  (:import
    (java.io
      File)))


(deftest pinned-installation-does-not-republish-package-definitions
  (let [file (File/createTempFile "graphden-installation" ".edn")
        branch (random-uuid)
        catalog {:branch branch :fn [{:id (random-uuid)}] :slot [] :fn-slot [] :input-binding []}
        receipt {:format :graphden/stock-installation-v1 :catalog catalog :package-names ["core"]}
        config {:storage (vs/->VersionedStorage nil branch) :packages {:packages [{:name "core"}]}
                :stock-receipt (File/.getPath file) :stock-digest (stock/installation-digest receipt)}
        calls (atom [])
        owners (atom #{})
        unexpected (fn [& _] (throw (AssertionError. "Unexpected graph write")))]
    (try
      (spit file (pr-str receipt))
      (with-redefs [owned/record-owned-ids! #(swap! owners into %)
                    sync/register-base-fns-from-packages! unexpected
                    sync/sync-fn-entities-from-packages! unexpected
                    sync/prepare-base-fns-from-packages! (fn [packages]
                                                           (swap! calls conj packages)
                                                           {:base-fns {}})]
        (doseq [invalid [(dissoc config :stock-digest)
                         (dissoc config :stock-receipt)
                         (assoc config :stock-digest "wrong")
                         (assoc config :extra-base-fns {:other identity})
                         (assoc-in config [:storage :branch-id] (random-uuid))
                         (assoc-in config [:packages :packages 0 :name] "other")]]
          (is (thrown? clojure.lang.ExceptionInfo (ig/init-key :exec/base-fns invalid))))
        (is (empty? @calls))
        (is (empty? @owners))
        (let [prepared (ig/init-key :exec/base-fns config)
              opts (assoc config :base-fns prepared)]
          (is (= (:fn catalog) (ig/init-key :exec/fn-entities opts)))
          (is (= [(:packages config)] @calls))
          (is (= #{(get-in catalog [:fn 0 :id])} @owners))
          (let [ctx (ig/init-key :exec/context opts)]
            (try
              (is (some? (:stock-source ctx)))
              (finally (ig/halt-key! :exec/context ctx)))))
        (spit file " {}" :append true)
        (is (thrown? clojure.lang.ExceptionInfo (ig/init-key :exec/base-fns config))))
      (finally (File/.delete file)))))


(deftest only-installed-native-roots-supply-authoring-contracts
  (let [[root child missing foreign input result] (repeatedly 6 random-uuid)
        row {:name "transform" :input-type-fn-id input :return-type-fn-id result}
        catalog {:fn [(assoc row :id root) (assoc row :id child :parent-ids [root])
                      (assoc row :id missing) (assoc row :id foreign)]}
        base (with-meta {:transform identity} {::owned/native-signatures {root {} child {} foreign {}}})]
    (with-redefs [owned/owned-impl? (fn [id impl] (and (not= foreign id) (identical? impl identity)))]
      (let [result (#'packages/installed-inputs base catalog)]
        (is (= {root input} (::owned/primitive-input-types (meta result))))
        (is (= base result))
        (is (= (::owned/native-signatures (meta base)) (::owned/native-signatures (meta result))))))))
