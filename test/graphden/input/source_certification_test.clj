(ns ^:serial graphden.input.source-certification-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.source-certification :as certification]
    [graphden.input.source-context :as source-context]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(deftest callable-ambiguity-stays-local-to-its-source-candidate
  (let [definitions [{:namespace "fixture" :name :sink :args {:left :any} :return-type :text}
                     {:namespace "fixture" :name :target :args {:text :text} :return-type :text}
                     {:namespace "fixture" :name :candidate :parent :sink :args {:left :target :text "bound"}}
                     {:namespace "fixture" :name :independent :args {} :return-type :text}]
        prepared (parse/prepare-module definitions {} {})
        owner (ids/fn-id "fixture" :candidate)
        run #(certification/verify-plan prepared definitions {} {})
        result (with-redefs [snapshot/with-migrated-bindings
                             (fn [_ _ _] (throw (ex-info "Unknown callable parameter" {:type :compile/ambiguous-lambda-params})))]
                 (run))
        entries (get-in result [:plan :definitions])]
    (is (= :compile/ambiguous-lambda-params (get-in result [:blocked owner :code])))
    (is (= [:supported :supported :blocked :supported] (mapv :status entries)))
    (is (= [:ref-scope-required] (mapv :code (:blockers (nth entries 2)))))
    (is (thrown-with-msg? IllegalStateException #"unexpected internal failure"
          (with-redefs [snapshot/with-migrated-bindings (fn [_ _ _] (throw (IllegalStateException. "unexpected internal failure")))]
            (run))))))


