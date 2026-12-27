(ns graphden.system.installed-packages-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.registry.core :as registry]
    [graphden.input.stock-catalog :as stock]
    [graphden.packages.linked-runtime :as linked]
    [graphden.packages.loader :as loader]
    [graphden.packages.manifest :as manifest]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.structured-layout :as layout]
    [graphden.packages.structured-types :as structured-types]
    [graphden.packages.sync :as sync]
    [graphden.system.config :as config]
    [graphden.system.init.exec]
    [graphden.system.init.packages]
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
        row (first (:fn catalog))
        config {:storage (vs/->VersionedStorage nil branch)
                :packages {:packages [{:name "core"}] :structured-signatures {}
                           :structured-modules {"resources/packages/core/example/fns.edn" {:input-format 2}}
                           :structured-graph {:fns {(:id row) row} :fields {} :members {} :bindings {}}}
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
                         (update config :packages dissoc :structured-graph)
                         (assoc-in config [:packages :structured-graph] {})
                         (assoc-in (dissoc config :stock-receipt :stock-digest) [:packages :structured-graph] {})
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
              (is (identical? (get-in config [:packages :structured-modules])
                              (get-in ctx [:stock-source :template-modules])))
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
      (let [result (#'linked/installed-inputs base catalog)]
        (is (= {root input} (::owned/primitive-input-types (meta result))))
        (is (= base result))
        (is (= (::owned/native-signatures (meta base)) (::owned/native-signatures (meta result))))))))


