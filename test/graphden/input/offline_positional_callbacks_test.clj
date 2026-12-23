(ns graphden.input.offline-positional-callbacks-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-positional-callbacks :as positional]
    [graphden.packages.records.ids :as ids]))


(deftest a-search-capture-replaces-only-a-reproducible-generated-copy
  (let [[owner input reader edge branch change version] (repeatedly 7 random-uuid)
        writer (ids/binding-id owner input)
        origin {:id writer :fn-id owner :slot-id input :value-present true :value false}
        stamp {:id version :branch-id branch :change-id change :change-revision 3
               :created-at java.time.Instant/EPOCH}
        birth (merge origin stamp {:binding-id writer})
        id (migration/derived-id :archived-ordinary-lexical-reader writer [edge] [reader])
        row {:id id :fn-id owner :scope-path [edge] :target-path [reader]
             :expression-kind "projection" :value-present false
             :projection-scope-path [] :projection-path [input]}
        opts {:stamps {:branch branch :writers {writer [birth]}
                       :functions {owner [(assoc stamp :fn-id owner)]}}
              :archived {writer origin} :rows #{}
              :versions {id [(ordinary/projection-version birth row)]}}
        target {:by-id {id row} :bindings {owner [row]}}
        covered {input #{[[edge] [reader]]}}
        copied #'positional/archived-search-copy]
    (is (= id (copied opts target covered row)))
    (is (nil? (copied opts target {} row)))
    (is (nil? (copied (assoc opts :rows #{id}) target covered row)))
    (is (nil? (copied (assoc-in opts [:versions id 0 :change-revision] 4) target covered row)))
    (is (nil? (copied opts target covered (assoc row :required false))))))


(deftest record-callback-replays-one-whole-port-only-for-complete-matching-leaves
  (let [[owner callback nested primary captured type-id left right] (repeatedly 8 random-uuid)
        source [owner [callback]]
        target [owner [callback nested]]
        shape {:left :text :right :bool}
        record (fn [id domain]
                 {:id id :type domain :type-id type-id
                  :fields [{:id left :name :left :type (:left domain)}
                           {:id right :name :right :type (:right domain)}]})
        analysis {:fn-id owner
                  :scopes {[callback] {:configured-contract {:fields [(record primary shape)]}}
                           [callback nested] {:configured-contract {:fields [(record captured shape)]}}}}
        closure {:parameters [:item]
                 :call-sites [{:target [source [primary left]] :parameter :item :value-path [:left]}
                              {:target [source [primary right]] :parameter :item :value-path [:right]}]
                 :external-captures [{:target [target [captured left]] :value-path [:item :left]}
                                     {:target [target [captured right]] :value-path [:item :right]}]}
        proof #'positional/parameter-layout]
    (is (= {:primary [source [primary]] :ports #{[target [captured]]}
            :removed #{[target [captured left]] [target [captured right]]}}
           (proof analysis closure)))
    (is (nil? (proof analysis (update closure :external-captures pop))))
    (is (nil? (proof analysis (assoc-in closure [:external-captures 1 :value-path] [:other :right]))))
    (is (nil? (proof (assoc-in analysis [:scopes [callback nested] :configured-contract :fields 0]
                               (record captured {:left :text :right :int}))
                     closure)))))


(deftest positional-reader-follows-its-projection-to-a-port-inside-the-callback
  (let [[root callback nested callee fn-id item input-alias] (repeatedly 7 random-uuid)
        path [callback nested callee]
        reader [[root path] [item]]
        parent [[root [callback nested]] [item]]
        analysis {:scopes {path {:fn-id fn-id
                                 :bindings {reader {:expression {:kind :projection}
                                                    :reference {:source parent}}}}}}
        source {:reader {:fn-id fn-id :uses [nested callee]} :ports #{item}}
        prove (fn [from fields]
                (#'positional/scoped-reader
                 (assoc-in analysis [:scopes path :bindings reader :reference :source] from)
                 #{} {} [root [callback]] source fields))
        renamed [[root [callback nested]] [input-alias]]]
    (is (= #{reader parent} (prove parent {})))
    (is (= #{reader} (prove [[root []] [item]] {})))
    (is (= #{reader} (prove [[root [callback callee]] [item]] {})))
    (is (= #{reader renamed} (prove renamed {input-alias {:source-slot-id item}})))
    (is (= #{reader} (prove renamed {})))))


(deftest repeated-occurrences-share-only-identical-stamped-projections
  (let [[owner scope port id] (repeatedly 4 random-uuid)
        row {:id id :fn-id owner :scope-path [scope] :target-path [port]}
        stamp {:id (random-uuid)}
        claim {:rows [row] :stamp stamp}
        writes #'positional/distinct-projections]
    (is (= [[stamp row]] (writes [claim claim])))
    (is (nil? (writes [claim (assoc claim :stamp {:id (random-uuid)})])))
    (is (nil? (writes [claim (assoc claim :rows [(assoc row :id (random-uuid))])])))))


(deftest restored-inner-reader-is-removed-from-outer-callback-abi
  (let [[closure outer restored] (repeatedly 3 random-uuid)
        direct {:target outer :parameter :item :value-path []}
        captured {:target restored :parameter :item :value-path []}
        contract {:parameters [:item] :callable-type [:fn {:item :text} :text #{}]
                  :call-sites [direct captured]}
        analysis {:closures {closure contract}}]
    (is (= {closure contract} (#'positional/callback-abis analysis)))
    (is (= {closure (assoc contract :call-sites [direct])}
           (#'positional/callback-abis analysis #{restored})))))


(deftest a-false-description-flag-must-survive-every-reader
  (let [[owner root writer edge target] (repeatedly 5 random-uuid)
        field (ids/slot-id owner :descriptions?)
        source [[root []] [field]]
        row {:id writer :fn-id root :slot-id field :value-present true :value false}
        graph {:binding-by-fn-slot {[root field] row}}
        current (assoc row :scope-path [] :target-path [field])
        routes {field #{[[edge] [target]]}}
        projection {:source source :from [[root [edge]] [target]]}
        checked {:status :checked :public-input {:root {:fields [{:name :request}]}}
                 :scopes {[] {:bindings {source {:binding-id writer}}}}
                 :projections [projection]}
        verify #(#'positional/search-inputs? {:by-id {writer %1}} graph owner root routes %2)]
    (is (verify current checked))
    (is (not (verify (assoc current :value true) checked)))
    (is (not (verify (assoc current :value-present false) checked)))
    (is (not (verify current (assoc checked :projections []))))
    (is (not (verify current (update checked :projections conj projection))))))


(deftest positional-scalar-preserves-external-record-leaves
  (let [frame [(random-uuid) []]
        primary [frame [(random-uuid)]]
        argument [frame [(random-uuid)]]
        setting [frame [(random-uuid) (random-uuid)]]
        closure {:parameters [:candidate]
                 :call-sites [{:parameter :candidate :target primary :value-path []}]
                 :external-captures [{:target argument :value-path []}
                                     {:target setting :value-path [:mode]}]}
        layout #(@#'positional/parameter-layout {} %)]
    (is (= {:primary primary :ports #{argument} :removed #{argument}} (layout closure)))
    (is (empty? (:ports (layout (update closure :external-captures subvec 1)))))
    (is (nil? (layout (assoc closure :parameters [:mode]))))))


(deftest installed-search-needs-every-step-in-the-final-selector-change
  (let [stamp {:branch-id (random-uuid) :change-id (random-uuid)
               :change-revision 7 :created-at #inst "2026-01-02"}
        last-cut #inst "2026-01-03"
        item (assoc stamp :created-at last-cut)
        valid? (fn [edge] (#'positional/same-search-batch? stamp last-cut [edge item]))]
    (is (valid? stamp))
    (is (not (valid? nil)))
    (is (not (valid? (assoc stamp :change-id (random-uuid)))))
    (is (not (valid? (assoc stamp :author-label "other"))))
    (is (not (valid? (assoc stamp :created-at #inst "2026-01-01"))))
    (is (not (valid? (assoc stamp :created-at #inst "2026-01-04"))))
    (is (not (#'positional/same-search-batch? stamp last-cut [stamp])))))
