(ns graphden.input.view-filter-defaults-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.field-default :as defaults]
    [graphden.input.offline-view-members :as views]
    [graphden.packages.records.ids :as ids]))


(deftest empty-filters-require-an-optional-field-and-exact-physical-type
  (doseq [[type value invalid] [[:sequence [] [[:db] #{} '() false]]
                                [:bool false [true [] 0 "false"]]]]
    (let [field {:id (random-uuid) :required false :type-fn-id (ids/primitive-fn-id type)}
          envelope {:value value}]
      (is (= value (defaults/read-envelope field type envelope)))
      (is (thrown? clojure.lang.ExceptionInfo (defaults/read-envelope (assoc field :required true) type envelope)))
      (is (thrown? clojure.lang.ExceptionInfo (defaults/read-envelope (assoc field :type-fn-id (random-uuid)) type envelope)))
      (is (thrown? clojure.lang.ExceptionInfo (defaults/read-envelope field :any envelope)))
      (doseq [v invalid]
        (is (thrown? clojure.lang.ExceptionInfo (defaults/read-envelope field type {:value v})))))))


(deftest saved-view-defaults-start-at-the-writer-revision
  (let [[owner input branch] (repeatedly 3 random-uuid)
        fields (mapv #(hash-map :name % :id (random-uuid) :required false) ["name" "unused" "effects"])
        ports (mapv (fn [field] {:fn-id input :slot-id (:id field) :id (random-uuid)}) fields)
        ctx {:target {:fns {owner {:input-type-fn-id input}}
                      :fields (into {} (map (juxt :id identity)) fields)
                      :members {input ports}}
             :member-events (constantly [{:branch-id branch :created-at #inst "2025-01-01"}])}
        run #(#'views/filter-defaults % owner [:name :unused :effects] {:branch-id branch :created-at #inst "2025-02-01"})]
    (is (= [nil false []] (mapv (comp :value :input-default) (run ctx))))
    (is (= ports (mapv #(dissoc % :input-default) (run ctx))))
    (is (thrown? clojure.lang.ExceptionInfo (run (assoc-in ctx [:target :members input 1 :input-default] {:value true}))))
    (is (thrown? clojure.lang.ExceptionInfo (run (assoc ctx :member-events (constantly [])))))
    (is (thrown? clojure.lang.ExceptionInfo
          (run (assoc ctx :member-events (constantly [{:branch-id branch :created-at #inst "2025-02-01"}])))))))