(deftest only-certified-inline-descendants-of-a-verified-source-cross-the-package-boundary
  (let [sources [{:namespace "fixture" :name :sink :args {:value :text} :return-type :text}
                 {:namespace "fixture" :name :read-text :args {:deep :text} :return-type :text}
                 {:namespace "fixture" :name :owner :parent :sink
                  :args {:value {:parent :sink :args {:value :read-text :deep "bound"}}}}]
        prepared (parse/prepare-module sources {} {})
        [sink reader owner] (map #(ids/fn-id "fixture" %) [:sink :read-text :owner])
        roots {sink {:name :sink :namespace "fixture" :fn-id sink :args {:value :text} :return :text :effects #{} :execution #{:jvm-server}}
               reader {:name :read-text :namespace "fixture" :fn-id reader :args {:deep :text} :return :text :effects #{} :execution #{:jvm-server}}}
        result (certification/verify-plan prepared sources {} roots)
        proof (:source-proof result)
        child (first (vals (get-in proof [:baselines owner :v2 :inline-definitions])))
        id (:fn-id child)]
    (is (= :authored-source-equivalent (get-in proof [:baselines owner :verification])))
    (is (uuid? id))
    (is (= :authored-source-equivalent (get-in proof [:baselines id :verification])))
    (is (= #{sink reader owner id} (set (keys (:baselines proof)))))))


(deftest a-later-source-proof-wakes-the-owner-of-a-failed-recursive-proof
  (let [[outer independent normalized] (sort (map #(ids/fn-id "fixture" %) [:outer :unrelated :normalized]))
        entries (mapv (fn [id] {:identity id :blockers [{:code :ref-scope-required :source-path [:args :value]}]})
                      [outer independent normalized])
        attempts (atom [])
        result (with-redefs [snapshot/with-migrated-bindings
                             (fn [package [id] _]
                               (swap! attempts conj id)
                               (cond
                                 (= independent id) (throw (ex-info "Missing reader" {:type :input/source :code :missing-reference-use}))
                                 (and (= outer id) (nil? (get-in package [:closure-baselines normalized])))
                                 (throw (ex-info "Unresolved recursive reader"
                                                 {:type :input/source :code :nonunique-reference-use
                                                  ::snapshot/certificate-owners #{outer normalized}}))
                                 :else (assoc-in package [:closure-baselines id :verification] :authored-source-equivalent)))]
                 (#'certification/certify {} entries {}))]
    (is (= [outer independent normalized outer] @attempts))
    (is (= #{outer normalized} (:certified result)))
    (is (= {independent {:code :missing-reference-use}} (:blocked result)))))


(deftest imported-computed-captures-do-not-declare-parent-field-links
  (let [owner (ids/fn-id "imported-owner" :apply)
        journal (ids/slot-id owner :journal)
        data (ids/slot-id owner :data)
        target (random-uuid)
        use-id (random-uuid)
        ref-id (random-uuid)
        original {:kind :binding :id ref-id :fn-id owner :ref-fn-id (random-uuid)}
        ref-row (assoc original :kind :input-binding :scope-path [use-id] :target-path [(random-uuid)] :expression-kind "ref")
        reference {:public-path [:body :value] :row ref-row :address [[owner [use-id]] (:target-path ref-row)]}
        projection (fn [field to]
                     {:source-names [field]
                      :row {:kind :input-binding :id (random-uuid) :fn-id owner
                            :expression-kind "projection" :value-present false
                            :scope-path [use-id] :target-path [to]
                            :projection-scope-path [] :projection-path [(ids/slot-id owner field)]}})
        reads {[:body :journal] (projection :journal (random-uuid))
               [:rollback :journal] (projection :journal (random-uuid))
               [:body :value] reference}
        entry {:identity owner :verification :authored-source-equivalent
               :legacy {:arguments [{:kind :binding :source-path [:args :body] :scope-certificate reference}
                                    {:kind :binding :source-path [:args :journal]}]
                        :records [original]}
               :v2 {:scoped-inputs reads :bindings (mapv :row (vals reads))}}
        import-entry #(:prepared (#'certification/shared-forwarding {:prepared {} :closure-baselines {owner %}} {}))
        imported (import-entry entry)
        with-data (-> entry
                      (update-in [:legacy :arguments] conj {:kind :declaration :source-path [:args :data] :source-slot-id target})
                      (assoc-in [:v2 :scoped-inputs [:body :data]] (projection :data target)))
        with-data (update-in with-data [:v2 :bindings] conj (get-in with-data [:v2 :scoped-inputs [:body :data] :row]))
        declared (import-entry with-data)]
    (is (nil? (::source-context/forwarded-parent-links imported)))
    (is (= original (get-in imported [::source-context/verified-scoped-references owner ref-id :original])))
    (is (= {data target} (get-in declared [::source-context/forwarded-parent-links owner])))
    (is (not (contains? (get-in declared [::source-context/forwarded-parent-links owner]) journal)))
    (is (= original (get-in declared [::source-context/verified-scoped-references owner ref-id :original])))
    (is (thrown? clojure.lang.ExceptionInfo (import-entry (assoc with-data :verification nil))))
    (is (thrown? clojure.lang.ExceptionInfo
          (import-entry (assoc-in with-data [:v2 :scoped-inputs [:body :data] :row :fn-id] (random-uuid)))))))


(deftest remaining-valid-owners-use-the-existing-proof-dispatcher
  (let [owner (ids/fn-id "fixture" :remaining)
        entry {:identity owner :status :blocked :source {:name :remaining :namespace "fixture"}
               :legacy {:records [{:kind :fn :id owner}]}
               :blockers [{:code :unclassified-source-form :source-path [:args :value]}]}
        calls (atom [])
        run #(with-redefs [snapshot/with-certified-owner
                           (fn [_ id _]
                             (swap! calls conj id)
                             (throw (ex-info "No independently verified constructor" {:type :input/source-snapshot :code :unsupported-owner-certificate})))]
               (#'certification/certify {} % {}))
        result (run [entry])]
    (is (= [owner] @calls))
    (is (empty? (:certified result)))
    (is (= :unsupported-owner-certificate (get-in result [:blocked owner :code])))
    (reset! calls [])
    (run [(dissoc entry :legacy) (assoc entry :identity "not-an-original-id")
          (assoc entry :source nil)
          (assoc-in entry [:legacy :records 0 :id] (random-uuid))])
    (is (empty? @calls))
    (is (thrown-with-msg? IllegalStateException #"unexpected proof failure"
          (with-redefs [snapshot/with-certified-owner (fn [& _] (throw (IllegalStateException. "unexpected proof failure")))]
            (#'certification/certify {} [entry] {}))))))