(deftest linked-closure-is-bound-to-the-independent-installation
  (let [[owner input field row-id] (repeatedly 4 random-uuid)
        function {:id owner :input-type-fn-id input}
        row {:id row-id :fn-id owner :value [1 2]}
        catalog {:fn [function] :fn-slot [] :slot [{:id field}] :input-binding [row]}
        graph {:fns {owner function} :fields {field {:id field}} :bindings {row-id row}
               :members {input []}}]
    (is (true? (stock/verify-linked! catalog graph)))
    (doseq [changed [(assoc graph :members {})
                     (assoc-in graph [:bindings row-id :value] '(1 2))
                     (assoc-in graph [:bindings row-id :value] [1.0 2])
                     (assoc-in graph [:fields field :name] "stale")
                     (assoc-in graph [:fns (random-uuid)] function)]]
      (is (thrown? clojure.lang.ExceptionInfo (stock/verify-linked! catalog changed))))
    (is (thrown? clojure.lang.ExceptionInfo (stock/verify-linked! (update catalog :fn conj function) graph)))))


(deftest structured-package-selection-cannot-fall-back-to-classpath-modules
  (let [pin (apply str (repeat 64 "a"))
        selection {:structured-directory "release" :structured-sha256 pin}
        names ["core"]
        reads (atom [])
        load-set (fn [config opts] (loader/load-structured-directory names config opts))]
    (with-redefs [loader/load-packages (fn [& _] (throw (AssertionError. "Unexpected classpath fallback")))
                  layout/read-directory (fn [path] (swap! reads conj path) {:payload :bytes :files :files})
                  loader/load-structured-packages vector]
      (doseq [[config opts] [[(dissoc selection :structured-directory) {}]
                             [(dissoc selection :structured-sha256) {}]
                             [(assoc selection :structured-sha256 "invalid") {}]
                             [selection {:primitive-inputs []}]]]
        (is (thrown? clojure.lang.ExceptionInfo (load-set config opts))))
      (is (empty? @reads))
      (is (= [names :bytes pin :files {}] (load-set selection {})))
      (is (= ["release"] @reads)))))


(deftest linked-types-never-reenter-the-original-composition-parser
  (let [id (ids/fn-id "app.example" :child)
        helper (ids/fn-id "app.example" :_private)
        entry {:namespace "app.example" :name :child :args {:x :text} :return :text :execution :unknown
               :effects #{} :resolved-bindings {:password {:value "private"}}}
        signature (structured-types/project entry)
        graph {:fns {id {:name "child" :parent-ids [(random-uuid)]}
                     helper {:name "_private" :parent-ids [(random-uuid)]}}}
        field (random-uuid)
        proof {:fields [field] :fingerprint (apply str (repeat 64 "b"))}
        signatures {id (assoc signature :browser-input proof) helper (assoc signature :name :_private)}
        packages {:fn-defs [{:namespace "app.example" :name :child}]
                  :structured-graph graph :structured-signatures signatures}
        config {:base-fns {:stock-catalog {:fn []}} :packages packages}
        calls (atom {})]
    (is (not (contains? signature :resolved-bindings)))
    (is (not (contains? signature :args)))
    (with-redefs [registry/record-rich-types-raw! (fn [owner label info] (swap! calls assoc owner [label info]))]
      (doseq [changed [(dissoc signatures id) (dissoc signatures helper)
                       (assoc-in signatures [id :resolved-bindings] {})
                       (assoc-in signatures [id :browser-input :values] {})
                       (assoc-in signatures [id :browser-input :fingerprint] "unverified")
                       (assoc-in signatures [id :browser-input :fields] [field field])
                       (assoc-in signatures [id :namespace] "other")
                       (assoc-in signatures [id :return] nil)]]
        (is (thrown? clojure.lang.ExceptionInfo
              (ig/init-key :exec/fn-entities (assoc-in config [:packages :structured-signatures] changed)))))
      (is (empty? @calls))
      (is (= [] (ig/init-key :exec/fn-entities config)))
      (is (= #{id helper} (set (keys @calls))))
      (is (= [:child (dissoc entry :resolved-bindings)] (get @calls id))))))


(deftest release-settings-reach-both-application-profiles
  (doseq [profile [:dev :prod]]
    (let [system (config/read-config profile [])]
      (is (= {:structured-directory (System/getenv "GRAPHDEN_STRUCTURED_DIRECTORY")
              :structured-sha256 (System/getenv "GRAPHDEN_STRUCTURED_SHA256")}
             (select-keys (:app/packages system) [:structured-directory :structured-sha256])))
      (is (= {:stock-receipt (System/getenv "GRAPHDEN_STOCK_RECEIPT")
              :stock-digest (System/getenv "GRAPHDEN_STOCK_DIGEST")}
             (select-keys (:exec/base-fns system) [:stock-receipt :stock-digest]))))))


(deftest partial-releases-fail-before-evaluating-packages
  (let [pin (apply str (repeat 64 "a"))
        release {:app/packages {:structured-directory "release" :structured-sha256 pin}
                 :exec/base-fns {:stock-receipt "receipt" :stock-digest pin}}
        check #'config/check-release]
    (is (= {} (check {})))
    (is (= release (check release)))
    (doseq [component (keys release)]
      (is (thrown? clojure.lang.ExceptionInfo (check (dissoc release component))))
      (doseq [setting (keys (release component))
              missing [nil "" " " false]]
        (is (thrown? clojure.lang.ExceptionInfo (check (assoc-in release [component setting] missing))))))
    (doseq [path [[:app/packages :structured-sha256] [:exec/base-fns :stock-digest]]]
      (is (thrown? clojure.lang.ExceptionInfo (check (assoc-in release path "wrong")))))))


(deftest pinned-additions-follow-the-entire-stock-manifest
  (let [release {:package-names ["core" "app"] :extra-package-names ["lessons"]
                 :structured-directory "release" :structured-sha256 (apply str (repeat 64 "a"))}]
    (with-redefs [manifest/read-manifest (constantly {})
                  manifest/package-names (constantly ["mathx"])
                  loader/load-structured-directory (fn [names _ _] {:packages names})]
      (is (= ["core" "app" "mathx" "lessons"]
             (:packages (ig/init-key :app/packages release)))))))


(deftest application-profiles-never-bootstrap-unpinned-packages
  (let [called (atom [])
        record (fn [& _] (swap! called conj :legacy))]
    (is (thrown? clojure.lang.ExceptionInfo (ig/init-key :app/packages {:package-names ["core"]})))
    (is (thrown? clojure.lang.ExceptionInfo (ig/init-key :exec/base-fns {})))
    (with-redefs [loader/load-packages record
                  sync/register-base-fns-from-packages! record]
      (doseq [profile [:dev :prod]
              :let [system (config/read-config profile [])
                    unpinned #(reduce (fn [m k] (if (contains? m k) (assoc m k nil) m))
                                      % [:structured-directory :structured-sha256 :stock-receipt :stock-digest])]]
        (is (thrown? clojure.lang.ExceptionInfo
              (ig/init-key :app/packages (unpinned (:app/packages system)))))
        (is (thrown? clojure.lang.ExceptionInfo
              (ig/init-key :exec/base-fns (unpinned (:exec/base-fns system))))))
      (is (empty? @called)))))


(deftest release-check-requires-signatures-for-type-rows-as-well-as-compositions
  (let [id (ids/fn-id "app.example" :label)
        linked {:modules {"example" {:namespace "app.example"
                                     :fns [{:name :native :input {}}
                                           {:name :label :refine :text}]}}
                :graph {:fns {id {:name "label"}}}
                :signatures {id {:namespace "app.example" :name :label
                                 :input-types {} :return :text :execution :unknown :effects #{}}}}]
    (is (true? (loader/verify-linked-declarations! linked)))
    (is (thrown? clojure.lang.ExceptionInfo
          (loader/verify-linked-declarations! (dissoc linked :signatures))))
    (is (thrown? clojure.lang.ExceptionInfo
          (loader/verify-linked-declarations! (assoc-in linked [:signatures id :input-types] nil))))))
