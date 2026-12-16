(ns graphden.input.offline-stylesheet-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-stylesheet :as stylesheet]
    [graphden.packages.records.ids :as ids]))


(deftest reader-follows-the-relocated-handler-only
  (let [handler (ids/fn-id "app.page" :stylesheet-handler)
        route (ids/fn-id "app.page" :stylesheet-route)
        css (ids/slot-id handler :css)
        [a b edge writer] (repeatedly 4 random-uuid)
        row {:scope-path [edge] :target-path [css] :projection-path [css]}
        claim {:writer writer :reads [row]}
        ref {:fn-id route :ref-fn-id handler :expression-kind "ref" :scope-path [a b]}
        relocate (fn [r] (first (:reads (#'stylesheet/relocate {:by-id {edge r}} claim))))
        moved (relocate ref)]
    (is (= [a b edge] (:scope-path moved)))
    (is (= [css] (:projection-path moved)))
    (is (= moved (relocate ref)))
    (is (not= (:id moved) (:id (relocate (assoc ref :scope-path [b a])))))
    (doseq [r [(assoc ref :fn-id a) (assoc ref :ref-fn-id b) (assoc ref :scope-path [])]]
      (is (thrown? clojure.lang.ExceptionInfo (relocate r))))))


(deftest edit-requires-one-live-version
  (let [id (random-uuid)
        row {:fn-slot-id id}
        edit #(changes/revise % :fn-slot-id id (fn [r] (assoc r :input-default {:value nil})))]
    (is (= [{:fn-slot-id id :input-default {:value nil}}] (edit [row])))
    (doseq [rows [[] [row row] [(assoc row :deleted-at (java.util.Date.))]]]
      (is (thrown? clojure.lang.ExceptionInfo (edit rows))))))
