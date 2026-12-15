(ns graphden.input.offline-registry-import-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline :as offline]
    [graphden.input.offline-registry-import :as import]
    [graphden.packages.records.ids :as ids]))


(def ^:private registry (partial ids/fn-id "app.registry"))
(def ^:private owner (registry :_imp-adopted))
(def ^:private historical (registry :adopt-bundle-identities!))
(def ^:private verified (registry :_adopt-verified-bundle-identities!))


(defn- archived
  []
  (let [generation {:branch-id (random-uuid) :change-id (random-uuid) :change-revision 100}
        row {:id owner :name "_imp-adopted" :parent-ids [historical] :namespace-id (random-uuid)}
        version (assoc generation :id (random-uuid) :fn-id owner :name "_imp-adopted")
        writers (mapv (fn [key target]
                        (let [field (ids/slot-id historical key)]
                          {:id (ids/binding-id owner field) :fn-id owner :slot-id field
                           :value-present false :ref-fn-id (registry target)}))
                      [:branch-id :fn-defs] [:_imp-branch-id :_imp-wanted])
        input (migration/derived-id :input-type owner)]
    [{:fn [row] :fn-version [version] :binding writers :branch [{:id (:branch-id generation)}]
      :binding-version (mapv #(merge generation % {:binding-id (:id %) :id (random-uuid)}) writers)}
     {:changes {:fn [(assoc row :parent-ids [verified] :input-type-fn-id input)]
                :fn-version [(assoc version :input-type-fn-id input)]}
      :mapping {:registry-adoption (:id version)}}]))


(deftest only-the-proved-parent-junction-is-editable
  (let [[source plan] (archived)
        edits (fn [entity rows] (mapv :parent-ids (#'offline/editable-function-fields plan entity rows source)))
        target (first (get-in plan [:changes :fn]))]
    (is (= owner (import/verified-parent source plan)))
    (is (= [[historical]] (edits :fn (:fn source))))
    (is (= [[verified] nil nil] (edits :fn [target (assoc target :id (random-uuid))
                                            (assoc target :parent-ids [(random-uuid)])])))
    (is (= [nil] (edits :fn-version (get-in plan [:changes :fn-version]))))
    (is (= [nil] (edits :fn-version (:fn-version source))))))


(deftest a-receipt-alone-cannot-change-parentage
  (let [[source plan] (archived)]
    (doseq [changed [(assoc-in source [:fn 0 :parent-ids] [verified])
                     (assoc-in source [:fn 0 :org-id] (random-uuid))
                     (assoc-in source [:binding 0 :ref-fn-id] (random-uuid))
                     (update source :binding-version pop)
                     (update source :fn-version into (:fn-version source))]]
      (is (thrown? clojure.lang.ExceptionInfo (import/verified-parent changed plan))))
    (doseq [changed [(assoc-in plan [:mapping :registry-adoption] (random-uuid))
                     (assoc-in plan [:changes :fn 0 :parent-ids] [(random-uuid)])
                     (assoc-in plan [:changes :fn-version 0 :change-id] (random-uuid))
                     (assoc-in plan [:changes :fn-version 0 :parent-ids] [verified])]]
      (is (thrown? clojure.lang.ExceptionInfo (import/verified-parent source changed))))))


(deftest unfiltered-input-follows-the-same-request-occurrence
  (let [filtered (ids/slot-id historical :fn-defs)
        definitions (registry :_imp-defs)
        wanted (registry :_imp-wanted)
        reader (random-uuid)
        [prefix edge bridge raw] (repeatedly 4 random-uuid)
        link (ids/binding-id owner filtered)
        ref-row (fn [from to] {:fn-id from :ref-fn-id to :scope-path [] :expression-kind "ref"})
        index {:by-id {edge (ref-row (random-uuid) owner) link (ref-row owner wanted)
                       bridge (ref-row wanted reader) raw (ref-row reader definitions)}}
        origin {:id (random-uuid) :expression-kind "projection"
                :scope-path [prefix edge link bridge raw] :target-path [(ids/slot-id definitions :fn-defs)]
                :projection-scope-path [] :projection-path [filtered] :value-present false}]
    (doseq [frame [:_import-applied :_sync-pull-applied]]
      (let [row (assoc origin :fn-id (registry frame))
            forward (#'import/source-projection index row)]
        (is (= [prefix edge (ids/binding-id owner (ids/slot-id verified :source-fn-defs))] (:scope-path forward)))
        (is (= [(ids/slot-id verified :fn-defs)] (:projection-path forward)))
        (is (nil? (#'import/source-projection (assoc-in index [:by-id bridge :fn-id] (random-uuid)) row)))
        (is (nil? (#'import/source-projection index (assoc row :projection-scope-path [prefix]))))))))
